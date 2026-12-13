package io.github.homoland.ohealthconnect.hook.ftms

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.FtmsAdvertParser
import io.github.homoland.ohealthconnect.device.ftms.FtmsHandshakeCoordinator
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineStatusKind
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineType
import io.github.homoland.ohealthconnect.device.ftms.FtmsPayloadDecoder
import io.github.homoland.ohealthconnect.device.ftms.FtmsSample
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.ftms.watch.BleHrsGattServer
import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.LinkedList
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Fixes OPPO Health's native FTMS 0x2ACD parser, adds vendor handshakes, non-treadmill FTMS + CSC/CP + HRS, and Watch HR. */
object FtmsTreadmillBridgeHook {
    private const val PROFILE_READ_TIMEOUT_MS = 800L
    private val loggedFirstTelemetry = AtomicBoolean(false)
    private val changedHookDepth = ThreadLocal.withInitial { 0 }
    private val readHookDepth = ThreadLocal.withInitial { 0 }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val profileExecutor = ThreadPoolExecutor(
        0,
        2,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(2),
    ) { r ->
        Thread(r, "OHB-FTMS-ProfileFetch").apply { isDaemon = true }
    }
    @Volatile
    private var cachedUserProfile: UserProfile? = null
    private val disconnectedGatts: MutableSet<BluetoothGatt> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val directNotifyHandlers =
        ConcurrentHashMap<BluetoothGatt, ConcurrentHashMap<Pair<UUID, UUID>, (ByteArray) -> Unit>>()

    @Volatile
    private var activeConnectionActivityRef: WeakReference<Any>? = null

