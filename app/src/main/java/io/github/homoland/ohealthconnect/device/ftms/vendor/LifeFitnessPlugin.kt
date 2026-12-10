package io.github.homoland.ohealthconnect.device.ftms.vendor

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import java.util.UUID
import kotlin.math.roundToInt

/** Pure byte encoder for Bluetooth SIG User Data characteristics used by Life Fitness `fb694b91`. */
object LifeFitnessUserDataCodec {
    fun encodeAge(ageYears: Int): ByteArray =
        byteArrayOf(ageYears.coerceIn(10, 120).toByte())

    fun encodeGender(male: Boolean): ByteArray =
        byteArrayOf(if (male) 0x00 else 0x01)

    /** Standard GATT Weight (`0x2A98`): uint16 little-endian in 0.005 kg increments. */
    fun encodeWeight(weightKg: Double): ByteArray {
        val raw = (weightKg.coerceIn(20.0, 250.0) * 200.0).roundToInt().coerceIn(0, 0xFFFF)
        return byteArrayOf((raw and 0xFF).toByte(), ((raw ushr 8) and 0xFF).toByte())
    }

    /** Standard GATT Height (`0x2A8E`): uint16 little-endian in 1 cm increments. */
    fun encodeHeight(heightCm: Double): ByteArray {
        val raw = heightCm.coerceIn(80.0, 240.0).roundToInt().coerceIn(0, 0xFFFF)
        return byteArrayOf((raw and 0xFF).toByte(), ((raw ushr 8) and 0xFF).toByte())
    }
}

/** Non-blocking User Data writer for Life Fitness consoles exposing service `fb694b91`. */
object LifeFitnessPlugin : FtmsVendorPlugin {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun matches(gatt: BluetoothGatt): Boolean =
        gatt.getService(FtmsUuids.LIFE_FITNESS_SERVICE) != null

    override fun onConnected(gatt: BluetoothGatt, profile: UserProfile?) {
        if (profile == null || !matches(gatt)) return
        writeUserDataAsync(gatt, profile)
    }

    fun writeUserDataAsync(gatt: BluetoothGatt, profile: UserProfile) {
        val service = gatt.getService(FtmsUuids.LIFE_FITNESS_SERVICE) ?: return
        val writes: List<Pair<UUID, ByteArray>> = listOf(
            FtmsUuids.USER_AGE to LifeFitnessUserDataCodec.encodeAge(profile.age),
            FtmsUuids.USER_GENDER to LifeFitnessUserDataCodec.encodeGender(profile.male),
            FtmsUuids.USER_WEIGHT to LifeFitnessUserDataCodec.encodeWeight(profile.targetKg),
            FtmsUuids.USER_HEIGHT to LifeFitnessUserDataCodec.encodeHeight(profile.heightCm),
        )
        // Delay 1500ms so kl.b finishes FTMS CCCD subscriptions first, then space writes by 180ms.
        writes.forEachIndexed { index, (uuid, payload) ->
            handler.postDelayed(
                {
                    runCatching {
                        val char = service.getCharacteristic(uuid) ?: return@runCatching
                        gatt.writeCharacteristic(
                            char,
                            payload,
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
                        )
                    }.onFailure { err ->
                        BridgeLog.i("ftms life-fitness user-data write skipped: ${err.javaClass.simpleName}")
                    }
                },
                1500L + index * 180L,
            )
        }
    }
}
