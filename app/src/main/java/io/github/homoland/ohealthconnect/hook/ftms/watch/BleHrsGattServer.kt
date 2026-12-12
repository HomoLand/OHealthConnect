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
import android.os.ParcelUuid
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap

/** Optional phone-side BLE HRS (`0x180D`) peripheral so cardio machines can display OPPO Watch HR. */
@SuppressLint("MissingPermission")
object BleHrsGattServer {
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var hrMeasurementChar: BluetoothGattCharacteristic? = null
    private val subscribers = ConcurrentHashMap.newKeySet<BluetoothDevice>()

    @Volatile
    private var active = false

    @Volatile
    private var lastNotifyAtMs = 0L

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            BridgeLog.i("ftms ble-hrs advertising started (0x180D)")
        }

        override fun onStartFailure(errorCode: Int) {
            BridgeLog.i("ftms ble-hrs advertising unavailable: code=$errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            BridgeLog.i("ftms ble-hrs peer state=$newState status=$status mac=${BridgeLog.maskedMac(device.address)}")
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                subscribers.remove(device)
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
            if (descriptor.uuid == FtmsUuids.CCCD && value != null) {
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
                server.sendResponse(device, requestId, status, offset, value)
            }
            if (status == BluetoothGatt.GATT_SUCCESS &&
                Arrays.equals(value, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            ) {
                WatchHrBridge.latestHrBpm()?.let { bpm ->
                    notifyDevice(server, device, char = hrMeasurementChar, bpm = bpm)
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

            if (!server.addService(service)) {
                server.close()
                return
            }

            gattServer = server
            hrMeasurementChar = hrChar
            active = true
            BridgeLog.i("ftms ble-hrs gatt server ready (0x180D)")

            val bleAdv = if (hasAdvertise) adapter.bluetoothLeAdvertiser else null
            if (bleAdv != null) {
                advertiser = bleAdv
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(true)
                    .build()
                val data = AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .addServiceUuid(ParcelUuid(FtmsUuids.HRS_SERVICE))
                    .build()
                val scanResponse = AdvertiseData.Builder()
                    .setIncludeDeviceName(true)
                    .build()
                bleAdv.startAdvertising(settings, data, scanResponse, advertiseCallback)
            } else if (!hasAdvertise) {
                BridgeLog.i("ftms ble-hrs advertising skipped: missing BLUETOOTH_ADVERTISE (gatt server active)")
            }
        }.onFailure { err ->
            BridgeLog.i("ftms ble-hrs start skipped: ${err.javaClass.simpleName}")
            stop()
        }
    }

    fun updateHeartRate(bpm: Int) {
        if (!active || bpm !in 35..230) return
        val server = gattServer ?: return
        val char = hrMeasurementChar ?: return
        if (subscribers.isEmpty()) return

        val now = System.currentTimeMillis()
        if (now - lastNotifyAtMs < 900L) return
        lastNotifyAtMs = now
        for (device in subscribers) {
            if (!notifyDevice(server, device, char, bpm)) {
                subscribers.remove(device)
            }
        }
    }

    private fun notifyDevice(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        char: BluetoothGattCharacteristic?,
        bpm: Int,
    ): Boolean {
        if (char == null) return false
        // Flags = 0x06: uint8 HR value + Sensor Contact feature supported & contact detected
        val payload = byteArrayOf(0x06, (bpm and 0xFF).toByte())
        val status = runCatching {
            server.notifyCharacteristicChanged(device, char, false, payload)
        }.getOrDefault(-1)
        return status == 0 || status == 201
    }

    @Synchronized
    fun stop() {
        active = false
        subscribers.clear()
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
        hrMeasurementChar = null
        lastNotifyAtMs = 0L
    }
}
