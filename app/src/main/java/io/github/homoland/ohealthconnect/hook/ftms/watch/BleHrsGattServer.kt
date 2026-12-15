package io.github.homoland.ohealthconnect.hook.ftms.watch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Optional phone-side BLE HRS (`0x180D`) peripheral so cardio machines can display OPPO Watch HR. */
@SuppressLint("MissingPermission")
object BleHrsGattServer {
    private const val LIVE_HR_TTL_MS = 15_000L
    private const val MIN_NOTIFY_INTERVAL_MS = 900L
    private const val BUSY_STATUS_CODE = 201
    private const val BUSY_RETRY_DELAY_MS = 120L
    private const val MAX_BUSY_RETRIES = 3
    internal const val MAX_SCAN_RESPONSE_NAME_BYTES = 26

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile
    private var gattServer: BluetoothGattServer? = null
    @Volatile
    private var advertiser: BluetoothLeAdvertiser? = null
    @Volatile
    private var hrMeasurementChar: BluetoothGattCharacteristic? = null
    private val subscribers = ConcurrentHashMap.newKeySet<BluetoothDevice>()

    @Volatile
    private var active = false

    private val lastNotifyAtMs = AtomicLong(0L)
    private val contactLostSent = AtomicBoolean(false)

    @Volatile
    private var retriedWithoutName = false

    @Volatile
    private var advertiseWithDeviceName = false

    @Volatile
    private var pendingAdvertiseName: String? = null

    @Volatile
    private var shouldAdvertiseOnServiceAdded = false