    fun install(cl: ClassLoader) {
        val managerClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_MANAGER)
        val runningActivityClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_RUNNING_ACTIVITY)
        val connectionActivityClass = XposedApi.findClass(cl, OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY)
        val connectCallbackClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_CONNECT_CALLBACK)
        val bleClientClass = XposedApi.findClass(cl, OppoHostContract.BLE_CLIENT)
        val gattChannelClass = XposedApi.findClass(cl, OppoHostContract.BLE_GATT_CHANNEL)

        val enableKeepRun = { activity: Any ->
            val mac = OppoReflect.readFieldString(activity, "k")
            if (FtmsSessionRuntime.isKnownOrActiveFtms(mac)) {
                OppoReflect.set(activity, "o", true)
            }
        }
        XposedApi.hookAfter(connectionActivityClass, "onCreate") { chain, res ->
            chain.thisObject?.let { activity ->
                activeConnectionActivityRef = WeakReference(activity)
                enableKeepRun(activity)
            }
            res
        }
        XposedApi.hookAfter(connectionActivityClass, "onNewIntent") { chain, res ->
            chain.thisObject?.let { activity ->
                activeConnectionActivityRef = WeakReference(activity)
                val intent = chain.args.firstOrNull() as? Intent
                if (intent != null && intent.hasExtra("keeprun")) {
                    OppoReflect.set(activity, "o", intent.getBooleanExtra("keeprun", false))
                }
                enableKeepRun(activity)
            }
            res
        }
        XposedApi.hookBefore(connectionActivityClass, "e6") { chain ->
            val activity = chain.thisObject ?: return@hookBefore
            val vm = OppoReflect.readField(activity, "m")
            val manager = vm?.let { OppoReflect.readField(it, "j") }
            val managerMac = manager?.let { OppoReflect.readFieldString(it, "e") }
            val currentK = OppoReflect.readFieldString(activity, "k")
            val effectiveMac = FtmsSessionRuntime.resolveEffectiveMac(currentK, managerMac)
            if (effectiveMac != null && effectiveMac != currentK) {
                OppoReflect.set(activity, "k", effectiveMac)
            }
        }

        XposedApi.hookAll(gattChannelClass, "onCharacteristicChanged") { chain ->
            val depth = changedHookDepth.get() ?: 0
            if (depth > 0) {
                return@hookAll chain.proceed()
            }
            changedHookDepth.set(depth + 1)
            try {
                val gatt = chain.args.getOrNull(0) as? BluetoothGatt ?: return@hookAll chain.proceed()
                val char = chain.args.getOrNull(1) as? BluetoothGattCharacteristic ?: return@hookAll chain.proceed()
                val hasApi33Bytes = chain.args.size >= 3
                val bytes = if (hasApi33Bytes) {
                    (chain.args.getOrNull(2) as? ByteArray)?.clone()
                } else {
                    @Suppress("DEPRECATION")
                    runCatching { char.value?.clone() }.getOrNull()
                }
                val serviceUuid = char.service?.uuid
                val charUuid = char.uuid

                FtmsHandshakeCoordinator.onCharacteristicChanged(gatt, charUuid, bytes)
                if (serviceUuid == FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE) {
                    return@hookAll null
                }

                val key = if (serviceUuid != null && charUuid != null) serviceUuid to charUuid else null
                val directHandler = if (key != null) directNotifyHandlers[gatt]?.get(key) else null
                if (directHandler != null && key != null && bytes != null) {
                    if (disconnectedGatts.contains(gatt)) {
                        return@hookAll null
                    }
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        if (directNotifyHandlers[gatt]?.get(key) === directHandler && !disconnectedGatts.contains(gatt)) {
                            directHandler(bytes)
                        }
                    } else {
                        mainHandler.post {
                            if (directNotifyHandlers[gatt]?.get(key) === directHandler && !disconnectedGatts.contains(gatt)) {
                                directHandler(bytes)
                            }
                        }
                    }
                    return@hookAll null
                }

                chain.proceed()
            } finally {
                changedHookDepth.set(depth)
            }
        }

        XposedApi.hookAll(gattChannelClass, "onCharacteristicWrite") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt
            val char = chain.args.getOrNull(1) as? BluetoothGattCharacteristic
            val status = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            if (FtmsHandshakeCoordinator.onCharacteristicWrite(gatt, char?.uuid, status)) {
                return@hookAll null
            }
            chain.proceed()
        }

        XposedApi.hookAll(gattChannelClass, "onDescriptorWrite") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt
            val descriptor = chain.args.getOrNull(1) as? BluetoothGattDescriptor
            val status = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            if (FtmsHandshakeCoordinator.onDescriptorWrite(gatt, descriptor?.characteristic?.uuid, status)) {
                return@hookAll null
            }
            chain.proceed()
        }

        XposedApi.hookAll(gattChannelClass, "onMtuChanged") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt
            val mtu = (chain.args.getOrNull(1) as? Number)?.toInt() ?: 23
            val status = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            if (FtmsHandshakeCoordinator.onMtuChanged(gatt, mtu, status)) {
                return@hookAll null
            }
            chain.proceed()
        }

        XposedApi.hookAll(gattChannelClass, "onCharacteristicRead") { chain ->
            val depth = readHookDepth.get() ?: 0
            if (depth > 0) {
                return@hookAll chain.proceed()
            }
            readHookDepth.set(depth + 1)
            try {
                val gatt = chain.args.getOrNull(0) as? BluetoothGatt
                val char = chain.args.getOrNull(1) as? BluetoothGattCharacteristic
                val hasApi33Bytes = chain.args.size >= 4
                val bytes = if (hasApi33Bytes) {
                    (chain.args.getOrNull(2) as? ByteArray)?.clone()
                } else {
                    @Suppress("DEPRECATION")
                    runCatching { char?.value?.clone() }.getOrNull()
                }
                val status = if (hasApi33Bytes) {
                    (chain.args[3] as? Number)?.toInt() ?: -1
                } else {
                    (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
                }
                if (FtmsHandshakeCoordinator.onCharacteristicRead(gatt, char?.uuid, bytes, status)) {
                    return@hookAll null
                }
                chain.proceed()
            } finally {
                readHookDepth.set(depth)
            }
        }

        XposedApi.hookBefore(gattChannelClass, "onConnectionStateChange") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt ?: return@hookBefore
            val status = (chain.args.getOrNull(1) as? Number)?.toInt() ?: 0
            val newState = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            if (status != 0 || newState == BluetoothProfile.STATE_DISCONNECTED) {
                disconnectedGatts.add(gatt)
                directNotifyHandlers.remove(gatt)
                FtmsHandshakeCoordinator.cancel(gatt)
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                disconnectedGatts.remove(gatt)
            }
        }

        XposedApi.hookAll(connectCallbackClass, "b") { chain ->
            val cb = chain.thisObject ?: return@hookAll chain.proceed()
            val manager = OppoReflect.readField(cb, "j")
            if (manager == null || manager.javaClass.name != OppoHostContract.TREADMILL_MANAGER) {
                return@hookAll chain.proceed()
            }
            val result = chain.args.firstOrNull() ?: return@hookAll chain.proceed()
            val code = (OppoReflect.readField(result, "a") as? Number)?.toInt()
            if (code != 1) {
                val currentMac = OppoReflect.readFieldString(manager, "e")
                val hasActiveSession = OppoReflect.readField(manager, "i") != null
                val fallbackTarget = if (!hasActiveSession) {
                    FtmsSessionRuntime.consumeQrFallbackTarget(currentMac)
                } else {
                    null
                }
                val ctx = OppoReflect.context()
                if (fallbackTarget != null && ctx != null) {
                    BridgeLog.i("ftms qr direct connect failed for mac=${BridgeLog.maskedMac(currentMac.orEmpty())}; falling back to BLE name scan")
                    cleanupBleClient(manager)
                    FtmsSessionRuntime.scanAndConnectQrTarget(
                        context = ctx,
                        target = fallbackTarget,
                        skipCache = true,
                        excludeMac = currentMac,
                        onFoundMac = { resolvedMac ->
                            if (OppoReflect.readField(manager, "g") == null) return@scanAndConnectQrTarget
                            BridgeLog.i("ftms qr scan fallback connecting mac=${BridgeLog.maskedMac(resolvedMac)}")
                            OppoReflect.set(manager, "c", 0)
                            OppoReflect.set(manager, "e", resolvedMac)
                            activeConnectionActivityRef?.get()?.let { OppoReflect.set(it, "k", resolvedMac) }
                            OppoReflect.call(manager, "b", resolvedMac, false)
                        },
                        onNotFound = {
                            OppoReflect.set(manager, "c", 0)
                            OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
                        },
                    )
                    return@hookAll null
                }
                return@hookAll chain.proceed()
            }
            OppoReflect.set(manager, "c", 0)
            val bleClient = OppoReflect.readField(manager, "a")
            if (bleClient == null) {
                OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
                return@hookAll null
            }
            val bleMac = OppoReflect.readFieldString(bleClient, "i")
            if (!bleMac.isNullOrBlank()) {
                OppoReflect.set(manager, "e", bleMac)
            }
            val started = startDeferredHandshakeAndSubscribe(cl, manager, bleClient) {
                OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 1) }
            }
            if (!started) {
                OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
            }
            null
        }

        XposedApi.hookAll(managerClass, "b") { chain ->
            val manager = chain.thisObject ?: return@hookAll chain.proceed()
            val macArg = chain.args.getOrNull(0) as? String
            FtmsSessionRuntime.cancelActiveQrScan()

            val normTarget = FtmsAdvertParser.normalizeMac(macArg) ?: macArg?.uppercase(Locale.US)
            val existingAgg = FtmsSessionRuntime.currentAggregator()
            val isPendingQr = FtmsSessionRuntime.hasPendingQrTarget(macArg)
            if (existingAgg != null && (isPendingQr || normTarget == null || existingAgg.mac != normTarget)) {
                val oldGatt = gattOf(manager)
                if (oldGatt != null) {
                    directNotifyHandlers.remove(oldGatt)
                }
                FtmsHandshakeCoordinator.cancel(oldGatt)
                FtmsSessionRuntime.finishAndSnapshot(existingAgg.mac)
                WatchHrBridge.setSessionActive(false)
                BleHrsGattServer.stop()
            }

            val pendingTarget = FtmsSessionRuntime.consumePendingQrTarget(macArg)
            if (pendingTarget != null) {
                cleanupBleClient(manager)
                OppoReflect.set(manager, "e", macArg)
                val ctx = OppoReflect.context()
                if (ctx == null) {
                    OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
                    return@hookAll null
                }
                FtmsSessionRuntime.scanAndConnectQrTarget(
                    context = ctx,
                    target = pendingTarget,
                    skipCache = false,
                    excludeMac = null,
                    onFoundMac = { resolvedMac ->
                        if (OppoReflect.readField(manager, "g") == null) return@scanAndConnectQrTarget
                        BridgeLog.i("ftms pending qr resolved mac=${BridgeLog.maskedMac(resolvedMac)}; connecting")
                        OppoReflect.set(manager, "c", 0)
                        OppoReflect.set(manager, "e", resolvedMac)
                        activeConnectionActivityRef?.get()?.let { OppoReflect.set(it, "k", resolvedMac) }
                        OppoReflect.call(manager, "b", resolvedMac, false)
                    },
                    onNotFound = {
                        OppoReflect.set(manager, "c", 0)
                        OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
                    },
                )
                return@hookAll null
            }
            if (FtmsSessionRuntime.isPendingQrToken(macArg)) {
                BridgeLog.i("ftms stale QR_SCAN token rejected without getRemoteDevice")
                OppoReflect.set(manager, "c", 0)
                OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
                return@hookAll null
            }
            chain.proceed()
        }

        @Suppress("UNCHECKED_CAST")
        XposedApi.hookAll(bleClientClass, "j") { chain ->
            val bleClient = chain.thisObject ?: return@hookAll chain.proceed()
            val request = chain.args.firstOrNull() ?: return@hookAll chain.proceed()
            val opType = (OppoReflect.call(request, "b") as? Number)?.toInt() ?: -1
            if (opType == 1 || opType == 2) {
                return@hookAll chain.proceed()
            }
            val gattChannel = OppoReflect.readField(bleClient, "l")
            val gatt = gattChannel?.let { OppoReflect.readField(it, "b") as? BluetoothGatt }
            if (gatt != null && FtmsHandshakeCoordinator.shouldDeferHostGattOp(gatt)) {
                val queue = OppoReflect.readField(bleClient, "m") as? MutableList<Any>
                if (queue != null) {
                    if (queue is LinkedList<Any>) {
                        queue.addFirst(request)
                    } else {
                        queue.add(0, request)
                    }
                    val reqHandler = OppoReflect.readField(bleClient, "j") as? Handler
                    if (reqHandler != null) {
                        val deferred = FtmsHandshakeCoordinator.onHostGattOpDeferred(gatt) {
                            reqHandler.sendEmptyMessage(2)
                        }
                        if (!deferred) {
                            reqHandler.sendEmptyMessage(2)
                        }
                    }
                    BridgeLog.i("ftms deferred kl.b op=$opType while handshake active")
                    return@hookAll null
                }
            }
            chain.proceed()
        }

        XposedApi.hookAll(managerClass, "h") { chain ->
            val manager = chain.thisObject ?: return@hookAll chain.proceed()
            val bleClient = OppoReflect.readField(manager, "a") ?: return@hookAll chain.proceed()
            if (!startDeferredHandshakeAndSubscribe(cl, manager, bleClient, onReady = null)) {
                return@hookAll chain.proceed()
            }
            null
        }

        XposedApi.hookBefore(managerClass, "i") { chain ->
            val manager = chain.thisObject ?: return@hookBefore
            FtmsSessionRuntime.cancelActiveQrScan()
            val mac = OppoReflect.readFieldString(manager, "e")
            val gatt = gattOf(manager)
            if (gatt != null) {
                directNotifyHandlers.remove(gatt)
            }
            FtmsHandshakeCoordinator.cancel(gatt)
            FtmsSessionRuntime.finishAndSnapshot(mac)
            WatchHrBridge.setSessionActive(false)
            BleHrsGattServer.stop()
        }

        XposedApi.hookAfter(runningActivityClass, "j6") { chain, res ->
            val activity = chain.thisObject ?: return@hookAfter res
            val banner = FtmsSessionRuntime.currentAggregator()?.latestLiveBannerText() ?: return@hookAfter res
            runCatching {
                val tipView = OppoReflect.readField(activity, "B") as? TextView ?: return@hookAfter res
                tipView.visibility = View.VISIBLE
                tipView.text = banner
            }
            res
        }

        BridgeLog.i("ftms treadmill bridge hook installed")
    }

    private enum class StatusAction { PROCEED, CONSUMED }

    private fun handleMachineStatus(manager: Any, bytes: ByteArray): StatusAction {
        val parsedStatus = FtmsPayloadDecoder.decodeMachineStatus(bytes) ?: return StatusAction.PROCEED
        BridgeLog.i(
            "ftms machine-status kind=${parsedStatus.kind.name} " +
                "opcode=0x%02X hex=${BridgeFormat.toHex(bytes)}".format(parsedStatus.opcode),
        )
        val agg = FtmsSessionRuntime.currentAggregator(OppoReflect.readFieldString(manager, "e"))
        return when (parsedStatus.kind) {
            FtmsMachineStatusKind.RESET -> {
                if (OppoReflect.readField(manager, "i") == null) {
                    agg?.resetForNewRun()
                } else {
                    agg?.onStatusReset()
                }
                synchronized(manager) {
                    updateHostStatus(manager, targetStatus = 2, allowedCurrentStates = setOf(1))
                }
                StatusAction.CONSUMED
            }
            FtmsMachineStatusKind.PAUSED_BY_USER -> {
                agg?.onStatusPaused(true)
                if (parsedStatus.isShortPauseQuirk) {
                    synchronized(manager) {
                        updateHostStatus(manager, targetStatus = 2)
                    }
                    StatusAction.CONSUMED
                } else {
                    StatusAction.PROCEED
                }
            }
            FtmsMachineStatusKind.STOPPED_BY_USER,
            FtmsMachineStatusKind.STOPPED_BY_SAFETY_KEY,
            -> {
                if (OppoReflect.readField(manager, "i") == null) {
                    agg?.resetForNewRun()
                } else {
                    agg?.onStatusStopped()
                }
                StatusAction.PROCEED
            }
            FtmsMachineStatusKind.STARTED_OR_RESUMED -> {
                agg?.onStatusPaused(false)
                StatusAction.PROCEED
            }
            FtmsMachineStatusKind.TARGET_CHANGED,
            FtmsMachineStatusKind.SPIN_DOWN_STATUS,
            FtmsMachineStatusKind.CONTROL_PERMISSION_LOST,
            FtmsMachineStatusKind.UNKNOWN,
            -> StatusAction.CONSUMED
        }
    }

    private fun startDeferredHandshakeAndSubscribe(
        cl: ClassLoader,
        manager: Any,
        bleClient: Any,
        onReady: (() -> Unit)?,
    ): Boolean {
        val mac = OppoReflect.readFieldString(manager, "e") ?: return false
        val gattChannel = OppoReflect.readField(bleClient, "l") ?: return false
        val gatt = OppoReflect.readField(gattChannel, "b") as? BluetoothGatt ?: return false

        val resolvedType = detectMachineType(gatt, mac)
        loggedFirstTelemetry.set(false)
        val hasActiveRunSession = OppoReflect.readField(manager, "i") != null
        val existingAgg = FtmsSessionRuntime.currentAggregator(mac)
        val isReconnect = hasActiveRunSession && existingAgg != null
        val effectiveType = if (isReconnect) {
            existingAgg!!.onReconnected()
            BridgeLog.i("ftms session resumed after reconnect: type=${existingAgg.machineType.name} mac=${BridgeLog.maskedMac(mac)}")
            existingAgg.machineType
        } else {
            FtmsSessionRuntime.startSession(mac, resolvedType).machineType
        }
        WatchHrBridge.setSessionActive(true)
        OppoReflect.context()?.let { BleHrsGattServer.start(it) }

        val launchHandshake = {
            FtmsHandshakeCoordinator.start(
                gatt = gatt,
                profileLoader = { readHostUserProfile(cl) },
                isGattAlive = {
                    !disconnectedGatts.contains(gatt) && OppoReflect.readField(gattChannel, "b") === gatt
                },
                skipVendorLogin = isReconnect,
            ) {
                finishFtmsSubscriptions(cl, manager, bleClient, gatt, mac, effectiveType)
                onReady?.invoke()
            }
        }
        val inflightRef = OppoReflect.readField(bleClient, "o") as? AtomicReference<*>
        if (inflightRef?.get() != null) {
            awaitBleClientIdleAndStart(bleClient, gatt, gattChannel, inflightRef, attemptsRemaining = 4, launchHandshake)
        } else {
            launchHandshake()
        }
        return true
    }

    private fun awaitBleClientIdleAndStart(
        bleClient: Any,
        gatt: BluetoothGatt,
        gattChannel: Any,
        inflightRef: AtomicReference<*>,
        attemptsRemaining: Int,
        launchHandshake: () -> Unit,
    ) {
        if (disconnectedGatts.contains(gatt) || OppoReflect.readField(gattChannel, "b") !== gatt) {
            return
        }
        if (inflightRef.get() == null || attemptsRemaining <= 0) {
            launchHandshake()
            return
        }
        mainHandler.postDelayed(
            {
                awaitBleClientIdleAndStart(
                    bleClient,
                    gatt,
                    gattChannel,
                    inflightRef,
                    attemptsRemaining - 1,
                    launchHandshake,
                )
            },
            100L,
        )
    }

    private fun gattOf(manager: Any): BluetoothGatt? = runCatching {
        val bleClient = OppoReflect.readField(manager, "a")
        val gattChannel = bleClient?.let { OppoReflect.readField(it, "l") }
        gattChannel?.let { OppoReflect.readField(it, "b") as? BluetoothGatt }
    }.getOrNull()

    private fun cleanupBleClient(manager: Any) {
        runCatching {
            val bleClient = OppoReflect.readField(manager, "a")
            if (bleClient != null) {
                val callbackHolder = OppoReflect.call(bleClient, "e")
                val listeners = callbackHolder?.let { OppoReflect.readField(it, "k") as? MutableCollection<*> }
                listeners?.remove(manager)
                OppoReflect.call(bleClient, "b")
            }
            OppoReflect.set(manager, "a", null)
            OppoReflect.set(manager, "c", 0)
        }
    }

    private fun finishFtmsSubscriptions(
        cl: ClassLoader,
        manager: Any,
        bleClient: Any,
        gatt: BluetoothGatt,
        mac: String,
        resolvedType: FtmsMachineType,
    ) {
        directNotifyHandlers[gatt] = ConcurrentHashMap()
        val ftmsService = gatt.getService(FtmsUuids.FTMS_SERVICE)

        val statusChar = ftmsService?.getCharacteristic(FtmsUuids.FITNESS_MACHINE_STATUS)
        if (statusChar != null &&
            (statusChar.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
        ) {
            subscribeDirectNotifyChar(bleClient, gatt, FtmsUuids.FTMS_SERVICE, FtmsUuids.FITNESS_MACHINE_STATUS) { bytes ->
                val action = handleMachineStatus(manager, bytes)
                if (action == StatusAction.PROCEED) {
                    val parsed = FtmsPayloadDecoder.decodeMachineStatus(bytes)
                    synchronized(manager) {
                        when (parsed?.kind) {
                            FtmsMachineStatusKind.PAUSED_BY_USER -> updateHostStatus(manager, targetStatus = 2)
                            FtmsMachineStatusKind.STOPPED_BY_USER,
                            FtmsMachineStatusKind.STOPPED_BY_SAFETY_KEY,
                            -> {
                                updateHostStatus(manager, targetStatus = 3)
                                OppoReflect.readField(manager, "i")?.let { session ->
                                    OppoReflect.call(session, "a")
                                }
                            }
                            FtmsMachineStatusKind.STARTED_OR_RESUMED -> updateHostStatus(manager, targetStatus = 1)
                            else -> Unit
                        }
                    }
                }
            }
        }

        val extChar = ftmsService?.getCharacteristic(FtmsUuids.FTMS_EXT_NOTIFY_CHAR)
        if (extChar != null &&
            (extChar.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
        ) {
            subscribeDirectNotifyChar(bleClient, gatt, FtmsUuids.FTMS_SERVICE, FtmsUuids.FTMS_EXT_NOTIFY_CHAR) { bytes ->
                runCatching {
                    val dataCls = cl.loadClass(OppoHostContract.TREADMILL_EXT_DATA)
                    val extData = dataCls.getConstructor(ByteArray::class.java).newInstance(bytes)
                    if (OppoReflect.call(extData, "b", 18, 2) != null) {
                        OppoReflect.set(manager, "j", extData)
                    }
                }
            }
        }

        subscribeTrainingStatusIfSupported(bleClient, gatt, mac)
        subscribeAdditionalFtmsAndHrs(cl, manager, bleClient, gatt, mac, resolvedType)
        OppoReflect.context()?.let { BleHrsGattServer.start(it) }
    }

    private fun subscribeTrainingStatusIfSupported(
        bleClient: Any,
        gatt: BluetoothGatt,
        mac: String,
    ) {
        val trainingChar = gatt.getService(FtmsUuids.FTMS_SERVICE)
            ?.getCharacteristic(FtmsUuids.TRAINING_STATUS) ?: return
        if ((trainingChar.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) == 0) return
        subscribeDirectNotifyChar(bleClient, gatt, FtmsUuids.FTMS_SERVICE, FtmsUuids.TRAINING_STATUS) { bytes ->
            val status = FtmsPayloadDecoder.decodeTrainingStatus(bytes) ?: return@subscribeDirectNotifyChar
            BridgeLog.i(
                "ftms training-status code=0x%02X name=${status.statusName} text=${status.statusString.orEmpty()}"
                    .format(status.statusCode),
            )
            val agg = FtmsSessionRuntime.currentAggregator(mac) ?: return@subscribeDirectNotifyChar
            when {
                status.isActiveWorkout -> agg.onStatusPaused(false)
                status.isIdleOrPost -> agg.onStatusPaused(true)
            }
        }
    }

    private fun subscribeAdditionalFtmsAndHrs(
        cl: ClassLoader,
        manager: Any,
        bleClient: Any,
        gatt: BluetoothGatt,
        mac: String,
        resolvedType: FtmsMachineType,
    ) {
        val ftmsService = gatt.getService(FtmsUuids.FTMS_SERVICE)
        var subscribedPrimaryFtms = false

        if (ftmsService != null) {
            val activeCharUuid = resolvedType.dataCharUuid
            if (activeCharUuid != null && ftmsService.getCharacteristic(activeCharUuid) != null) {
                subscribedPrimaryFtms = true
                subscribeDirectNotifyChar(bleClient, gatt, FtmsUuids.FTMS_SERVICE, activeCharUuid) { bytes ->
                    FtmsPayloadDecoder.decode(resolvedType, bytes)?.let { sample ->
                        applyFtmsSample(cl, manager, resolvedType, sample)
                    }
                }
            }
        }

        if (!subscribedPrimaryFtms) {
            val cpChar = gatt.getService(FtmsUuids.CYCLING_POWER_SERVICE)
                ?.getCharacteristic(FtmsUuids.CYCLING_POWER_MEASUREMENT)
            if (cpChar != null) {
                subscribeDirectNotifyChar(
                    bleClient,
                    gatt,
                    FtmsUuids.CYCLING_POWER_SERVICE,
                    FtmsUuids.CYCLING_POWER_MEASUREMENT,
                ) { bytes ->
                    FtmsPayloadDecoder.decodeCyclingPowerMeasurement(bytes)?.let { sample ->
                        applyFtmsSample(cl, manager, FtmsMachineType.INDOOR_BIKE, sample)
                    }
                }
            }

            val cscChar = gatt.getService(FtmsUuids.CSC_SERVICE)?.getCharacteristic(FtmsUuids.CSC_MEASUREMENT)
            if (cscChar != null) {
                val cscState = AtomicReference<FtmsPayloadDecoder.CscMeasurementState?>(null)
                subscribeDirectNotifyChar(bleClient, gatt, FtmsUuids.CSC_SERVICE, FtmsUuids.CSC_MEASUREMENT) { bytes ->
                    FtmsPayloadDecoder.decodeCscMeasurement(bytes, cscState.get())?.let { decoded ->
                        cscState.set(decoded.state)
                        applyFtmsSample(cl, manager, FtmsMachineType.INDOOR_BIKE, decoded.sample)
                    }
                }
            }
        }

        val hrsChar = gatt.getService(FtmsUuids.HRS_SERVICE)?.getCharacteristic(FtmsUuids.HR_MEASUREMENT)
        if (hrsChar != null) {
            subscribeDirectNotifyChar(bleClient, gatt, FtmsUuids.HRS_SERVICE, FtmsUuids.HR_MEASUREMENT) { bytes ->
                FtmsPayloadDecoder.decodeHrMeasurement(bytes)?.let { bpm ->
                    FtmsSessionRuntime.currentAggregator(mac)?.onMachineHr(bpm)
                }
            }
        }
    }

    private fun detectMachineType(gatt: BluetoothGatt, mac: String): FtmsMachineType {
        val ftms = gatt.getService(FtmsUuids.FTMS_SERVICE)
        if (ftms != null) {
            val hint = FtmsSessionRuntime.machineTypeHint(mac)
            if (hint != null && hint != FtmsMachineType.UNKNOWN &&
                hint.dataCharUuid?.let { ftms.getCharacteristic(it) != null } == true
            ) {
                return hint
            }
            FtmsMachineType.dataTypes.firstOrNull { type ->
                type.dataCharUuid?.let { ftms.getCharacteristic(it) != null } == true
            }?.let { return it }
        }
        if (gatt.getService(FtmsUuids.CYCLING_POWER_SERVICE) != null || gatt.getService(FtmsUuids.CSC_SERVICE) != null) {
            return FtmsMachineType.INDOOR_BIKE
        }
        return FtmsSessionRuntime.machineTypeHint(mac) ?: FtmsMachineType.TREADMILL
    }

    private fun applyFtmsSample(
        cl: ClassLoader,
        manager: Any,
        machineType: FtmsMachineType,
        sample: FtmsSample,
    ) {
        val mac = OppoReflect.readFieldString(manager, "e").orEmpty()
        val aggregator = FtmsSessionRuntime.currentAggregator(mac) ?: return
        val nowMs = System.currentTimeMillis()
        val watchHr = WatchHrBridge.latestHrSample(nowMs)
        val snap = aggregator.ingest(sample, watchHr?.bpm, nowMs, watchHrIsLive = watchHr?.isLive == true)

        if (loggedFirstTelemetry.compareAndSet(false, true)) {
            BridgeLog.i(
                "ftms first telemetry: type=${machineType.name} speed=${snap.speedKmhX100} " +
                    "dist=${snap.totalDistanceMeters} elapsed=${snap.elapsedTimeSec} hr=${snap.heartRateBpm}",
            )
        }

        val extStep = OppoReflect.readField(manager, "j")?.let { ext ->
            runCatching { (OppoReflect.call(ext, "b", 18, 2) as? Number)?.toInt() }.getOrNull()
        }?.takeIf { it > 0 }

        val step = if (machineType == FtmsMachineType.TREADMILL) {
            extStep ?: snap.stepCount
        } else {
            snap.stepCount.takeIf { it > 0 } ?: extStep ?: 0
        }
        val runDataClass = cl.loadClass(OppoHostContract.RUN_DATA)
        val runData = runDataClass.getConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
        ).newInstance(
            snap.totalDistanceMeters,
            snap.speedKmhX100,
            step,
            snap.totalEnergyKcal,
            snap.heartRateBpm,
            snap.elapsedTimeSec,
            snap.isPaused,
            snap.timestampMs,
        )

        synchronized(manager) {
            OppoReflect.set(manager, "k", runData)
            if (snap.isActivelyMoving) {
                val allowed = if (OppoReflect.readField(manager, "i") == null) setOf(0, 2, 3) else setOf(0, 2)
                updateHostStatus(manager, targetStatus = 1, allowedCurrentStates = allowed)
            }
            OppoReflect.readField(manager, "i")?.let { session ->
                OppoReflect.call(session, "b", runData)
            }
            OppoReflect.call(manager, "e")?.let { runDataLd ->
                OppoReflect.call(runDataLd, "postValue", runData)
            }
        }
    }

    private fun updateHostStatus(manager: Any, targetStatus: Int, allowedCurrentStates: Set<Int>? = null) {
        val current = (OppoReflect.readField(manager, "d") as? Number)?.toInt() ?: 0
        if (allowedCurrentStates != null && current !in allowedCurrentStates) return
        if (current == targetStatus) return
        OppoReflect.set(manager, "d", targetStatus)
        OppoReflect.call(manager, "f")?.let { statusLd ->
            OppoReflect.call(statusLd, "postValue", targetStatus)
        }
    }

    private fun subscribeDirectNotifyChar(
        bleClient: Any,
        gatt: BluetoothGatt,
        serviceUuid: UUID,
        charUuid: UUID,
        onBytes: (ByteArray) -> Unit,
    ) {
        if (disconnectedGatts.contains(gatt)) return
        directNotifyHandlers.getOrPut(gatt) { ConcurrentHashMap() }[serviceUuid to charUuid] = onBytes
        val request = OppoReflect.call(bleClient, "k", serviceUuid, charUuid) ?: return
        val char = gatt.getService(serviceUuid)?.getCharacteristic(charUuid)
        if (char != null &&
            (char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0 &&
            (char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
        ) {
            OppoReflect.set(request, "a", 9)
        }
        OppoReflect.call(bleClient, "a", request)
    }

    private fun readHostUserProfile(cl: ClassLoader): UserProfile? {
        val task = runCatching {
            profileExecutor.submit<UserProfile?> { fetchHostUserProfileBlocking(cl) }
        }.getOrNull() ?: return cachedUserProfile
        val fetched = runCatching { task.get(PROFILE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            .onFailure { task.cancel(true) }
            .getOrNull()
        if (fetched != null) {
            cachedUserProfile = fetched
        }
        return fetched ?: cachedUserProfile
    }

    private fun fetchHostUserProfileBlocking(cl: ClassLoader): UserProfile? = runCatching {
        val helperClass = cl.loadClass(OppoHostContract.WEIGHT_SELECTED_PROFILE)
        val profileObj = OppoReflect.callStatic(helperClass, "f") ?: return null
        val male = (OppoReflect.readField(profileObj, "d") as? Boolean) ?: true
        val age = (OppoReflect.readField(profileObj, "e") as? Number)?.toInt()?.takeIf { it in 10..120 } ?: 28
        val heightCm = ((OppoReflect.readField(profileObj, "f") as? Number)?.toDouble() ?: 170.0)
            .takeIf { it in 80.0..240.0 } ?: 170.0
        val weightKg = ((OppoReflect.readField(profileObj, "g") as? Number)?.toDouble() ?: 65.0)
            .takeIf { it in 20.0..250.0 } ?: 65.0
        UserProfile(age = age, male = male, targetKg = weightKg, heightCm = heightCm)
    }.getOrNull()
}
