package io.github.homoland.ohealthconnect.hook.ftms

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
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
import io.github.homoland.ohealthconnect.device.ftms.FtmsSampleAggregator
import io.github.homoland.ohealthconnect.device.ftms.FtmsTreadmillMode
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.ftms.watch.BleHrsGattServer
import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.LinkedList
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Fixes OPPO Health's native FTMS 0x2ACD parser, adds vendor handshakes, non-treadmill FTMS + CSC/CP + HRS, and Watch HR. */
object FtmsTreadmillBridgeHook {
    private const val PROFILE_READ_TIMEOUT_MS = 800L
    private const val BLE_HRS_CACHE_FILE = "ohealthconnect_ble_hrs_pref.txt"
    private const val MODE_SELECTOR_BAR_TAG = "ohealthconnect_treadmill_mode_bar"
    internal const val TREADMILL_NOTIFICATION_REUSE_FLAGS =
        Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
            Intent.FLAG_ACTIVITY_SINGLE_TOP
    private val loggedFirstTelemetry = AtomicBoolean(false)
    private val loggedBleHrsDisabledGen = AtomicLong(-1L)
    private val bleHrsSessionGen = AtomicLong(0L)
    private val bleHrsStateLock = Any()
    private val changedHookDepth = ThreadLocal.withInitial { 0 }
    private val readHookDepth = ThreadLocal.withInitial { 0 }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val bleHrsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OHB-FTMS-BleHrsPref").apply { isDaemon = true }
    }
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

    @Volatile
    private var activeModePickerDialog: WeakReference<AlertDialog>? = null

    @Volatile
    private var activeModePickerActivityRef: WeakReference<Activity>? = null

    @Volatile
    private var activeRunningActivityRef: WeakReference<Activity>? = null

    private val destroyingStaleRunningActivityDepth = ThreadLocal.withInitial { 0 }

    internal data class PreservedRunningSession(
        val sessionHolder: Any?,
        val runData: Any?,
        val tipStatus: String?,
        val currentMac: String?,
        val isLocked: Boolean = false,
        val isNfc: Boolean = false,
    )

    internal fun isActivityAlive(activity: Activity?): Boolean =
        activity != null && !activity.isFinishing && !activity.isDestroyed

    internal fun isStaleRunningActivity(
        candidate: Any,
        currentActive: Any?,
        isCurrentActiveAlive: Boolean,
    ): Boolean = currentActive != null && currentActive !== candidate && isCurrentActiveAlive

    internal fun shouldSuppressManagerStopOnDestroy(
        candidate: Any,
        currentActive: Any?,
        isCurrentActiveAlive: Boolean,
        isChangingConfigurations: Boolean,
    ): Boolean = isChangingConfigurations || isStaleRunningActivity(candidate, currentActive, isCurrentActiveAlive)

    internal fun applyTreadmillNotificationReuseFlags(intent: Intent): Intent {
        intent.addFlags(TREADMILL_NOTIFICATION_REUSE_FLAGS)
        return intent
    }

    internal fun shouldRedirectNotificationToTreadmill(
        hasAliveRunningActivity: Boolean,
        isLockScreenService: Boolean,
        isTreadmillLockService: Boolean,
        hasActiveFtmsSession: Boolean,
        isPhoneSportActive: Boolean,
    ): Boolean {
        if (!hasAliveRunningActivity || !isLockScreenService) return false
        if (isTreadmillLockService) return true
        return hasActiveFtmsSession && !isPhoneSportActive
    }

    internal fun shouldSkipLockScreenServiceRefresh(
        isTreadmillLockService: Boolean,
        hasAliveRunningActivity: Boolean,
    ): Boolean = isTreadmillLockService && hasAliveRunningActivity

    internal fun isLockScreenService(
        context: Any,
        expectedClassName: String = OppoHostContract.LOCK_SCREEN_SERVICE,
    ): Boolean = context.javaClass.name == expectedClassName

    internal fun isTreadmillLockService(
        context: Any,
        expectedClassName: String = OppoHostContract.LOCK_SCREEN_SERVICE,
    ): Boolean = isLockScreenService(context, expectedClassName) &&
        OppoReflect.readField(context, "p") == true

    internal fun isPhoneSportActive(cl: ClassLoader): Boolean = runCatching {
        val managerClass = XposedApi.findClass(cl, OppoHostContract.MOVE_LIFECYCLE_MANAGER)
        val instance = OppoReflect.readStatic(managerClass, "INSTANCE") ?: return@runCatching true
        OppoReflect.call(instance, "e") == true
    }.onFailure {
        if (it is VirtualMachineError) throw it
    }.getOrDefault(true)

    internal fun captureRunningSession(activity: Any): PreservedRunningSession? {
        val vm = OppoReflect.readField(activity, "u") ?: return null
        val sessionHolder = OppoReflect.readField(vm, "k") ?: return null
        val manager = OppoReflect.readField(vm, "j") ?: return null
        val activeSession = synchronized(manager) { OppoReflect.readField(manager, "i") }
        if (activeSession !== sessionHolder) return null
        val runData = OppoReflect.readField(activity, "E")
        val tipStatus = OppoReflect.readFieldString(activity, "F")
        val currentMac = OppoReflect.readFieldString(activity, "I")
        val isLocked = OppoReflect.readField(activity, "C") == true
        val isNfc = OppoReflect.readField(activity, "L") == true
        return PreservedRunningSession(
            sessionHolder = sessionHolder,
            runData = runData,
            tipStatus = tipStatus,
            currentMac = currentMac,
            isLocked = isLocked,
            isNfc = isNfc,
        )
    }

    internal fun restoreRunningSession(activity: Any, preserved: PreservedRunningSession) {
        val vm = OppoReflect.readField(activity, "u")
        val manager = vm?.let { OppoReflect.readField(it, "j") }
        if (preserved.sessionHolder != null) {
            if (vm != null) {
                OppoReflect.set(vm, "k", preserved.sessionHolder)
            }
            if (manager != null) {
                synchronized(manager) {
                    OppoReflect.set(manager, "i", preserved.sessionHolder)
                }
            }
        }
        if (OppoReflect.readFieldString(activity, "I").isNullOrBlank() && !preserved.currentMac.isNullOrBlank()) {
            OppoReflect.set(activity, "I", preserved.currentMac)
        }
        if (OppoReflect.readField(activity, "E") == null && preserved.runData != null) {
            OppoReflect.set(activity, "E", preserved.runData)
        }
        if (OppoReflect.readFieldString(activity, "F").isNullOrBlank() && !preserved.tipStatus.isNullOrBlank()) {
            OppoReflect.set(activity, "F", preserved.tipStatus)
        }
        if (preserved.isLocked && OppoReflect.readField(activity, "C") != true) {
            OppoReflect.set(activity, "C", true)
        }
        if (preserved.isNfc && OppoReflect.readField(activity, "L") != true) {
            OppoReflect.set(activity, "L", true)
        }
    }

    internal fun retirePreviousRunningActivity(previous: Any) {
        val vm = runCatching { OppoReflect.readField(previous, "u") }.onFailure {
            if (it is VirtualMachineError) throw it
        }.getOrNull()
        val manager = vm?.let {
            runCatching { OppoReflect.readField(it, "j") }.onFailure { err ->
                if (err is VirtualMachineError) throw err
            }.getOrNull()
        }
        if (manager != null) {
            val observerBindings = arrayOf(
                "e" to "Q",
                "d" to "R",
                "f" to "S",
            )
            for ((liveDataMethod, observerField) in observerBindings) {
                runCatching {
                    val observer = OppoReflect.readField(previous, observerField) ?: return@runCatching
                    val liveData = OppoReflect.call(manager, liveDataMethod) ?: return@runCatching
                    OppoReflect.call(liveData, "removeObserver", observer)
                }.onFailure {
                    if (it is VirtualMachineError) throw it
                    BridgeLog.e("ftms failed detaching previous $observerField observer", it)
                }
            }
        }
        runCatching {
            val alarm = OppoReflect.readField(previous, "M")
            if (alarm != null) {
                OppoReflect.call(alarm, "e")
            }
        }.onFailure {
            if (it is VirtualMachineError) throw it
            BridgeLog.e("ftms failed cancelling previous alarm scheduler", it)
        }
        runCatching {
            val dialog = OppoReflect.readField(previous, "H")
            if (dialog != null && OppoReflect.call(dialog, "isShowing") == true) {
                OppoReflect.call(dialog, "dismiss")
            }
        }.onFailure {
            if (it is VirtualMachineError) throw it
            BridgeLog.e("ftms failed dismissing previous dialog", it)
        }
        if (previous is Activity) {
            dismissModePickerDialog(onlyIfActivity = previous)
            if (isActivityAlive(previous)) {
                runCatching { previous.finish() }.onFailure {
                    if (it is VirtualMachineError) throw it
                    BridgeLog.e("ftms failed finishing previous TreadmillRunningActivity", it)
                }
            }
        } else {
            runCatching { OppoReflect.call(previous, "finish") }.onFailure {
                if (it is VirtualMachineError) throw it
                BridgeLog.e("ftms failed finishing previous running activity fixture", it)
            }
        }
    }

    fun install(cl: ClassLoader) {
        val managerClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_MANAGER)
        val runningActivityClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_RUNNING_ACTIVITY)
        val connectionActivityClass = XposedApi.findClass(cl, OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY)
        val bleClientClass = XposedApi.findClass(cl, OppoHostContract.BLE_CLIENT)
        val gattChannelClass = XposedApi.findClass(cl, OppoHostContract.BLE_GATT_CHANNEL)
        val bleActionCallbackClass = XposedApi.findClass(cl, OppoHostContract.BLE_ACTION_CALLBACK)
        val bleActionCallbackMethod = OppoHostContract.BLE_ACTION_CALLBACK_METHOD

        val enableKeepRun = { activity: Any ->
            val mac = OppoReflect.readFieldString(activity, "k")
            if (FtmsSessionRuntime.isKnownOrRecoverableFtms(OppoReflect.context(), mac)) {
                OppoReflect.set(activity, "o", true)
            }
        }
        XposedApi.hookAfter(connectionActivityClass, "onCreate") { chain, res ->
            chain.thisObject?.let { activity ->
                activeConnectionActivityRef = WeakReference(activity)
                enableKeepRun(activity)
                updateConnectionModeSelector(activity)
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
                updateConnectionModeSelector(activity)
            }
            res
        }
        XposedApi.hookAfter(connectionActivityClass, "j6") { chain, res ->
            chain.args.firstOrNull()?.let { activity ->
                activeConnectionActivityRef = WeakReference(activity)
                updateConnectionModeSelector(activity)
            }
            res
        }
        XposedApi.hookBefore(connectionActivityClass, "m6") { chain ->
            val activity = chain.thisObject ?: return@hookBefore
            val vm = OppoReflect.readField(activity, "m")
            val manager = vm?.let { OppoReflect.readField(it, "j") }
            val managerMac = manager?.let { OppoReflect.readFieldString(it, "e") }
            val currentK = OppoReflect.readFieldString(activity, "k")
            val effectiveMac = FtmsSessionRuntime.resolveEffectiveMac(currentK, managerMac)
            if (effectiveMac != null && effectiveMac != currentK) {
                OppoReflect.set(activity, "k", effectiveMac)
                enableKeepRun(activity)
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

        XposedApi.hookBefore(bleClientClass, "a") { chain ->
            val request = chain.args.firstOrNull() ?: return@hookBefore
            val opType = (OppoReflect.call(request, "b") as? Number)?.toInt() ?: return@hookBefore
            if (opType != 1) return@hookBefore
            val origCb = OppoReflect.readField(request, "c") ?: return@hookBefore
            if (Proxy.isProxyClass(origCb.javaClass)) return@hookBefore
            val manager = OppoReflect.readField(origCb, "j") ?: return@hookBefore
            if (!managerClass.isInstance(manager)) return@hookBefore
            val requestBleClient = OppoReflect.readField(request, "b")
            val proxyCb = OppoReflect.newProxy(cl, bleActionCallbackClass) { method, args ->
                if (method.name == bleActionCallbackMethod) {
                    val result = args?.firstOrNull()
                    if (shouldIgnoreStaleConnectCallback(manager, requestBleClient)) {
                        return@newProxy null
                    }
                    if (handleNullConnectResult(manager, result)) {
                        return@newProxy null
                    }
                    val code = (OppoReflect.readField(result!!, "a") as? Number)?.toInt()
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
                            return@newProxy null
                        }
                        return@newProxy OppoReflect.call(origCb, bleActionCallbackMethod, result)
                    }
                    OppoReflect.set(manager, "c", 0)
                    val bleClient = OppoReflect.readField(manager, "a")
                    if (bleClient == null) {
                        OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
                        return@newProxy null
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
                } else {
                    try {
                        method.invoke(origCb, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                }
            }
            OppoReflect.set(request, "c", proxyCb)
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
                stopBleHrs()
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
                    BridgeLog.i("ftms deferred bleClient op=$opType while handshake active")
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

        XposedApi.hookAll(managerClass, "i") { chain ->
            if ((destroyingStaleRunningActivityDepth.get() ?: 0) > 0) {
                BridgeLog.i("ftms suppressed manager.i() during TreadmillRunningActivity.onDestroy()")
                return@hookAll null
            }
            val manager = chain.thisObject
            if (manager != null) {
                FtmsSessionRuntime.cancelActiveQrScan()
                val mac = OppoReflect.readFieldString(manager, "e")
                val hasActiveHostSession = OppoReflect.readField(manager, "i") != null
                val clearRecovery = FtmsSessionRuntime.shouldClearPersistedRecoveryOnStop(mac, hasActiveHostSession)
                val gatt = gattOf(manager)
                if (gatt != null) {
                    directNotifyHandlers.remove(gatt)
                }
                FtmsHandshakeCoordinator.cancel(gatt)
                FtmsSessionRuntime.finishAndSnapshot(mac, clearPersistedRecovery = clearRecovery)
                WatchHrBridge.setSessionActive(false)
                stopBleHrs()
            }
            chain.proceed()
        }

        XposedApi.hookAll(runningActivityClass, "onCreate") { chain ->
            val activity = chain.thisObject as? Activity
            val previous = activeRunningActivityRef?.get()
            val preserved = if (
                activity != null &&
                previous != null &&
                previous !== activity &&
                isActivityAlive(previous)
            ) {
                captureRunningSession(previous)
            } else {
                null
            }
            val result = chain.proceed()
            if (activity != null) {
                activeRunningActivityRef = WeakReference(activity)
                if (preserved != null && previous != null) {
                    runCatching {
                        restoreRunningSession(activity, preserved)
                        retirePreviousRunningActivity(previous)
                        OppoReflect.call(activity, "l6")
                        BridgeLog.i("ftms preserved active TreadmillRunningActivity session across duplicate instance")
                    }.onFailure {
                        if (it is VirtualMachineError) throw it
                        BridgeLog.e("ftms restore duplicate TreadmillRunningActivity failed", it)
                    }
                }
                val mac = OppoReflect.readFieldString(activity, "I")
                FtmsSessionRuntime.markSessionEnteredRunning(mac)
                FtmsSessionRuntime.currentAggregator()?.let { agg ->
                    FtmsSessionRuntime.markWorkoutConfirmed(
                        OppoReflect.context(),
                        agg.mac,
                        agg.machineType,
                        preserveExistingStartTime = true,
                    )
                }
            }
            result
        }

        XposedApi.hookAfter(runningActivityClass, "l6") { chain, res ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter res
            configureRunningModeBanner(activity)
            res
        }

        XposedApi.hookAfter(runningActivityClass, "r6") { chain, res ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter res
            val agg = FtmsSessionRuntime.currentAggregator() ?: return@hookAfter res
            applyRunningBanner(activity, agg)
            res
        }

        XposedApi.hookAll(runningActivityClass, "onDestroy") { chain ->
            val activity = chain.thisObject as? Activity
            val currentActive = activeRunningActivityRef?.get()
            val suppressStop = activity != null && shouldSuppressManagerStopOnDestroy(
                candidate = activity,
                currentActive = currentActive,
                isCurrentActiveAlive = isActivityAlive(currentActive),
                isChangingConfigurations = activity.isChangingConfigurations && !activity.isFinishing,
            )
            if (suppressStop) {
                destroyingStaleRunningActivityDepth.set((destroyingStaleRunningActivityDepth.get() ?: 0) + 1)
            }
            try {
                chain.proceed()
            } finally {
                if (suppressStop) {
                    destroyingStaleRunningActivityDepth.set(
                        ((destroyingStaleRunningActivityDepth.get() ?: 1) - 1).coerceAtLeast(0),
                    )
                }
                if (activity != null) {
                    dismissModePickerDialog(onlyIfActivity = activity)
                    if (activeRunningActivityRef?.get() === activity) {
                        activeRunningActivityRef = null
                    }
                }
            }
        }

        runCatching {
            val lockNotifHelperClass = XposedApi.findClass(cl, OppoHostContract.LOCK_NOTIFICATION_HELPER)
            XposedApi.hookAfter(lockNotifHelperClass, "a") { chain, res ->
                val isTreadmill = chain.args.firstOrNull() as? Boolean ?: false
                val resultIntent = res as? Intent
                if (isTreadmill && resultIntent != null) {
                    return@hookAfter applyTreadmillNotificationReuseFlags(resultIntent)
                }
                if (!isTreadmill) {
                    val service = chain.thisObject?.let { OppoReflect.readField(it, "a") as? Context }
                    val hasAlive = isActivityAlive(activeRunningActivityRef?.get())
                    val isLockService = service != null && isLockScreenService(service)
                    val isTreadmillService = isLockService && isTreadmillLockService(service!!)
                    if (
                        service != null &&
                        shouldRedirectNotificationToTreadmill(
                            hasAliveRunningActivity = hasAlive,
                            isLockScreenService = isLockService,
                            isTreadmillLockService = isTreadmillService,
                            hasActiveFtmsSession = FtmsSessionRuntime.currentAggregator() != null,
                            isPhoneSportActive = if (hasAlive && isLockService && !isTreadmillService) {
                                isPhoneSportActive(cl)
                            } else {
                                false
                            },
                        )
                    ) {
                        BridgeLog.i("ftms redirected LockNotificationHelper intent to TreadmillRunningActivity")
                        return@hookAfter applyTreadmillNotificationReuseFlags(Intent(service, runningActivityClass))
                    }
                }
                res
            }
        }.onFailure {
            if (it is VirtualMachineError) throw it
            BridgeLog.e("ftms hook LockNotificationHelper failed", it)
        }

        runCatching {
            val phoneCastNotifHelperClass = XposedApi.findClass(cl, OppoHostContract.PHONE_SPORT_CAST_NOTIFICATION_HELPER)
            XposedApi.hookAll(phoneCastNotifHelperClass, "b") { chain ->
                val ctx = chain.args.firstOrNull() as? Context
                val hasAlive = isActivityAlive(activeRunningActivityRef?.get())
                val isLockService = ctx != null && isLockScreenService(ctx)
                val isTreadmillService = isLockService && isTreadmillLockService(ctx!!)
                if (
                    ctx != null &&
                    shouldRedirectNotificationToTreadmill(
                        hasAliveRunningActivity = hasAlive,
                        isLockScreenService = isLockService,
                        isTreadmillLockService = isTreadmillService,
                        hasActiveFtmsSession = FtmsSessionRuntime.currentAggregator() != null,
                        isPhoneSportActive = if (hasAlive && isLockService && !isTreadmillService) {
                            isPhoneSportActive(cl)
                        } else {
                            false
                        },
                    )
                ) {
                    val intent = applyTreadmillNotificationReuseFlags(Intent(ctx, runningActivityClass))
                    BridgeLog.i("ftms redirected live-update notification PendingIntent to TreadmillRunningActivity")
                    return@hookAll PendingIntent.getActivity(
                        ctx,
                        561499,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                }
                chain.proceed()
            }
        }.onFailure {
            if (it is VirtualMachineError) throw it
            BridgeLog.e("ftms hook PhoneSportCastNotificationHelper failed", it)
        }

        runCatching {
            val lockScreenServiceClass = XposedApi.findClass(cl, OppoHostContract.LOCK_SCREEN_SERVICE)
            XposedApi.hookAll(lockScreenServiceClass, "d") { chain ->
                val service = chain.thisObject as? Context
                if (
                    service != null &&
                    shouldSkipLockScreenServiceRefresh(
                        isTreadmillLockService = isTreadmillLockService(service),
                        hasAliveRunningActivity = isActivityAlive(activeRunningActivityRef?.get()),
                    )
                ) {
                    BridgeLog.i("ftms skipped LockScreenService.d() refresh during active treadmill session")
                    return@hookAll null
                }
                chain.proceed()
            }
        }.onFailure {
            if (it is VirtualMachineError) throw it
            BridgeLog.e("ftms hook LockScreenService.d() failed", it)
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
        val isRecoveryReconnect = !isReconnect && FtmsSessionRuntime.isRecoveryReconnect(OppoReflect.context(), mac)
        val effectiveType = if (isReconnect) {
            existingAgg!!.onReconnected()
            BridgeLog.i("ftms session resumed after reconnect: type=${existingAgg.machineType.name} mac=${BridgeLog.maskedMac(mac)}")
            existingAgg.machineType
        } else {
            if (isRecoveryReconnect) {
                BridgeLog.i("ftms recovery reconnect detected (skipping vendor login): type=${resolvedType.name} mac=${BridgeLog.maskedMac(mac)}")
                val normMac = FtmsAdvertParser.normalizeMac(mac)
                mainHandler.post {
                    runCatching {
                        activeConnectionActivityRef?.get()?.let { actObj ->
                            if (!isActivityAlive(actObj as? Activity)) return@let
                            val actMac = OppoReflect.readFieldString(actObj, "k")
                            if (actMac.isNullOrBlank() ||
                                (normMac != null && FtmsAdvertParser.normalizeMac(actMac).equals(normMac, ignoreCase = true))
                            ) {
                                OppoReflect.set(actObj, "o", true)
                            }
                        }
                    }
                }
            }
            FtmsSessionRuntime.startSession(mac, resolvedType, isRecoveryAttempt = isRecoveryReconnect).machineType
        }
        WatchHrBridge.setSessionActive(true)
        mainHandler.post {
            activeConnectionActivityRef?.get()?.let { updateConnectionModeSelector(it) }
        }
        OppoReflect.context()?.let { maybeStartBleHrs(it) }

        val launchHandshake = {
            FtmsHandshakeCoordinator.start(
                gatt = gatt,
                profileLoader = { readHostUserProfile(cl) },
                isGattAlive = {
                    !disconnectedGatts.contains(gatt) && OppoReflect.readField(gattChannel, "b") === gatt
                },
                skipVendorLogin = isReconnect || isRecoveryReconnect,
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
                val listeners = callbackHolder?.let { OppoReflect.readField(it, "j") as? MutableCollection<*> }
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
                    val extData = createTreadmillExtData(dataCls, bytes)
                    if (OppoReflect.call(extData, "b", 18, 2) != null) {
                        OppoReflect.set(manager, "j", extData)
                    }
                }
            }
        }

        subscribeTrainingStatusIfSupported(bleClient, gatt, mac)
        subscribeAdditionalFtmsAndHrs(cl, manager, bleClient, gatt, mac, resolvedType)
        OppoReflect.context()?.let { maybeStartBleHrs(it) }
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
        val hint = FtmsSessionRuntime.machineTypeHint(mac)
            ?: FtmsSessionRuntime.persistedMachineTypeHint(OppoReflect.context(), mac)
        val ftms = gatt.getService(FtmsUuids.FTMS_SERVICE)
        if (ftms != null) {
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
        return hint ?: FtmsMachineType.TREADMILL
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
            val hasHostRunSession = OppoReflect.readField(manager, "i") != null
            if (snap.isActivelyMoving || hasHostRunSession) {
                FtmsSessionRuntime.markWorkoutConfirmed(
                    OppoReflect.context(),
                    aggregator.mac,
                    aggregator.machineType,
                    preserveExistingStartTime = true,
                )
            }
            if (snap.isActivelyMoving) {
                val allowed = if (!hasHostRunSession) setOf(0, 2, 3) else setOf(0, 2)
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

    internal data class BleHrsPrefResolution(
        val enabled: Boolean,
        val fromIpc: Boolean,
        val hasCachedValue: Boolean,
    )

    internal fun resolveBleHrsBroadcastPref(ipcValue: Boolean?, cachedRaw: String?): BleHrsPrefResolution {
        if (ipcValue != null) {
            return BleHrsPrefResolution(enabled = ipcValue, fromIpc = true, hasCachedValue = true)
        }
        return when (cachedRaw?.trim().orEmpty()) {
            "1" -> BleHrsPrefResolution(enabled = true, fromIpc = false, hasCachedValue = true)
            "0" -> BleHrsPrefResolution(enabled = false, fromIpc = false, hasCachedValue = true)
            else -> BleHrsPrefResolution(enabled = false, fromIpc = false, hasCachedValue = false)
        }
    }

    private fun stopBleHrs() {
        synchronized(bleHrsStateLock) {
            bleHrsSessionGen.incrementAndGet()
            BleHrsGattServer.stop()
        }
    }

    private fun maybeStartBleHrs(context: Context) {
        val appCtx = context.applicationContext ?: context
        val gen = bleHrsSessionGen.get()
        bleHrsExecutor.execute {
            synchronized(bleHrsStateLock) {
                if (bleHrsSessionGen.get() != gen || FtmsSessionRuntime.currentAggregator() == null) return@execute
            }
            val pref = resolveBleHrsBroadcastEnabled(appCtx)
            synchronized(bleHrsStateLock) {
                if (bleHrsSessionGen.get() != gen || FtmsSessionRuntime.currentAggregator() == null) return@execute
                if (pref.enabled) {
                    if (!pref.fromIpc) {
                        BridgeLog.i("ftms ble-hrs settings IPC unavailable; using cached setting (enabled=true)")
                    }
                    BleHrsGattServer.start(appCtx)
                } else {
                    if (loggedBleHrsDisabledGen.getAndSet(gen) != gen) {
                        val reason = when {
                            pref.fromIpc -> "disabled in module settings"
                            pref.hasCachedValue -> "disabled in cached module settings (IPC unavailable)"
                            else -> "module settings IPC unavailable and no cached setting"
                        }
                        BridgeLog.i("ftms ble-hrs skipped: $reason")
                    }
                    BleHrsGattServer.stop()
                }
            }
        }
    }

    private fun resolveBleHrsBroadcastEnabled(appCtx: Context): BleHrsPrefResolution {
        val ipcValue = MiHomeBridgeClient.readBleHrsBroadcastEnabled(appCtx)
        val dir = runCatching { appCtx.noBackupFilesDir }.getOrNull() ?: appCtx.filesDir
        val cacheFile = File(dir, BLE_HRS_CACHE_FILE)
        if (ipcValue != null) {
            writeBleHrsCacheAtomically(cacheFile, if (ipcValue) "1" else "0")
            return resolveBleHrsBroadcastPref(ipcValue, null)
        }
        val cached = runCatching {
            if (cacheFile.isFile) cacheFile.readText(Charsets.UTF_8) else null
        }.getOrNull()
        return resolveBleHrsBroadcastPref(null, cached)
    }

    private fun writeBleHrsCacheAtomically(file: File, value: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.${android.os.Process.myPid()}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(value.toByteArray(Charsets.UTF_8))
                fos.flush()
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
            }
        }
    }

    internal fun shouldShowTreadmillModeSelector(
        mac: String?,
        activeAggMac: String?,
        activeAggType: FtmsMachineType?,
        isKnownOrActiveFtms: Boolean,
        hint: FtmsMachineType?,
    ): Boolean {
        if (mac.isNullOrBlank()) return false
        val normMac = FtmsAdvertParser.normalizeMac(mac) ?: mac.trim().uppercase(Locale.US)
        if (activeAggMac != null && activeAggType != null && activeAggMac.equals(normMac, ignoreCase = true)) {
            return activeAggType == FtmsMachineType.TREADMILL
        }
        if (!isKnownOrActiveFtms) return false
        return hint == null || hint == FtmsMachineType.TREADMILL || hint == FtmsMachineType.UNKNOWN
    }

    private fun shouldShowTreadmillModeSelectorForConnection(activity: Any): Boolean {
        val mac = OppoReflect.readFieldString(activity, "k")
        val ctx = OppoReflect.context()
        val activeAgg = if (!mac.isNullOrBlank()) FtmsSessionRuntime.currentAggregator(mac) else null
        return shouldShowTreadmillModeSelector(
            mac = mac,
            activeAggMac = activeAgg?.mac,
            activeAggType = activeAgg?.machineType,
            isKnownOrActiveFtms = FtmsSessionRuntime.isKnownOrRecoverableFtms(ctx, mac),
            hint = FtmsSessionRuntime.machineTypeHint(mac)
                ?: FtmsSessionRuntime.persistedMachineTypeHint(ctx, mac),
        )
    }

    private fun updateConnectionModeSelector(activityObj: Any) {
        val activity = activityObj as? Activity ?: return
        runCatching {
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            val existing = content.findViewWithTag<LinearLayout>(MODE_SELECTOR_BAR_TAG)
            if (!shouldShowTreadmillModeSelectorForConnection(activity)) {
                existing?.visibility = View.GONE
                return
            }
            val selected = FtmsSessionRuntime.selectedTreadmillMode(activity)
            val bar = existing ?: buildConnectionModeSelectorBar(activity).also { created ->
                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                ).apply {
                    bottomMargin = dp(activity, 56)
                }
                created.setOnApplyWindowInsetsListener { v, insets ->
                    val navBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                    (v.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin = dp(activity, 56) + navBottom
                    insets
                }
                content.addView(created, lp)
                created.requestApplyInsets()
            }
            bar.visibility = View.VISIBLE
            styleConnectionModePills(activity, bar, selected)
        }.onFailure { err ->
            BridgeLog.e("ftms connection mode selector failed", err)
        }
    }

    private fun buildConnectionModeSelectorBar(activity: Activity): LinearLayout {
        val bar = LinearLayout(activity).apply {
            tag = MODE_SELECTOR_BAR_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(activity, 4).toFloat()
            setPadding(dp(activity, 6), dp(activity, 6), dp(activity, 6), dp(activity, 6))
        }
        FtmsTreadmillMode.entries.forEach { mode ->
            val pill = TextView(activity).apply {
                tag = mode
                text = mode.labelZh
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 8))
                setOnClickListener {
                    FtmsSessionRuntime.setSelectedTreadmillMode(activity, mode)
                    styleConnectionModePills(activity, bar, mode)
                }
            }
            bar.addView(pill)
        }
        return bar
    }

    private fun styleConnectionModePills(
        activity: Activity,
        bar: LinearLayout,
        selected: FtmsTreadmillMode,
    ) {
        val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        bar.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(activity, 24).toFloat()
            setColor(if (dark) 0xE6222428.toInt() else 0xF2FFFFFF.toInt())
            setStroke(dp(activity, 1), if (dark) 0x26FFFFFF else 0x18000000)
        }
        val activeBgColor = if (dark) 0xFF24B232.toInt() else 0xFF00BD13.toInt()
        val inactiveTextColor = if (dark) 0xFFB8BDC7.toInt() else 0xFF4E5561.toInt()
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i) as? TextView ?: continue
            val mode = child.tag as? FtmsTreadmillMode ?: continue
            val isSelected = mode == selected
            child.setTextColor(if (isSelected) Color.WHITE else inactiveTextColor)
            child.background = if (isSelected) {
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(activity, 18).toFloat()
                    setColor(activeBgColor)
                }
            } else {
                null
            }
        }
    }

    private fun configureRunningModeBanner(activity: Activity) {
        runCatching {
            val tipView = OppoReflect.readField(activity, "B") as? TextView ?: return
            val agg = FtmsSessionRuntime.currentAggregator()
            if (agg == null || agg.machineType != FtmsMachineType.TREADMILL) {
                tipView.setOnClickListener(null)
                tipView.isClickable = false
                if (agg != null) {
                    applyRunningBanner(activity, agg)
                }
                return
            }
            tipView.isClickable = true
            tipView.isFocusable = true
            tipView.setOnClickListener {
                showTreadmillModePickerDialog(activity)
            }
            applyRunningBanner(activity, agg)
        }
    }

    private fun applyRunningBanner(activity: Activity, agg: FtmsSampleAggregator) {
        runCatching {
            val tipView = OppoReflect.readField(activity, "B") as? TextView ?: return
            if (agg.machineType == FtmsMachineType.TREADMILL) {
                val mode = FtmsTreadmillMode.fromSportMode(agg.effectiveSportMode())
                val rawBanner = agg.latestLiveBannerText()
                val metricsOnly = rawBanner
                    ?.removePrefix("${mode.labelZh} · ")
                    ?.takeIf { it.isNotBlank() && it != mode.labelZh }
                tipView.visibility = View.VISIBLE
                tipView.text = listOfNotNull(mode.labelZh, metricsOnly, "点击切换").joinToString(" · ")
                if (!tipView.isClickable) {
                    tipView.isClickable = true
                    tipView.isFocusable = true
                    tipView.setOnClickListener {
                        showTreadmillModePickerDialog(activity)
                    }
                }
            } else {
                val banner = agg.latestLiveBannerText() ?: return
                tipView.visibility = View.VISIBLE
                tipView.text = banner
            }
        }
    }

    private fun dismissModePickerDialog(onlyIfActivity: Activity? = null) {
        val owner = activeModePickerActivityRef?.get()
        if (onlyIfActivity != null && owner != null && owner !== onlyIfActivity) {
            return
        }
        val dialog = activeModePickerDialog?.get()
        activeModePickerDialog = null
        activeModePickerActivityRef = null
        if (dialog != null && dialog.isShowing) {
            runCatching { dialog.dismiss() }
        }
    }

    private fun showTreadmillModePickerDialog(activity: Activity) {
        val agg = FtmsSessionRuntime.currentAggregator() ?: return
        if (agg.machineType != FtmsMachineType.TREADMILL || activity.isFinishing || activity.isDestroyed) return
        dismissModePickerDialog()
        val modes = FtmsTreadmillMode.entries
        val currentIndex = modes.indexOfFirst { it.sportMode == agg.effectiveSportMode() }.coerceAtLeast(0)
        val labels = modes.map { it.labelZh }.toTypedArray()
        val dialog = AlertDialog.Builder(activity)
            .setTitle("选择跑步机运动模式")
            .setSingleChoiceItems(labels, currentIndex) { dlg, which ->
                val chosen = modes[which]
                FtmsSessionRuntime.setSelectedTreadmillMode(activity, chosen)
                FtmsSessionRuntime.currentAggregator()
                    ?.takeIf { it.machineType == FtmsMachineType.TREADMILL }
                    ?.let { applyRunningBanner(activity, it) }
                dlg.dismiss()
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener {
            if (activeModePickerDialog?.get() === dialog) {
                activeModePickerDialog = null
                activeModePickerActivityRef = null
            }
        }
        activeModePickerDialog = WeakReference(dialog)
        activeModePickerActivityRef = WeakReference(activity)
        dialog.show()
    }

    /**
     * Instantiates `pr.d` (`TREADMILL_EXT_DATA`), whose 1-arg `(byte[])` constructor R8 may inline/strip
     * into its superclass `xi.e(byte[])` (`a:[B`).
     */
    internal fun createTreadmillExtData(dataCls: Class<*>, bytes: ByteArray): Any {
        val directCtor = runCatching {
            dataCls.getDeclaredConstructor(ByteArray::class.java).apply { isAccessible = true }
        }.getOrNull()
        if (directCtor != null) {
            return directCtor.newInstance(bytes)
        }
        return OppoReflect.allocateInstance(dataCls).also { instance ->
            OppoReflect.set(instance, "a", bytes)
        }
    }

    /**
     * Returns true when a connect callback belongs to a superseded `bleClient` instance
     * (after `manager.b()` replaced `manager.a` while an older message was still queued).
     */
    internal fun shouldIgnoreStaleConnectCallback(manager: Any, requestBleClient: Any?): Boolean {
        if (requestBleClient == null) return false
        return OppoReflect.readField(manager, "a") !== requestBleClient
    }

    /**
     * Handles a null connect result safely without forwarding null into the native callback
     * (`com.heytap.device.data.a.b(bVar)` immediately dereferences `bVar.a`).
     */
    internal fun handleNullConnectResult(manager: Any, result: Any?): Boolean {
        if (result != null) return false
        OppoReflect.set(manager, "c", 0)
        OppoReflect.readField(manager, "g")?.let { OppoReflect.call(it, "postValue", 0) }
        return true
    }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()
}
