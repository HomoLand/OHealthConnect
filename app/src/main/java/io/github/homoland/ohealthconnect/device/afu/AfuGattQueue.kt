package io.github.homoland.ohealthconnect.device.afu

import android.annotation.SuppressLint
import android.bluetooth.*

internal class AfuGattQueue(
    private val gattProvider: () -> BluetoothGatt?,
    schedule: (Long, () -> Unit) -> (() -> Unit),
    onFatalError: (Exception) -> Unit,
) {
    private val operations = AfuOperationQueue(schedule, onFatalError)
    private var lastReadValue: ByteArray? = null

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun enqueueRead(characteristic: BluetoothGattCharacteristic, description: String, done: (ByteArray?) -> Unit = {}) {
        operations.enqueue(characteristic, description, {
            lastReadValue = null
            val gatt = gattProvider() ?: return@enqueue false
            gatt.readCharacteristic(characteristic)
        }, {
            val value = lastReadValue
            lastReadValue = null
            done(value)
        })
    }

    @SuppressLint("MissingPermission")
    fun enqueueDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray, description: String, done: () -> Unit = {}) {
        val bytes = value.copyOf()
        operations.enqueueResult(descriptor, description, {
            val gatt = gattProvider() ?: return@enqueueResult AfuOperationQueue.StartStatus.FAILED
            mapWriteStatus(gatt.writeDescriptor(descriptor, bytes))
        }, done)
    }

    @SuppressLint("MissingPermission")
    fun enqueueWrite(characteristic: BluetoothGattCharacteristic, value: ByteArray, description: String, done: () -> Unit = {}) {
        val bytes = value.copyOf()
        operations.enqueueResult(characteristic, description, {
            val gatt = gattProvider() ?: return@enqueueResult AfuOperationQueue.StartStatus.FAILED
            val type = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            mapWriteStatus(gatt.writeCharacteristic(characteristic, bytes, type))
        }, done)
    }

    private fun mapWriteStatus(status: Int): AfuOperationQueue.StartStatus = when (status) {
        BluetoothStatusCodes.SUCCESS -> AfuOperationQueue.StartStatus.STARTED
        BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> AfuOperationQueue.StartStatus.BUSY
        else -> AfuOperationQueue.StartStatus.FAILED
    }

    fun onDescriptorWrite(descriptor: BluetoothGattDescriptor, status: Int) = operations.complete(descriptor, status == BluetoothGatt.GATT_SUCCESS)
    fun onCharacteristicWrite(characteristic: BluetoothGattCharacteristic, status: Int) = operations.complete(characteristic, status == BluetoothGatt.GATT_SUCCESS)
    fun onCharacteristicRead(characteristic: BluetoothGattCharacteristic, value: ByteArray?, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) lastReadValue = value?.copyOf()
        operations.complete(characteristic, status == BluetoothGatt.GATT_SUCCESS)
    }
    fun reset() {
        lastReadValue = null
        operations.reset()
    }

    fun clear() {
        lastReadValue = null
        operations.close()
    }
}