    private val expiryRunnable = Runnable { handleLiveHrExpiry() }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            BridgeLog.i("ftms ble-hrs advertising started (0x180D, withName=$advertiseWithDeviceName, tx=HIGH)")
        }

        override fun onStartFailure(errorCode: Int) {
            synchronized(this@BleHrsGattServer) {
                val bleAdv = advertiser
                if (shouldRetryAdvertiseWithoutName(
                        errorCode = errorCode,
                        retriedWithoutName = retriedWithoutName,
                        active = active,
                        hasAdvertiser = bleAdv != null,
                    ) && bleAdv != null
                ) {
                    val nameBytes = pendingAdvertiseName?.toByteArray(Charsets.UTF_8)?.size ?: 0
                    retriedWithoutName = true
                    advertiseWithDeviceName = false
                    BridgeLog.i("ftms ble-hrs advertising oversized scan response (nameBytes=$nameBytes); retrying without local name")
                    runCatching { bleAdv.stopAdvertising(this) }
                    if (active && advertiser === bleAdv) {
                        runCatching { startAdvertising(bleAdv, includeDeviceName = false) }
                    }
                    return
                }
            }
            BridgeLog.i("ftms ble-hrs advertising unavailable: code=$errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            synchronized(this@BleHrsGattServer) {
                if (!shouldHandleServiceAdded(
                        active = active,
                        status = status,
                        isExpectedServiceInstance = service != null && service === hrMeasurementChar?.service,
                        serviceUuid = service?.uuid,
                        shouldAdvertiseOnServiceAdded = shouldAdvertiseOnServiceAdded,
                    )
                ) {
                    return
                }
                val bleAdv = advertiser ?: return
                shouldAdvertiseOnServiceAdded = false
                val localNameBytes = pendingAdvertiseName?.toByteArray(Charsets.UTF_8)?.size ?: 0
                val includeName = shouldRequestLocalNameInScanResponse(pendingAdvertiseName)
                advertiseWithDeviceName = includeName
                retriedWithoutName = !includeName
                if (!includeName && localNameBytes > MAX_SCAN_RESPONSE_NAME_BYTES) {
                    BridgeLog.i(
                        "ftms ble-hrs local name is $localNameBytes bytes (> $MAX_SCAN_RESPONSE_NAME_BYTES); advertising without local name to avoid UTF-8 truncation",
                    )
                }
                runCatching { startAdvertising(bleAdv, includeDeviceName = includeName) }
                    .onFailure { err -> BridgeLog.i("ftms ble-hrs advertising start failed: ${err.javaClass.simpleName}") }
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            BridgeLog.i("ftms ble-hrs peer state=$newState status=$status mac=${BridgeLog.maskedMac(device.address)}")
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                subscribers.remove(device)
                synchronized(this@BleHrsGattServer) {
                    val bleAdv = advertiser
                    if (shouldRestartAdvertisingOnDisconnect(
                            active = active,
                            shouldAdvertiseOnServiceAdded = shouldAdvertiseOnServiceAdded,
                            hasAdvertiser = bleAdv != null,
                        ) && bleAdv != null
                    ) {
                        runCatching { bleAdv.stopAdvertising(advertiseCallback) }
                        runCatching { startAdvertising(bleAdv, includeDeviceName = advertiseWithDeviceName) }
                            .onFailure { err ->
                                BridgeLog.i("ftms ble-hrs restart advertising failed: ${err.javaClass.simpleName}")
                            }
                    }
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val server = gattServer ?: return
            if (characteristic.uuid == FtmsUuids.BODY_SENSOR_LOCATION && offset == 0) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(0x02))
            } else {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            val server = gattServer ?: return
            if (descriptor.uuid == FtmsUuids.CCCD && offset == 0) {
                val value = if (subscribers.contains(device)) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            } else {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val server = gattServer ?: return
            var status = BluetoothGatt.GATT_FAILURE
            val validRequest = isValidCccdWriteRequest(
                descriptorUuid = descriptor.uuid,
                characteristicUuid = descriptor.characteristic?.uuid,
                offset = offset,
                preparedWrite = preparedWrite,
                value = value,
            )
            if (validRequest && value != null) {
                if (Arrays.equals(value, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                    subscribers.add(device)
                    status = BluetoothGatt.GATT_SUCCESS
                    BridgeLog.i("ftms ble-hrs peer subscribed mac=${BridgeLog.maskedMac(device.address)}")
                } else if (Arrays.equals(value, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)) {
                    subscribers.remove(device)
                    status = BluetoothGatt.GATT_SUCCESS
                    BridgeLog.i("ftms ble-hrs peer unsubscribed mac=${BridgeLog.maskedMac(device.address)}")
                }
            }
            if (responseNeeded) {
                val responseValue = if (status == BluetoothGatt.GATT_SUCCESS) value else null
                server.sendResponse(device, requestId, status, offset, responseValue)
            }
            if (status == BluetoothGatt.GATT_SUCCESS &&
                Arrays.equals(value, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            ) {
                WatchHrBridge.latestHrSample()?.takeIf { it.isLive }?.let { sample ->
                    contactLostSent.set(false)
                    scheduleExpiryCheck(sample.timestampMs)
                    val payload = buildHrMeasurementPayload(sample.bpm, contactDetected = true)
                    notifyDeviceWithBusyRetry(server, device, hrMeasurementChar, payload, stampRateLimit = true)
                }
            }
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (active) return
        val hasConnect = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!hasConnect) {
            BridgeLog.i("ftms ble-hrs skipped: missing BLUETOOTH_CONNECT permission")
            return
        }
        val hasAdvertise = context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED

        runCatching {
            val btManager = context.getSystemService(BluetoothManager::class.java) ?: return
            val adapter = btManager.adapter ?: return
            if (!adapter.isEnabled) return

            val server = btManager.openGattServer(context, gattCallback) ?: return
            val service = BluetoothGattService(FtmsUuids.HRS_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            val hrChar = BluetoothGattCharacteristic(
                FtmsUuids.HR_MEASUREMENT,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0,
            )
            hrChar.addDescriptor(
                BluetoothGattDescriptor(
                    FtmsUuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
            val sensorLoc = BluetoothGattCharacteristic(
                FtmsUuids.BODY_SENSOR_LOCATION,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            service.addCharacteristic(hrChar)
            service.addCharacteristic(sensorLoc)

            val bleAdv = if (hasAdvertise) adapter.bluetoothLeAdvertiser else null
            gattServer = server
            hrMeasurementChar = hrChar
            advertiser = bleAdv
            retriedWithoutName = false
            advertiseWithDeviceName = false
            contactLostSent.set(false)
            pendingAdvertiseName = if (bleAdv != null) runCatching { adapter.name }.getOrNull() else null
            shouldAdvertiseOnServiceAdded = bleAdv != null
            active = true

            if (!server.addService(service)) {
                stop()
                return
            }

            BridgeLog.i("ftms ble-hrs gatt server ready (0x180D)")
            if (!hasAdvertise) {
                BridgeLog.i("ftms ble-hrs advertising skipped: missing BLUETOOTH_ADVERTISE (gatt server active)")
            }
        }.onFailure { err ->
            BridgeLog.i("ftms ble-hrs start skipped: ${err.javaClass.simpleName}")
            stop()
        }
    }

    fun updateHeartRate(bpm: Int, sampleTimestampMs: Long = System.currentTimeMillis()) {
        if (!active || bpm !in BridgeFormat.VALID_HR_RANGE) return
        contactLostSent.set(false)
        scheduleExpiryCheck(sampleTimestampMs)
        val server = gattServer ?: return
        val char = hrMeasurementChar ?: return
        if (subscribers.isEmpty()) return

        val now = System.currentTimeMillis()
        if (now - lastNotifyAtMs.get() < MIN_NOTIFY_INTERVAL_MS) return
        val payload = buildHrMeasurementPayload(bpm, contactDetected = true)
        for (device in subscribers) {
            notifyDeviceWithBusyRetry(server, device, char, payload, stampRateLimit = true)
        }
    }

    private fun scheduleExpiryCheck(sampleTimestampMs: Long) {
        mainHandler.removeCallbacks(expiryRunnable)
        if (!active) return
        val delayMs = (sampleTimestampMs + LIVE_HR_TTL_MS - System.currentTimeMillis()).coerceAtLeast(50L)
        mainHandler.postDelayed(expiryRunnable, delayMs)
    }

    private fun handleLiveHrExpiry() {
        if (!active || subscribers.isEmpty()) return
        val liveSample = WatchHrBridge.latestHrSample()?.takeIf { it.isLive }
        if (liveSample != null) {
            scheduleExpiryCheck(liveSample.timestampMs)
            return
        }
        if (!contactLostSent.compareAndSet(false, true)) return
        val server = gattServer ?: return
        val char = hrMeasurementChar ?: return
        val payload = buildHrMeasurementPayload(null, contactDetected = false)
        BridgeLog.i("ftms ble-hrs live watch HR stale >15s; sending contact-lost frame (0400)")
        for (device in subscribers) {
            notifyDeviceWithBusyRetry(server, device, char, payload, stampRateLimit = false)
        }
    }

    private fun notifyDeviceWithBusyRetry(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        char: BluetoothGattCharacteristic?,
        payload: ByteArray,
        stampRateLimit: Boolean,
        attempt: Int = 0,
    ) {
        if (!active || char == null || !subscribers.contains(device)) return
        val status = runCatching {
            server.notifyCharacteristicChanged(device, char, false, payload)
        }.getOrDefault(-1)
        if (status == BluetoothGatt.GATT_SUCCESS) {
            if (stampRateLimit) {
                lastNotifyAtMs.set(System.currentTimeMillis())
            }
            return
        }
        if (status == BUSY_STATUS_CODE && attempt < MAX_BUSY_RETRIES) {
            mainHandler.postDelayed(
                {
                    if (active && gattServer === server && subscribers.contains(device)) {
                        notifyDeviceWithBusyRetry(server, device, char, payload, stampRateLimit, attempt + 1)
                    }
                },
                BUSY_RETRY_DELAY_MS,
            )
        }
    }

    internal fun buildHrMeasurementPayload(bpm: Int?, contactDetected: Boolean): ByteArray =
        if (contactDetected && bpm != null && bpm in BridgeFormat.VALID_HR_RANGE) {
            // Flags = 0x06: uint8 HR value + Sensor Contact feature supported & contact detected
            byteArrayOf(0x06, (bpm and 0xFF).toByte())
        } else {
            // Flags = 0x04: uint8 HR value + Sensor Contact feature supported & contact NOT detected
            byteArrayOf(0x04, 0x00)
        }

    internal fun isValidCccdWriteRequest(
        descriptorUuid: UUID?,
        characteristicUuid: UUID?,
        offset: Int,
        preparedWrite: Boolean,
        value: ByteArray?,
    ): Boolean = descriptorUuid == FtmsUuids.CCCD &&
        characteristicUuid == FtmsUuids.HR_MEASUREMENT &&
        offset == 0 &&
        !preparedWrite &&
        value != null

    internal fun buildAdvertiseSettings(): AdvertiseSettings = AdvertiseSettings.Builder()
        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
        .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
        .setConnectable(true)
        .build()

    internal fun buildPrimaryAdvertiseData(): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .addServiceUuid(ParcelUuid(FtmsUuids.HRS_SERVICE))
        .setIncludeTxPowerLevel(true)
        .build()

    internal fun buildScanResponseData(includeDeviceName: Boolean): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(includeDeviceName)
        .build()

    internal fun shouldRequestLocalNameInScanResponse(adapterName: String?): Boolean {
        if (adapterName.isNullOrEmpty()) return false
        return adapterName.toByteArray(Charsets.UTF_8).size <= MAX_SCAN_RESPONSE_NAME_BYTES
    }

    internal fun shouldRetryAdvertiseWithoutName(
        errorCode: Int,
        retriedWithoutName: Boolean,
        active: Boolean,
        hasAdvertiser: Boolean,
    ): Boolean =
        errorCode == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE &&
            !retriedWithoutName &&
            active &&
            hasAdvertiser

    internal fun shouldHandleServiceAdded(
        active: Boolean,
        status: Int,
        isExpectedServiceInstance: Boolean,
        serviceUuid: UUID?,
        shouldAdvertiseOnServiceAdded: Boolean,
    ): Boolean =
        active &&
            status == BluetoothGatt.GATT_SUCCESS &&
            isExpectedServiceInstance &&
            serviceUuid == FtmsUuids.HRS_SERVICE &&
            shouldAdvertiseOnServiceAdded

    internal fun shouldRestartAdvertisingOnDisconnect(
        active: Boolean,
        shouldAdvertiseOnServiceAdded: Boolean,
        hasAdvertiser: Boolean,
    ): Boolean =
        active && !shouldAdvertiseOnServiceAdded && hasAdvertiser

    private fun startAdvertising(bleAdv: BluetoothLeAdvertiser, includeDeviceName: Boolean) {
        bleAdv.startAdvertising(
            buildAdvertiseSettings(),
            buildPrimaryAdvertiseData(),
            buildScanResponseData(includeDeviceName),
            advertiseCallback,
        )
    }

    @Synchronized
    fun stop() {
        active = false
        retriedWithoutName = false
        advertiseWithDeviceName = false
        shouldAdvertiseOnServiceAdded = false
        pendingAdvertiseName = null
        contactLostSent.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        subscribers.clear()
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
        hrMeasurementChar = null
        lastNotifyAtMs.set(0L)
    }
}
