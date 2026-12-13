package io.github.homoland.ohealthconnect.device.xiaomi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.EightElectrodeMetrics
import io.github.homoland.ohealthconnect.device.MeasurementRecord
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.afu.AfuGattQueue
import io.github.homoland.ohealthconnect.xiaomi.EcoCredentialResult
import java.util.UUID

/** Single-owner BLE session for Xiaomi 8-Electrode Scale Gen 1 (`yunmai.scales.ms3001`) via Eco BLE. */
@SuppressLint("MissingPermission")
internal class Ms3001GattSession(
    private val context: Context,
    private val device: BluetoothDevice,
    private val credential: EcoCredentialResult,
    private var profile: UserProfile,
    private var live: (Double) -> Unit,
    private var final: (MeasurementRecord) -> Unit,
    private var onHistory: (MeasurementRecord) -> Unit = {},
    private var onConnected: (Boolean) -> Unit,
    private var failed: (Throwable) -> Unit,
    private var closed: () -> Unit,
    private var onTokenVerified: (ByteArray) -> Unit = {},
    private var keepAliveMode: Boolean = false,
) {
    private enum class AuthStage { IDLE, WAIT_SHARE_VERIFY, WAIT_APP_VERIFY, WAIT_APP_CONFIRM, AUTHENTICATED }

    private val main = Handler(Looper.getMainLooper())
    private val scheduled = mutableSetOf<Runnable>()
    private var gatt: BluetoothGatt? = null
    private var active = true
    var connected = false; private set

    private val queue = AfuGattQueue({ gatt }, ::schedule, ::fail)
    private var protoTxChar: BluetoothGattCharacteristic? = null
    private var protoRxChar: BluetoothGattCharacteristic? = null
    private var resolvedMtu = 23
    private var mtuSettled = false
    private var servicesConfigured = false
    private var firmwareVersion = 0

    private var txChannel: EcoTxChannel? = null
    private var rxChannel: EcoRxChannel? = null

    private var authStage = AuthStage.IDLE
    private var randomApp: ByteArray? = null
    private var sessionKeys: EcoSessionKeys? = null
    private var txCounter = 0L

    private var delivered = false
    private var handoffPending = false
    private var pendingFinalRecord: MeasurementRecord? = null
    private var lockLogged = false
    private val seenHistoryTs = HashSet<Long>()
    private var pendingLockWeightKg: Double? = null
    private var lastLiveWeightKg: Double? = null
    private var lastLiveWeightLocked = false
    private var lastLiveWeightAtMs = 0L
    private var cancelPendingLock: (() -> Unit)? = null
    private var cancelSyncTimer: (() -> Unit)? = null
    private var cancelScanTimeout: (() -> Unit)? = null
    private var cancelAuthTimeout: (() -> Unit)? = null
    private var cancelSessionTimeout: (() -> Unit)? = null
    private var cancelMtuTimer: (() -> Unit)? = null
    private var cancelKeepAliveResetTimer: (() -> Unit)? = null
    private var activeScanner: BluetoothLeScanner? = null
    private var activeScanCallback: ScanCallback? = null
    private var retryCount = 0
    private var consecutiveKeepAliveFailures = 0

    fun connect() {
        check(Looper.myLooper() == main.looper)
        try {
            if (keepAliveMode) {
                connectGattInternal(device, autoConnect = true)
            } else {
                armSessionTimeout()
                startFastScanThenActiveConnect()
            }
        } catch (error: Exception) {
            fail(error)
        }
    }

    fun enterHandoff() {
        check(Looper.myLooper() == main.looper)
        handoffPending = true
        pendingFinalRecord = null
    }

    fun rebindForMeasure(
        profile: UserProfile,
        live: (Double) -> Unit,
        final: (MeasurementRecord) -> Unit,
        onHistory: (MeasurementRecord) -> Unit,
        onConnected: (Boolean) -> Unit,
        failed: (Throwable) -> Unit,
        closed: () -> Unit,
        onTokenVerified: (ByteArray) -> Unit,
    ) {
        check(Looper.myLooper() == main.looper)
        val profileChanged = this.profile != profile
        this.profile = profile
        this.live = live
        this.final = final
        this.onHistory = onHistory
        this.onConnected = onConnected
        this.failed = failed
        this.closed = closed
        this.onTokenVerified = onTokenVerified
        this.keepAliveMode = false
        this.handoffPending = false
        this.delivered = false
        this.lockLogged = false
        this.retryCount = 0
        this.consecutiveKeepAliveFailures = 0
        this.pendingLockWeightKg = null
        cancelPendingLock?.invoke()
        cancelPendingLock = null
        cancelKeepAliveResetTimer?.invoke()
        cancelKeepAliveResetTimer = null
        armSessionTimeout()
        if (connected) {
            main.post { if (active && connected) this.onConnected(true) }
        }
        val buffered = pendingFinalRecord
        if (buffered != null) {
            pendingFinalRecord = null
            main.post {
                if (active && !delivered) {
                    this.live(buffered.weightKg)
                    emitFinal(buffered)
                }
            }
            return
        }
        if (connected && !delivered && profileChanged) {
            syncUserProfileToScale()
        }
        val recentWeight = lastLiveWeightKg
        if (recentWeight != null && recentWeight > 0.0 &&
            SystemClock.elapsedRealtime() - lastLiveWeightAtMs <= HANDOFF_REPLAY_WINDOW_MS
        ) {
            val wasLocked = lastLiveWeightLocked
            main.post {
                if (active && !delivered) {
                    this.live(recentWeight)
                    if (wasLocked) armPendingLockTimeout(recentWeight)
                }
            }
        }
    }

    private fun armSessionTimeout() {
        cancelSessionTimeout?.invoke()
        cancelSessionTimeout = schedule(SESSION_TIMEOUT_MS) {
            if (!delivered) fail(IllegalStateException("小米八电极体脂秤测量超时，请确认小米运动健康未占用连接后重新上秤"))
        }
    }

    private fun armPendingLockTimeout(weightKg: Double) {
        pendingLockWeightKg = weightKg
        cancelPendingLock?.invoke()
        cancelPendingLock = schedule(BODY_COMP_WAIT_TIMEOUT_MS) {
            val weight = pendingLockWeightKg
            if (!delivered && weight != null && weight > 0.0) {
                BridgeLog.i("MS3001 body composition wait fallback elapsed; delivering weight-only")
                emitFinal(MeasurementRecord(epochSec(), weight, null))
            }
        }
    }

    private fun startFastScanThenActiveConnect() {
        if (!active || connected) return
        stopScan()
        val scanner = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
        }.getOrNull()
        if (scanner == null) {
            BridgeLog.i("MS3001 BluetoothLeScanner unavailable, starting active autoConnect GATT")
            connectGattInternal(device, autoConnect = true)
            return
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device?.address?.equals(device.address, ignoreCase = true) != true) return
                dispatch {
                    if (activeScanCallback !== this) return@dispatch
                    stopScan()
                    cancelScanTimeout?.invoke()
                    cancelScanTimeout = null
                    BridgeLog.i("MS3001 BLE advertisement discovered, connecting direct GATT")
                    connectGattInternal(result.device, autoConnect = false)
                }
            }

            override fun onScanFailed(errorCode: Int) = dispatch {
                if (activeScanCallback !== this) return@dispatch
                stopScan()
                cancelScanTimeout?.invoke()
                cancelScanTimeout = null
                BridgeLog.i("MS3001 fast BLE scan unavailable ($errorCode), switching to active autoConnect GATT")
                connectGattInternal(device, autoConnect = true)
            }
        }
        activeScanner = scanner
        activeScanCallback = callback
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, callback)
            cancelScanTimeout?.invoke()
            cancelScanTimeout = schedule(FAST_SCAN_WINDOW_MS) {
                stopScan()
                if (active && !connected && this@Ms3001GattSession.gatt == null) {
                    BridgeLog.i("MS3001 fast scan window ended, queueing active autoConnect GATT")
                    connectGattInternal(device, autoConnect = true)
                }
            }
        } catch (error: Exception) {
            stopScan()
            BridgeLog.i("MS3001 BLE scan threw ${error.javaClass.simpleName}, switching to active autoConnect GATT")
            connectGattInternal(device, autoConnect = true)
        }
    }

    private fun stopScan() {
        val scanner = activeScanner
        val callback = activeScanCallback
        activeScanner = null
        activeScanCallback = null
        cancelScanTimeout?.invoke()
        cancelScanTimeout = null
        if (scanner != null && callback != null) {
            runCatching { scanner.stopScan(callback) }
        }
    }

    private fun connectGattInternal(target: BluetoothDevice, autoConnect: Boolean) {
        if (!active) return
        cancelAuthTimeout?.invoke()
        cancelAuthTimeout = null
        cancelMtuTimer?.invoke()
        cancelMtuTimer = null
        cancelSyncTimer?.invoke()
        cancelSyncTimer = null
        mtuSettled = false
        servicesConfigured = false
        resolvedMtu = 23
        firmwareVersion = 0
        authStage = AuthStage.IDLE
        lockLogged = false
        txCounter = 0L
        txChannel?.clear()
        txChannel = null
        rxChannel?.reset()
        rxChannel = null
        queue.reset()
        randomApp?.fill(0)
        randomApp = null
        sessionKeys?.wipe()
        sessionKeys = null

        val old = gatt
        gatt = null
        if (old != null) {
            runCatching { old.disconnect() }
            runCatching { old.close() }
        }

        val btAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            fail(IllegalStateException("请开启蓝牙后重新测量"))
            return
        }

        val newGatt = target.connectGatt(context, autoConnect, callbacks, BluetoothDevice.TRANSPORT_LE)
            ?: error("无法连接小米八电极体脂秤")
        gatt = newGatt
        if (!autoConnect) {
            armAuthTimeout()
        }
    }

    private fun armAuthTimeout() {
        cancelAuthTimeout?.invoke()
        cancelAuthTimeout = schedule(CONNECT_AUTH_TIMEOUT_MS) {
            if (!connected) {
                fail(IllegalStateException("小米八电极体脂秤蓝牙认证超时，请确认小米运动健康未占用连接并重新上秤"))
            }
        }
    }

    private val callbacks = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = dispatch {
            if (gatt !== this@Ms3001GattSession.gatt) return@dispatch
            if (status != BluetoothGatt.GATT_SUCCESS || newState != BluetoothProfile.STATE_CONNECTED) {
                if (keepAliveMode) {
                    val wasConnected = connected
                    connected = false
                    servicesConfigured = false
                    authStage = AuthStage.IDLE
                    lockLogged = false
                    cancelAuthTimeout?.invoke()
                    cancelAuthTimeout = null
                    cancelSyncTimer?.invoke()
                    cancelSyncTimer = null
                    this@Ms3001GattSession.gatt = null
                    queue.reset()
                    runCatching { gatt.disconnect() }
                    runCatching { gatt.close() }
                    if (wasConnected) onConnected(false)
                    val btAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                    if (btAdapter == null || !btAdapter.isEnabled) {
                        fail(IllegalStateException("蓝牙已关闭"))
                        return@dispatch
                    }
                    consecutiveKeepAliveFailures++
                    val shift = (consecutiveKeepAliveFailures - 1).coerceIn(0, 6)
                    val delayMs = (RETRY_DELAY_MS * (1L shl shift)).coerceAtMost(30_000L)
                    schedule(delayMs) { connectGattInternal(device, autoConnect = true) }
                } else if (!delivered && retryCount < MAX_CONNECT_RETRIES) {
                    retryCount++
                    val prevWasConnected = connected
                    connected = false
                    BridgeLog.i("MS3001 GATT disconnect (status=$status, state=$newState), retrying ($retryCount/$MAX_CONNECT_RETRIES)")
                    servicesConfigured = false
                    lockLogged = false
                    cancelAuthTimeout?.invoke()
                    cancelAuthTimeout = null
                    cancelMtuTimer?.invoke()
                    cancelMtuTimer = null
                    cancelSyncTimer?.invoke()
                    cancelSyncTimer = null
                    this@Ms3001GattSession.gatt = null
                    queue.reset()
                    runCatching { gatt.disconnect() }
                    runCatching { gatt.close() }
                    if (prevWasConnected) onConnected(false)
                    schedule(RETRY_DELAY_MS) { connectGattInternal(device, autoConnect = true) }
                } else {
                    fail(IllegalStateException("小米八电极蓝牙连接断开（$status）"))
                }
            } else {
                armAuthTimeout()
                check(gatt.discoverServices()) { "无法发现小米八电极蓝牙服务" }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = dispatch {
            if (gatt !== this@Ms3001GattSession.gatt) return@dispatch
            check(status == BluetoothGatt.GATT_SUCCESS) { "发现小米八电极蓝牙服务失败（$status）" }
            if (servicesConfigured) return@dispatch
            configureServices(gatt)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = dispatch {
            if (gatt !== this@Ms3001GattSession.gatt) return@dispatch
            cancelMtuTimer?.invoke()
            cancelMtuTimer = null
            if (!mtuSettled) {
                mtuSettled = true
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) resolvedMtu = mtu
                readVersionAndSubscribe(gatt)
            }
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val value = characteristic.value?.copyOf()
            dispatch {
                if (gatt === this@Ms3001GattSession.gatt) queue.onCharacteristicRead(characteristic, value, status)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            val copy = value.copyOf()
            dispatch {
                if (gatt === this@Ms3001GattSession.gatt) queue.onCharacteristicRead(characteristic, copy, status)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            dispatch { if (gatt === this@Ms3001GattSession.gatt) queue.onDescriptorWrite(descriptor, status) }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            dispatch { if (gatt === this@Ms3001GattSession.gatt) queue.onCharacteristicWrite(characteristic, status) }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = characteristic.value?.copyOf() ?: return
            dispatch { if (gatt === this@Ms3001GattSession.gatt) onNotify(characteristic.uuid, data) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val data = value.copyOf()
            dispatch { if (gatt === this@Ms3001GattSession.gatt) onNotify(characteristic.uuid, data) }
        }
    }

    private fun configureServices(gatt: BluetoothGatt) {
        servicesConfigured = true
        val service = gatt.getService(SERVICE_FE95) ?: error("体脂秤缺少 FE95 服务")
        protoTxChar = service.getCharacteristic(CHAR_PROTO_TX) ?: error("体脂秤缺少协议发送通道")
        protoRxChar = service.getCharacteristic(CHAR_PROTO_RX) ?: error("体脂秤缺少协议接收通道")
        BridgeLog.i("MS3001 FE95 ready (txProps=${protoTxChar?.properties}, rxProps=${protoRxChar?.properties})")

        val requested = runCatching { gatt.requestMtu(512) }.getOrDefault(false)
        if (!requested) {
            mtuSettled = true
            readVersionAndSubscribe(gatt)
            return
        }
        cancelMtuTimer?.invoke()
        cancelMtuTimer = schedule(2_000L) {
            if (gatt === this@Ms3001GattSession.gatt && !mtuSettled) {
                mtuSettled = true
                readVersionAndSubscribe(gatt)
            }
        }
    }

    private fun readVersionAndSubscribe(gatt: BluetoothGatt) {
        val service = gatt.getService(SERVICE_FE95) ?: error("体脂秤缺少 FE95 服务")
        val versionChar = service.getCharacteristic(CHAR_VERSION)
        val afterVersion = {
            subscribeAll(gatt)
        }
        if (versionChar != null && (versionChar.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
            queue.enqueueRead(versionChar, "MS3001 version") { bytes ->
                firmwareVersion = parseVersion(bytes)
                afterVersion()
            }
        } else {
            afterVersion()
        }
    }

    private fun parseVersion(bytes: ByteArray?): Int {
        if (bytes == null || bytes.isEmpty()) return 0
        var v = 0
        for (i in 0 until minOf(bytes.size, 3)) {
            val shift = when (i) {
                0 -> 16
                1 -> 8
                else -> 0
            }
            v += (bytes[i].toInt() and 0xFF) shl shift
        }
        return v
    }

    private fun subscribeAll(gatt: BluetoothGatt) {
        val tx = checkNotNull(protoTxChar)
        val rx = checkNotNull(protoRxChar)
        subscribe(gatt, tx, "MS3001 TX notify") {
            subscribe(gatt, rx, "MS3001 RX notify") {
                initChannelsAndAuth()
            }
        }
    }

    private fun subscribe(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, desc: String, done: () -> Unit) {
        check(gatt.setCharacteristicNotification(characteristic, true)) { "无法开启通知：$desc" }
        val cccd = characteristic.getDescriptor(CCCD) ?: error("通知描述符不可用：$desc")
        queue.enqueueDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE, desc, done)
    }

    private fun initChannelsAndAuth() {
        val txChar = checkNotNull(protoTxChar)
        val rxChar = checkNotNull(protoRxChar)
        val useSingleCmd = firmwareVersion > 1

        txChannel = EcoTxChannel(
            mtu = resolvedMtu,
            useSingleCmd = useSingleCmd,
            writeFrame = { frame -> queue.enqueueWrite(txChar, frame, "MS3001 TX frame") },
            onSendResult = { ok ->
                if (!ok && authStage != AuthStage.AUTHENTICATED) {
                    fail(IllegalStateException("MS3001 协议发送失败"))
                }
            },
        )
        rxChannel = EcoRxChannel(
            writeAck = { frame -> queue.enqueueWrite(rxChar, frame, "MS3001 RX ack") },
            onMessage = { dataType, payload ->
                cancelSyncTimer?.invoke()
                cancelSyncTimer = null
                handleIncomingMessage(dataType, payload)
            },
        )

        BridgeLog.i("MS3001 Eco BLE starting AuthV2 (mtu=$resolvedMtu, ver=$firmwareVersion)")
        authStage = AuthStage.WAIT_SHARE_VERIFY
        txChannel?.enqueue(DATA_TYPE_AUTH, EcoProtoCodec.encodeShareAppVerify(credential.userId, credential.isOwner))
    }

    private fun onNotify(uuid: UUID, data: ByteArray) {
        when (uuid) {
            CHAR_PROTO_TX -> txChannel?.onTxNotify(data)
            CHAR_PROTO_RX -> {
                val channel = rxChannel
                channel?.onRxNotify(data)
                if (active) {
                    cancelSyncTimer?.invoke()
                    cancelSyncTimer = if (channel?.hasPendingFrames == true) {
                        schedule(2_500L) { rxChannel?.requestMissingSync() }
                    } else {
                        null
                    }
                }
            }
        }
    }

    private fun handleIncomingMessage(dataType: Byte, payload: ByteArray) {
        val raw = when (dataType) {
            DATA_TYPE_AUTH -> payload
            DATA_TYPE_ENCRYPTED -> {
                val keys = sessionKeys ?: return
                EcoBleCrypto.decryptDataPacket(keys, payload) ?: run {
                    BridgeLog.e("MS3001 failed to decrypt incoming BLE packet")
                    return
                }
            }
            else -> return
        }

        val packet = EcoProtoCodec.decodePacket(raw)
        if (packet.type == 1) {
            handleAuthPacket(packet)
        } else if (packet.type == 32 && authStage == AuthStage.AUTHENTICATED) {
            handleScalePacket(packet)
        }
    }

    private fun handleAuthPacket(packet: EcoProtoCodec.EcoPacket) {
        when (authStage) {
            AuthStage.WAIT_SHARE_VERIFY -> {
                if (packet.id != 35) return
                if (packet.resultCode != 0) {
                    fail(IllegalStateException("MS3001 共享校验被拒绝（${packet.resultCode}）"))
                    return
                }
                val rand = EcoBleCrypto.randomBytes(16)
                randomApp = rand
                authStage = AuthStage.WAIT_APP_VERIFY
                txChannel?.enqueue(DATA_TYPE_AUTH, EcoProtoCodec.encodeAppVerify(rand))
            }
            AuthStage.WAIT_APP_VERIFY -> {
                if (packet.id != 26) return
                when (val resp = EcoProtoCodec.decodeAppVerifyResponse(packet.authBytes)) {
                    is EcoProtoCodec.AppVerifyResponse.Failure -> {
                        val msg = if (resp.errorCode == 4) "MS3001 提示未绑定，请确认已使用同一账号在小米运动健康绑定"
                        else "MS3001 AuthV2 AppVerify 失败（${resp.errorCode}）"
                        fail(IllegalStateException(msg))
                    }
                    is EcoProtoCodec.AppVerifyResponse.Success -> {
                        val rApp = randomApp ?: error("Missing randomApp")
                        val candidates = listOfNotNull(credential.token, credential.fallbackToken)
                        var matchedToken: ByteArray? = null
                        var matchedKeys: EcoSessionKeys? = null
                        for (candidate in candidates) {
                            val keys = EcoBleCrypto.deriveSessionKeys(candidate, rApp, resp.randomDevice)
                            val expectedDevSign = EcoBleCrypto.hmacSha256(keys.deviceKey, resp.randomDevice + rApp)
                            if (expectedDevSign.contentEquals(resp.deviceSign)) {
                                matchedToken = candidate
                                matchedKeys = keys
                                break
                            }
                            keys.wipe()
                        }
                        if (matchedToken == null || matchedKeys == null) {
                            fail(IllegalStateException("MS3001 设备签名校验失败"))
                            return
                        }
                        if (matchedToken !== credential.token) {
                            BridgeLog.i("MS3001 fallback token verified device signature; updating active token")
                            matchedToken.copyInto(credential.token)
                            runCatching { onTokenVerified(matchedToken.copyOf()) }
                        }
                        sessionKeys = matchedKeys
                        val signApp = EcoBleCrypto.hmacSha256(matchedKeys.appKey, rApp + resp.randomDevice)
                        val companionProto = EcoProtoCodec.encodeCompanionDevice(Build.VERSION.SDK_INT, Build.MODEL.orEmpty())
                        val encCompanion = EcoBleCrypto.aesCcmEncrypt(matchedKeys.appKey, EcoBleCrypto.buildNonce(matchedKeys.appIV, 0L), companionProto)
                        authStage = AuthStage.WAIT_APP_CONFIRM
                        txChannel?.enqueue(DATA_TYPE_AUTH, EcoProtoCodec.encodeAppConfirm(signApp, encCompanion))
                    }
                    null -> fail(IllegalStateException("MS3001 AppVerify 响应格式异常"))
                }
            }
            AuthStage.WAIT_APP_CONFIRM -> {
                if (packet.id != 27) return
                if (!EcoProtoCodec.decodeAppConfirmResponse(packet.authBytes)) {
                    fail(IllegalStateException("MS3001 设备拒绝确认会话"))
                    return
                }
                authStage = AuthStage.AUTHENTICATED
                consecutiveKeepAliveFailures = 0
                connected = true
                cancelAuthTimeout?.invoke()
                cancelAuthTimeout = null
                onConnected(true)
                BridgeLog.i("MS3001 Eco BLE AuthV2 session authenticated")
                syncUserProfileToScale()
                sendEncrypted(EcoProtoCodec.encodeGetHistoryData(credential.userId))
            }
            else -> Unit
        }
    }

    private fun handleScalePacket(packet: EcoProtoCodec.EcoPacket) {
        when (packet.id) {
            0 -> {
                BridgeLog.i("MS3001 scale acknowledged user profile sync (code=${packet.resultCode})")
            }
            13 -> {
                val event = EcoProtoCodec.decodeLiveWeighEvent(packet.scaleBytes) ?: return
                if (event.weightKg <= 0.0 || delivered) return
                lastLiveWeightKg = event.weightKg
                lastLiveWeightLocked = event.locked
                lastLiveWeightAtMs = SystemClock.elapsedRealtime()
                if (event.locked && !lockLogged) {
                    lockLogged = true
                    BridgeLog.i("MS3001 weight locked, waiting for 8-electrode body composition")
                } else if (!event.locked) {
                    lockLogged = false
                }
                if (!handoffPending) {
                    live(event.weightKg)
                }
                if (event.locked && !keepAliveMode && !handoffPending) {
                    armPendingLockTimeout(event.weightKg)
                }
            }
            12 -> {
                val event = EcoProtoCodec.decodeBodyCompositionEvent(packet.scaleBytes) ?: return
                if (delivered || event.weightKg <= 0.0) return
                cancelPendingLock?.invoke()
                cancelPendingLock = null
                pendingLockWeightKg = null

                BridgeLog.i(
                    "MS3001 packet 12 received (hasVt8=${event.onScaleMetrics != null}, " +
                        "hasImp12=${event.impedances12 != null}, hasHr=${event.heartRateBpm != null})",
                )
                val metrics: EightElectrodeMetrics? = event.impedances12?.let { imp12 ->
                    ChipseaBiasLoader.calculate(context, credential.chipseaLibPath, profile, event.weightKg, imp12)
                } ?: event.onScaleMetrics
                val record = MeasurementRecord(
                    timestampEpochSeconds = epochSec(),
                    weightKg = event.weightKg,
                    resistanceOhm = null,
                    heartRateBpm = event.heartRateBpm,
                    eightElectrode = metrics,
                )
                if (handoffPending) {
                    pendingFinalRecord = record
                    return
                }
                if (!keepAliveMode) {
                    live(event.weightKg)
                }
                emitFinal(record)
            }
            10 -> {
                val event = EcoProtoCodec.decodeHistoryEvent(packet.scaleBytes) ?: return
                if (event.weightKg <= 0.0 || !seenHistoryTs.add(event.timestampEpochSeconds)) return
                val metrics: EightElectrodeMetrics? = event.impedances12?.let { imp12 ->
                    ChipseaBiasLoader.calculate(context, credential.chipseaLibPath, profile, event.weightKg, imp12)
                } ?: event.onScaleMetrics
                val record = MeasurementRecord(
                    timestampEpochSeconds = event.timestampEpochSeconds,
                    weightKg = event.weightKg,
                    resistanceOhm = null,
                    heartRateBpm = event.heartRateBpm,
                    eightElectrode = metrics,
                )
                BridgeLog.i("MS3001 Eco BLE synced offline record (ts=${event.timestampEpochSeconds}, eightElectrode=${metrics != null})")
                onHistory(record)
            }
        }
    }

    private fun emitFinal(record: MeasurementRecord) {
        if (delivered) return
        delivered = true
        BridgeLog.i("MS3001 Eco BLE delivered measurement (eightElectrode=${record.eightElectrode != null})")
        final(record)
        if (keepAliveMode) {
            cancelKeepAliveResetTimer?.invoke()
            cancelKeepAliveResetTimer = schedule(5_000L) {
                delivered = false
                lockLogged = false
                pendingLockWeightKg = null
            }
        } else {
            disconnect()
        }
    }

    private fun syncUserProfileToScale(weightKg: Double = profile.targetKg) {
        if (!connected || authStage != AuthStage.AUTHENTICATED || sessionKeys == null) return
        sendEncrypted(
            EcoProtoCodec.encodeUpdateMainUser(
                userId = credential.userId,
                isOwner = credential.isOwner,
                profile = profile,
                weightKg = weightKg,
            ),
        )
        BridgeLog.i("MS3001 queued user profile sync to scale")
    }

    private fun sendEncrypted(payload: ByteArray) {
        val keys = sessionKeys ?: return
        val next = ++txCounter
        val wrapped = EcoBleCrypto.encryptDataPacket(keys, next, payload)
        txChannel?.enqueue(DATA_TYPE_ENCRYPTED, wrapped)
    }

    fun disconnect() {
        if (!active) return
        val wasConnected = connected
        active = false
        connected = false
        stopScan()
        cancelAuthTimeout?.invoke()
        cancelAuthTimeout = null
        cancelSessionTimeout?.invoke()
        cancelSessionTimeout = null
        cancelMtuTimer?.invoke()
        cancelMtuTimer = null
        cancelKeepAliveResetTimer?.invoke()
        cancelKeepAliveResetTimer = null
        cancelPendingLock?.invoke()
        cancelPendingLock = null
        cancelSyncTimer?.invoke()
        cancelSyncTimer = null
        scheduled.forEach(main::removeCallbacks)
        scheduled.clear()
        queue.clear()
        txChannel?.clear()
        rxChannel?.reset()
        randomApp?.fill(0)
        randomApp = null
        sessionKeys?.wipe()
        sessionKeys = null
        credential.token.fill(0)
        credential.fallbackToken?.fill(0)

        val old = gatt
        gatt = null
        try {
            old?.disconnect()
        } catch (_: Exception) {
        } finally {
            try {
                old?.close()
            } catch (_: Exception) {
            } finally {
                closed()
            }
        }
        if (wasConnected) onConnected(false)
    }

    private fun fail(error: Exception) {
        if (active) {
            disconnect()
            failed(error)
        }
    }

    private fun dispatch(block: () -> Unit) {
        main.post {
            if (active) {
                try {
                    block()
                } catch (error: Exception) {
                    fail(error)
                }
            }
        }
    }

    private fun schedule(delayMs: Long, block: () -> Unit): () -> Unit {
        lateinit var task: Runnable
        task = Runnable {
            scheduled.remove(task)
            if (active) {
                try {
                    block()
                } catch (error: Exception) {
                    fail(error)
                }
            }
        }
        scheduled += task
        main.postDelayed(task, delayMs)
        return {
            scheduled.remove(task)
            main.removeCallbacks(task)
        }
    }

    private fun epochSec() = System.currentTimeMillis() / 1000L

    companion object {
        private const val FAST_SCAN_WINDOW_MS = 3_000L
        private const val HANDOFF_REPLAY_WINDOW_MS = 10_000L
        private const val BODY_COMP_WAIT_TIMEOUT_MS = 45_000L
        private const val CONNECT_AUTH_TIMEOUT_MS = 20_000L
        private const val RETRY_DELAY_MS = 500L
        private const val MAX_CONNECT_RETRIES = 3
        private const val SESSION_TIMEOUT_MS = 120_000L
        private const val DATA_TYPE_ENCRYPTED: Byte = 1
        private const val DATA_TYPE_AUTH: Byte = 2

        val SERVICE_FE95: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
        val CHAR_VERSION: UUID = UUID.fromString("00000050-0000-1000-8000-00805f9b34fb")
        val CHAR_PROTO_RX: UUID = UUID.fromString("00000051-0000-1000-8000-00805f9b34fb")
        val CHAR_PROTO_TX: UUID = UUID.fromString("00000052-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = XiaomiBleScan.uuid(0x2902)
    }
}
