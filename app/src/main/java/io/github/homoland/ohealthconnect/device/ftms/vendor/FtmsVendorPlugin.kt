package io.github.homoland.ohealthconnect.device.ftms.vendor

import android.bluetooth.BluetoothGatt
import io.github.homoland.ohealthconnect.device.UserProfile

/** Extension point for brand-specific non-blocking FTMS GATT enhancements. */
interface FtmsVendorPlugin {
    fun matches(gatt: BluetoothGatt): Boolean
    fun onConnected(gatt: BluetoothGatt, profile: UserProfile?)
}
