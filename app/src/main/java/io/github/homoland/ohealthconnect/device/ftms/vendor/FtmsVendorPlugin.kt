package io.github.homoland.ohealthconnect.device.ftms.vendor

import android.bluetooth.BluetoothGatt
import android.os.Handler
import io.github.homoland.ohealthconnect.device.UserProfile
import java.util.UUID

/** Non-blocking pre-subscription GATT session (vendor login handshake or standard FTMS pre-init). */
interface FtmsGattHandshakeSession {
    val handlesMtu: Boolean get() = true
    val handlesRead: Boolean get() = false
    val handlesWrite: Boolean get() = false
    val handlesDescriptorWrite: Boolean get() = false

    fun ownsReadUuid(charUuid: UUID?): Boolean = handlesRead
    fun ownsWriteUuid(charUuid: UUID?): Boolean = handlesWrite
    fun ownsDescriptorWriteUuid(charUuid: UUID?): Boolean = handlesDescriptorWrite

    fun start()
    fun onMtuChanged(mtu: Int, status: Int): Boolean = false
    fun onCharacteristicRead(charUuid: UUID?, value: ByteArray?, status: Int): Boolean = false
    fun onCharacteristicWrite(charUuid: UUID?, status: Int): Boolean = false
    fun onDescriptorWrite(charUuid: UUID?, status: Int): Boolean = false
    fun onCharacteristicChanged(charUuid: UUID, value: ByteArray) {}
    /** Thread-safe atomic cancellation signal safe to call from any thread (e.g. Binder). */
    fun requestCancel() {}
    fun hasInFlightGattOp(): Boolean = false
    fun onSettlingGattCallback(
        isMtu: Boolean = false,
        isRead: Boolean = false,
        isWrite: Boolean = false,
        isDescriptorWrite: Boolean = false,
    ) {}
    fun cancel()
    fun isFinished(): Boolean
}

/** Provider matched on BLE service discovery to run an [FtmsGattHandshakeSession] before CCCD setup. */
interface FtmsGattHandshakeProvider {
    val name: String
    fun matches(gatt: BluetoothGatt): Boolean
    fun needsUserProfile(): Boolean = false
    fun createSession(
        gatt: BluetoothGatt,
        handler: Handler,
        profile: UserProfile?,
        isGattAlive: () -> Boolean = { true },
        initialMtu: Int = 23,
        onComplete: () -> Unit,
    ): FtmsGattHandshakeSession
}
