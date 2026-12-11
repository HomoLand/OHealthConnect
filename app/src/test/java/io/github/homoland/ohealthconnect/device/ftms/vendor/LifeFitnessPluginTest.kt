package io.github.homoland.ohealthconnect.device.ftms.vendor

import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LifeFitnessPluginTest {
    private class FakeTransport(
        private val controlService: Boolean = true,
        private val presentChars: Set<UUID> = defaultChars(),
    ) : LifeFitnessGattTransport {
        data class RecordedWrite(
            val serviceUuid: UUID,
            val charUuid: UUID,
            val payload: ByteArray,
            val writeType: Int,
        )

        val writes = mutableListOf<RecordedWrite>()
        val scheduled = linkedMapOf<Any, () -> Unit>()
        var notificationsEnabled = false
        var mtuRequested = false
        var completedCount = 0

        override fun hasControlService(): Boolean = controlService

        override fun enableControlNotifications() {
            notificationsEnabled = true
        }

        override fun requestMtu(mtu: Int): Boolean {
            mtuRequested = mtu == 512
            return mtuRequested
        }

        override fun hasCharacteristic(serviceUuid: UUID, charUuid: UUID): Boolean =
            charUuid in presentChars

        override fun writeCharacteristic(
            serviceUuid: UUID,
            charUuid: UUID,
            payload: ByteArray,
            writeType: Int,
        ): Int {
            writes += RecordedWrite(serviceUuid, charUuid, payload.clone(), writeType)
            return 0
        }

        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): Any {
            val token = Any()
            scheduled[token] = action
            return token
        }

        override fun cancelTimeout(token: Any) {
            scheduled.remove(token)
        }

        override fun log(message: String) = Unit

        override fun notifyComplete() {
            completedCount++
        }

        fun triggerNextTimeout() {
            val first = scheduled.entries.firstOrNull() ?: return
            scheduled.remove(first.key)
            first.value.invoke()
        }

        companion object {
            fun defaultChars(): Set<UUID> = setOf(
                FtmsUuids.LF_CLIENT_MESSAGE,
                FtmsUuids.LF_PRESET_SUMMARY,
                FtmsUuids.USER_FIRST_NAME,
                FtmsUuids.USER_LAST_NAME,
                FtmsUuids.USER_AGE,
                FtmsUuids.USER_GENDER,
                FtmsUuids.USER_MEASUREMENT_UNIT,
                FtmsUuids.USER_WEIGHT,
                FtmsUuids.USER_HEIGHT,
            )
        }
    }

    @Test
    fun encodeUserDataCharacteristics_matchesLFOpen2Formats() {
        assertArrayEquals(byteArrayOf(28, 0x00), LifeFitnessUserDataCodec.encodeAge(28))
        assertArrayEquals(byteArrayOf(0x00), LifeFitnessUserDataCodec.encodeGender(true))
        assertArrayEquals(byteArrayOf(0x01), LifeFitnessUserDataCodec.encodeGender(false))
        assertArrayEquals(byteArrayOf(0x01), LifeFitnessUserDataCodec.encodeUnitMetric())
        // 72.5 kg * 200 = 14500 = 0x38A4 => [0xA4, 0x38]
        assertArrayEquals(byteArrayOf(0xA4.toByte(), 0x38), LifeFitnessUserDataCodec.encodeWeight(72.5))
        // 178 cm = 0x00B2 => [0xB2, 0x00]
        assertArrayEquals(byteArrayOf(0xB2.toByte(), 0x00), LifeFitnessUserDataCodec.encodeHeight(178.0))
        assertArrayEquals(
            byteArrayOf(0x00, 0x00, 0x00, 0x01, 0xB8.toByte(), 0x5B, 0x5D),
            LifeFitnessUserDataCodec.encodePresetSummaryChunk("[]"),
        )
    }

    @Test
    fun loginStateMachine_executesFullHandshakeHappyPath() {
        val transport = FakeTransport()
        val profile = UserProfile(age = 28, male = true, targetKg = 70.0, heightCm = 175.0)
        val machine = LifeFitnessLoginStateMachine(transport, profile)

        machine.start()
        assertTrue(transport.notificationsEnabled)
        assertTrue(transport.mtuRequested)
        assertEquals(LifeFitnessLoginStateMachine.State.REQUESTING_MTU, machine.state)

        machine.onMtuChanged(512, 0)
        assertEquals(LifeFitnessLoginStateMachine.State.SENDING_LOGIN_START, machine.state)
        assertEquals(FtmsUuids.LF_CLIENT_MESSAGE, transport.writes.last().charUuid)
        assertArrayEquals(byteArrayOf(0x01), transport.writes.last().payload)

        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        assertEquals(LifeFitnessLoginStateMachine.State.WAITING_LOGIN_CONFIRM, machine.state)

        machine.onCharacteristicChanged(FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x07))
        assertTrue(machine.gotConfirm)
        assertEquals(LifeFitnessLoginStateMachine.State.SENDING_USER_DATA, machine.state)

        // Advance through 7 User Data writes + 1 Preset Summary write
        repeat(8) {
            val expectedChar = transport.writes.last().charUuid
            machine.onCharacteristicWrite(expectedChar, 0)
        }
        assertEquals(LifeFitnessLoginStateMachine.State.SENDING_DATA_COMPLETE, machine.state)
        assertEquals(FtmsUuids.LF_CLIENT_MESSAGE, transport.writes.last().charUuid)
        assertArrayEquals(byteArrayOf(0x02), transport.writes.last().payload)

        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        assertEquals(LifeFitnessLoginStateMachine.State.WAITING_LOGIN_COMPLETE, machine.state)

        machine.onCharacteristicChanged(FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x04, 0x01))
        assertTrue(machine.gotComplete)
        assertEquals(LifeFitnessLoginStateMachine.State.COMPLETED, machine.state)
        assertEquals(1, transport.completedCount)
    }

    @Test
    fun loginStateMachine_advancesViaTimeoutsWithoutStalling() {
        val transport = FakeTransport()
        val profile = UserProfile(age = 30, male = false, targetKg = 60.0, heightCm = 165.0)
        val machine = LifeFitnessLoginStateMachine(transport, profile)

        machine.start()
        while (machine.state != LifeFitnessLoginStateMachine.State.COMPLETED) {
            transport.triggerNextTimeout()
        }

        assertFalse(machine.gotConfirm)
        assertFalse(machine.gotComplete)
        assertEquals(1, transport.completedCount)
        assertTrue(transport.writes.any { it.charUuid == FtmsUuids.USER_AGE && it.payload.contentEquals(byteArrayOf(30, 0x00)) })
    }
}
