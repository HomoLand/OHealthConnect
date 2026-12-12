package io.github.homoland.ohealthconnect.hook.ftms

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineStatusKind
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineType
import io.github.homoland.ohealthconnect.device.ftms.FtmsPayloadDecoder
import io.github.homoland.ohealthconnect.device.ftms.FtmsSample
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.device.ftms.StandardFtmsPreInit
import io.github.homoland.ohealthconnect.device.ftms.vendor.LifeFitnessPlugin
import io.github.homoland.ohealthconnect.device.ftms.vendor.LifeFitnessUserDataCodec
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.ftms.watch.BleHrsGattServer
import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Fixes OPPO Health's native FTMS 0x2ACD parser, adds vendor handshakes, non-treadmill FTMS + CSC/CP + HRS, and Watch HR. */
object FtmsTreadmillBridgeHook {
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val bypassDeferredInit = ThreadLocal<Boolean>()
    private val loggedFirstTelemetry = AtomicBoolean(false)

    fun install(cl: ClassLoader) {
        val managerClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_MANAGER)
        val notifyCallbackClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_NOTIFY_CALLBACK)
        val runningActivityClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_RUNNING_ACTIVITY)
        val connectionActivityClass = XposedApi.findClass(cl, OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY)
        val gattChannelClass = XposedApi.findClass(cl, OppoHostContract.BLE_GATT_CHANNEL)

        XposedApi.hookAfter(connectionActivityClass, "onCreate") { chain, res ->
            val activity = chain.thisObject ?: return@hookAfter res
            val mac = OppoReflect.readFieldString(activity, "k")
            if (FtmsSessionRuntime.isKnownOrActiveFtms(mac)) {
                OppoReflect.set(activity, "o", true)
            }
            res
        }

        XposedApi.hookBefore(gattChannelClass, "onCharacteristicChanged") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt ?: return@hookBefore
            val char = chain.args.getOrNull(1) as? BluetoothGattCharacteristic ?: return@hookBefore
            @Suppress("DEPRECATION")
            val bytes = (chain.args.getOrNull(2) as? ByteArray)?.clone() ?: char.value?.clone()
            LifeFitnessPlugin.onCharacteristicChanged(gatt, char.uuid, bytes)
        }

        XposedApi.hookAll(gattChannelClass, "onCharacteristicWrite") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt
            val char = chain.args.getOrNull(1) as? BluetoothGattCharacteristic
            val status = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            if (LifeFitnessPlugin.onCharacteristicWrite(gatt, char?.uuid, status)) {
                return@hookAll null
            }
            chain.proceed()
        }

        XposedApi.hookAll(gattChannelClass, "onMtuChanged") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt
            val mtu = (chain.args.getOrNull(1) as? Number)?.toInt() ?: 23
            val status = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            if (LifeFitnessPlugin.onMtuChanged(gatt, mtu, status) ||
                StandardFtmsPreInit.onMtuChanged(gatt, mtu, status)
            ) {
                return@hookAll null
            }
            chain.proceed()
        }

        XposedApi.hookAll(gattChannelClass, "onCharacteristicRead") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt
            val char = chain.args.getOrNull(1) as? BluetoothGattCharacteristic
            @Suppress("DEPRECATION")
            val bytes = (chain.args.getOrNull(2) as? ByteArray)?.clone() ?: char?.value?.clone()
            val status = if (chain.args.size >= 4) {
                (chain.args[3] as? Number)?.toInt() ?: -1
            } else {
                (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            }
            if (StandardFtmsPreInit.onCharacteristicRead(gatt, char?.uuid, bytes, status)) {
                return@hookAll null
            }
            chain.proceed()
        }

        XposedApi.hookBefore(gattChannelClass, "onConnectionStateChange") { chain ->
            val gatt = chain.args.getOrNull(0) as? BluetoothGatt ?: return@hookBefore
            val status = (chain.args.getOrNull(1) as? Number)?.toInt() ?: 0
            val newState = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
            if (status != 0 || newState == BluetoothProfile.STATE_DISCONNECTED) {
                LifeFitnessPlugin.cancel(gatt)
                StandardFtmsPreInit.cancel(gatt)
            }
        }

        XposedApi.hookAll(managerClass, "h") { chain ->
            if (bypassDeferredInit.get() == true) {
                return@hookAll chain.proceed()
            }
            val manager = chain.thisObject ?: return@hookAll chain.proceed()
            val mac = OppoReflect.readFieldString(manager, "e") ?: return@hookAll chain.proceed()
            val bleClient = OppoReflect.readField(manager, "a") ?: return@hookAll chain.proceed()
            val gattChannel = OppoReflect.readField(bleClient, "l") ?: return@hookAll chain.proceed()
            val gatt = OppoReflect.readField(gattChannel, "b") as? BluetoothGatt ?: return@hookAll chain.proceed()

            val resolvedType = detectMachineType(gatt, mac)
            loggedFirstTelemetry.set(false)
            val hasActiveRunSession = OppoReflect.readField(manager, "i") != null
            val existingAgg = FtmsSessionRuntime.currentAggregator(mac)
            if (hasActiveRunSession && existingAgg != null && existingAgg.mac.equals(mac, ignoreCase = true)) {
                existingAgg.onStatusPaused(false)
                BridgeLog.i("ftms session resumed after reconnect: type=${existingAgg.machineType.name} mac=${BridgeLog.maskedMac(mac)}")
            } else {
                FtmsSessionRuntime.startSession(mac, resolvedType)
            }
            WatchHrBridge.setSessionActive(true)

            if (LifeFitnessPlugin.matches(gatt)) {
                bgExecutor.execute {
                    val profile = readHostUserProfile(cl)
                    mainHandler.post {
                        if (OppoReflect.readField(gattChannel, "b") !== gatt) {
                            BridgeLog.i("ftms life-fitness gatt closed before handshake")
                            return@post
                        }
                        LifeFitnessPlugin.startHandshake(gatt, profile) {
                            if (OppoReflect.readField(gattChannel, "b") !== gatt) {
                                BridgeLog.i("ftms life-fitness gatt disconnected during handshake")
                                return@startHandshake
                            }
                            finishFtmsSubscriptions(cl, manager, bleClient, gatt, mac, resolvedType)
                        }
                    }
                }
                return@hookAll null
            }

            StandardFtmsPreInit.start(gatt) {
                if (OppoReflect.readField(gattChannel, "b") !== gatt) {
                    BridgeLog.i("ftms standard gatt disconnected during pre-init")
                    return@start
                }
                finishFtmsSubscriptions(cl, manager, bleClient, gatt, mac, resolvedType)
            }
            null
        }

        // Disable OPPO Health's g1(13) multi-packet gluing on 0x2ACD so every FTMS notification is decoded intact.
        XposedApi.hookAfter(notifyCallbackClass, "b") { chain, res ->
            val cb = chain.thisObject ?: return@hookAfter res
            val mode = (OppoReflect.readField(cb, "i") as? Number)?.toInt() ?: -1
            if (mode != 1) return@hookAfter res
            val manager = OppoReflect.readField(cb, "j") ?: return@hookAfter res
            val bleClient = OppoReflect.readField(manager, "a") ?: return@hookAfter res
            val dispatcher = runCatching { OppoReflect.call(bleClient, "e") }.getOrNull() ?: return@hookAfter res
            val subMap = OppoReflect.readField(dispatcher, "j") as? Map<*, *> ?: return@hookAfter res
            val sub = subMap[FtmsUuids.FTMS_SERVICE.toString() + FtmsUuids.TREADMILL_DATA.toString()]
                ?: return@hookAfter res
            runCatching {
                OppoReflect.set(sub, "a", null)
                OppoReflect.set(sub, "b", null)
                OppoReflect.set(sub, "d", 0)
            }
            res
        }

        XposedApi.hookBefore(managerClass, "i") { chain ->
            val manager = chain.thisObject ?: return@hookBefore
            val mac = OppoReflect.readFieldString(manager, "e")
            LifeFitnessPlugin.cancel(null)
            StandardFtmsPreInit.cancel(null)
            FtmsSessionRuntime.finishAndSnapshot(mac)
            WatchHrBridge.setSessionActive(false)
            BleHrsGattServer.stop()
        }

        XposedApi.hookAll(notifyCallbackClass, "onCharacteristicChanged") { chain ->
            val cb = chain.thisObject
            val mode = cb?.let { (OppoReflect.readField(it, "i") as? Number)?.toInt() } ?: -1
            val manager = cb?.let { OppoReflect.readField(it, "j") }
            val bytes = chain.args.firstOrNull() as? ByteArray

            if (manager != null && bytes != null && mode == 4) {
                val parsedStatus = FtmsPayloadDecoder.decodeMachineStatus(bytes)
                if (parsedStatus != null) {
                    BridgeLog.i(
                        "ftms machine-status kind=${parsedStatus.kind.name} " +
                            "opcode=0x%02X hex=${LifeFitnessUserDataCodec.toHex(bytes)}".format(parsedStatus.opcode),
                    )
                    when (parsedStatus.kind) {
                        FtmsMachineStatusKind.RESET -> {
                            FtmsSessionRuntime.currentAggregator()?.onStatusPaused(true)
                            val prevStatus = (OppoReflect.readField(manager, "d") as? Number)?.toInt() ?: 0
                            if (prevStatus == 1) {
                                OppoReflect.set(manager, "d", 2)
                                OppoReflect.call(manager, "f")?.let { statusLd ->
                                    OppoReflect.call(statusLd, "postValue", 2)
                                }
                            }
                            return@hookAll null
                        }
                        FtmsMachineStatusKind.PAUSED_BY_USER -> {
                            FtmsSessionRuntime.currentAggregator()?.onStatusPaused(true)
                            if (parsedStatus.isShortPauseQuirk) {
                                val prevStatus = (OppoReflect.readField(manager, "d") as? Number)?.toInt() ?: 0
                                if (prevStatus != 2) {
                                    OppoReflect.set(manager, "d", 2)
                                    OppoReflect.call(manager, "f")?.let { statusLd ->
                                        OppoReflect.call(statusLd, "postValue", 2)
                                    }
                                }
                                return@hookAll null
                            }
                            return@hookAll chain.proceed()
                        }
                        FtmsMachineStatusKind.STOPPED_BY_USER,
                        FtmsMachineStatusKind.STOPPED_BY_SAFETY_KEY,
                        -> {
                            FtmsSessionRuntime.currentAggregator()?.onStatusPaused(true)
                            return@hookAll chain.proceed()
                        }
                        FtmsMachineStatusKind.STARTED_OR_RESUMED -> {
                            FtmsSessionRuntime.currentAggregator()?.onStatusPaused(false)
                            return@hookAll chain.proceed()
                        }
                        FtmsMachineStatusKind.TARGET_CHANGED,
                        FtmsMachineStatusKind.SPIN_DOWN_STATUS,
                        FtmsMachineStatusKind.CONTROL_PERMISSION_LOST,
                        FtmsMachineStatusKind.UNKNOWN,
                        -> return@hookAll null
                    }
                }
                return@hookAll chain.proceed()
            }

            if (manager != null && bytes != null && mode != 3 && mode != 4) {
                val sample = FtmsPayloadDecoder.decode(FtmsMachineType.TREADMILL, bytes)
                if (sample != null) {
                    applyFtmsSample(cl, manager, FtmsMachineType.TREADMILL, sample)
                }
                return@hookAll null
            }

            chain.proceed()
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

    private fun finishFtmsSubscriptions(
        cl: ClassLoader,
        manager: Any,
        bleClient: Any,
        gatt: BluetoothGatt,
        mac: String,
        resolvedType: FtmsMachineType,
    ) {
        subscribeTrainingStatusIfSupported(cl, bleClient, gatt, mac)
        bypassDeferredInit.set(true)
        try {
            OppoReflect.call(manager, "h")
        } finally {
            bypassDeferredInit.set(false)
        }
        subscribeAdditionalFtmsAndHrs(cl, manager, bleClient, gatt, mac, resolvedType)
        OppoReflect.context()?.let { BleHrsGattServer.start(it) }
    }

    private fun subscribeTrainingStatusIfSupported(
        cl: ClassLoader,
        bleClient: Any,
        gatt: BluetoothGatt,
        mac: String,
    ) {
        val trainingChar = gatt.getService(FtmsUuids.FTMS_SERVICE)
            ?.getCharacteristic(FtmsUuids.TRAINING_STATUS) ?: return
        if ((trainingChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) return
        subscribeNotifyChar(cl, bleClient, FtmsUuids.FTMS_SERVICE, FtmsUuids.TRAINING_STATUS) { bytes ->
            val status = FtmsPayloadDecoder.decodeTrainingStatus(bytes) ?: return@subscribeNotifyChar
            BridgeLog.i(
                "ftms training-status code=0x%02X name=${status.statusName} text=${status.statusString.orEmpty()}"
                    .format(status.statusCode),
            )
            val agg = FtmsSessionRuntime.currentAggregator(mac) ?: return@subscribeNotifyChar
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
        val hasTreadmillChar = ftmsService?.getCharacteristic(FtmsUuids.TREADMILL_DATA) != null
        var subscribedPrimaryFtms = hasTreadmillChar

        if (ftmsService != null && !hasTreadmillChar) {
            val activeCharUuid = resolvedType.dataCharUuid
            if (activeCharUuid != null && ftmsService.getCharacteristic(activeCharUuid) != null) {
                subscribedPrimaryFtms = true
                subscribeNotifyChar(cl, bleClient, FtmsUuids.FTMS_SERVICE, activeCharUuid) { bytes ->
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
                subscribeNotifyChar(
                    cl,
                    bleClient,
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
                subscribeNotifyChar(cl, bleClient, FtmsUuids.CSC_SERVICE, FtmsUuids.CSC_MEASUREMENT) { bytes ->
                    FtmsPayloadDecoder.decodeCscMeasurement(bytes, cscState.get())?.let { decoded ->
                        cscState.set(decoded.state)
                        applyFtmsSample(cl, manager, FtmsMachineType.INDOOR_BIKE, decoded.sample)
                    }
                }
            }
        }

        val hrsChar = gatt.getService(FtmsUuids.HRS_SERVICE)?.getCharacteristic(FtmsUuids.HR_MEASUREMENT)
        if (hrsChar != null) {
            subscribeNotifyChar(cl, bleClient, FtmsUuids.HRS_SERVICE, FtmsUuids.HR_MEASUREMENT) { bytes ->
                FtmsPayloadDecoder.decodeHrMeasurement(bytes)?.let { bpm ->
                    FtmsSessionRuntime.currentAggregator(mac)?.onMachineHr(bpm)
                }
            }
        }
    }

    private fun detectMachineType(gatt: BluetoothGatt, mac: String): FtmsMachineType {
        val ftms = gatt.getService(FtmsUuids.FTMS_SERVICE)
        if (ftms != null) {
            if (ftms.getCharacteristic(FtmsUuids.TREADMILL_DATA) != null) return FtmsMachineType.TREADMILL
            if (ftms.getCharacteristic(FtmsUuids.CROSS_TRAINER_DATA) != null) return FtmsMachineType.CROSS_TRAINER
            if (ftms.getCharacteristic(FtmsUuids.STEP_CLIMBER_DATA) != null) return FtmsMachineType.STEP_CLIMBER
            if (ftms.getCharacteristic(FtmsUuids.STAIR_CLIMBER_DATA) != null) return FtmsMachineType.STAIR_CLIMBER
            if (ftms.getCharacteristic(FtmsUuids.ROWER_DATA) != null) return FtmsMachineType.ROWER
            if (ftms.getCharacteristic(FtmsUuids.INDOOR_BIKE_DATA) != null) return FtmsMachineType.INDOOR_BIKE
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
        val aggregator = FtmsSessionRuntime.currentAggregator(mac)
            ?: FtmsSessionRuntime.startSession(mac, machineType)
        val nowMs = System.currentTimeMillis()
        val watchHr = WatchHrBridge.latestHrBpm(nowMs)
        val snap = aggregator.ingest(sample, watchHr, nowMs)

        if (loggedFirstTelemetry.compareAndSet(false, true)) {
            BridgeLog.i(
                "ftms first telemetry: type=${machineType.name} speed=${snap.speedKmhX100} " +
                    "dist=${snap.totalDistanceMeters} elapsed=${snap.elapsedTimeSec} hr=${snap.heartRateBpm}",
            )
        }

        val extStep = OppoReflect.readField(manager, "j")?.let { ext ->
            runCatching { (OppoReflect.call(ext, "b", 18, 2) as? Number)?.toInt() }.getOrNull()
        }?.takeIf { it > 0 }

        val step = extStep ?: snap.stepCount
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

        val isActivelyMoving = !snap.isPaused &&
            (snap.elapsedTimeSec > 0 || snap.speedKmhX100 > 0 || snap.totalDistanceMeters > 0)

        synchronized(manager) {
            OppoReflect.set(manager, "k", runData)
            if (isActivelyMoving) {
                val currentStatus = (OppoReflect.readField(manager, "d") as? Number)?.toInt() ?: 0
                if (currentStatus != 1) {
                    OppoReflect.set(manager, "d", 1)
                    OppoReflect.call(manager, "f")?.let { statusLd ->
                        OppoReflect.call(statusLd, "postValue", 1)
                    }
                }
            }
            OppoReflect.readField(manager, "i")?.let { session ->
                OppoReflect.call(session, "b", runData)
            }
            OppoReflect.call(manager, "e")?.let { runDataLd ->
                OppoReflect.call(runDataLd, "postValue", runData)
            }
        }
    }

    private fun subscribeNotifyChar(
        cl: ClassLoader,
        bleClient: Any,
        serviceUuid: UUID,
        charUuid: UUID,
        onBytes: (ByteArray) -> Unit,
    ) {
        val actionCallbackIface = cl.loadClass(OppoHostContract.BLE_ACTION_CALLBACK)
        val notifyListenerIface = cl.loadClass(OppoHostContract.BLE_NOTIFY_LISTENER)

        val listenerProxy = Proxy.newProxyInstance(cl, arrayOf(notifyListenerIface)) { _, method, args ->
            if (method.name == "onCharacteristicChanged") {
                val bytes = args?.firstOrNull() as? ByteArray
                if (bytes != null) onBytes(bytes)
            }
            null
        }

        val callbackProxy = Proxy.newProxyInstance(cl, arrayOf(actionCallbackIface)) { _, method, _ ->
            if (method.name == "b") {
                val sub = OppoReflect.call(bleClient, "c", serviceUuid, charUuid)
                if (sub != null) OppoReflect.set(sub, "c", listenerProxy)
            }
            null
        }

        val subImmediate = OppoReflect.call(bleClient, "c", serviceUuid, charUuid)
        if (subImmediate != null) OppoReflect.set(subImmediate, "c", listenerProxy)

        val request = OppoReflect.call(bleClient, "k", serviceUuid, charUuid) ?: return
        OppoReflect.set(request, "c", callbackProxy)
        OppoReflect.call(bleClient, "a", request)
    }

    private fun readHostUserProfile(cl: ClassLoader): UserProfile? = runCatching {
        val helperClass = cl.loadClass(OppoHostContract.WEIGHT_SELECTED_PROFILE)
        val profileObj = OppoReflect.callStatic(helperClass, "f") ?: return null
        val male = (OppoReflect.readField(profileObj, "d") as? Boolean) ?: true
        val age = ((OppoReflect.readField(profileObj, "e") as? Number)?.toInt() ?: 28).coerceIn(10, 120)
        val heightCm = ((OppoReflect.readField(profileObj, "f") as? Number)?.toDouble() ?: 170.0)
            .takeIf { it in 80.0..240.0 } ?: 170.0
        val weightKg = ((OppoReflect.readField(profileObj, "g") as? Number)?.toDouble() ?: 65.0)
            .takeIf { it in 20.0..250.0 } ?: 65.0
        UserProfile(age = age, male = male, targetKg = weightKg, heightCm = heightCm)
    }.getOrNull()
}
