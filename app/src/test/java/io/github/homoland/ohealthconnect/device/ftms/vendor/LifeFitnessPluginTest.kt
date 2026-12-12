package io.github.homoland.ohealthconnect.device.ftms.vendor

import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import java.util.Locale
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
        private val writeReturnCodes: MutableMap<UUID, ArrayDeque<Int>> = mutableMapOf(),
    ) : LifeFitnessGattTransport {
        data class RecordedWrite(
            val serviceUuid: UUID,
            val charUuid: UUID,
            val payload: ByteArray,
            val writeType: Int,
        )

        val writes = mutableListOf<RecordedWrite>()
        val logs = mutableListOf<String>()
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
            val rc = writeReturnCodes[charUuid]?.removeFirstOrNull() ?: 0
            if (rc == 0) {
                writes += RecordedWrite(serviceUuid, charUuid, payload.clone(), writeType)
            }
            return rc
        }

        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): Any {
            val token = Any()
            scheduled[token] = action
            return token
        }

        override fun cancelTimeout(token: Any) {
            scheduled.remove(token)
        }

        override fun log(message: String) {
            logs += message
        }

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
                FtmsUuids.USER_EMAIL,
                FtmsUuids.USER_AGE,
                FtmsUuids.USER_GENDER,
                FtmsUuids.USER_LANGUAGE,
                FtmsUuids.USER_HMAC,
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
        assertEquals(32, LifeFitnessUserDataCodec.DEFAULT_EMAIL.toByteArray(Charsets.UTF_8).size)
        assertTrue(LifeFitnessUserDataCodec.DEFAULT_HMAC_TOKEN.matches(Regex("^[0-9a-f]{32}$")))
        assertArrayEquals("zh-CN".toByteArray(), LifeFitnessUserDataCodec.encodeLanguage(Locale.SIMPLIFIED_CHINESE))
        assertArrayEquals("zh-TW".toByteArray(), LifeFitnessUserDataCodec.encodeLanguage(Locale.TRADITIONAL_CHINESE))
        assertArrayEquals("en-GB".toByteArray(), LifeFitnessUserDataCodec.encodeLanguage(Locale.UK))
        assertArrayEquals("en".toByteArray(), LifeFitnessUserDataCodec.encodeLanguage(Locale.US))
    }

    @Test
    fun loginStateMachine_executesFullHandshakeHappyPath() {
        val transport = FakeTransport()
        val profile = UserProfile(age = 28, male = true, targetKg = 70.0, heightCm = 175.0)
        val machine = LifeFitnessLoginStateMachine(transport, profile, Locale.SIMPLIFIED_CHINESE)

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

        // Advance through 10 User Data writes + 1 Preset Summary write
        repeat(11) {
            val expectedChar = transport.writes.last().charUuid
            machine.onCharacteristicWrite(expectedChar, 0)
        }
        assertEquals(
            listOf(
                FtmsUuids.LF_CLIENT_MESSAGE,
                FtmsUuids.USER_FIRST_NAME,
                FtmsUuids.USER_LAST_NAME,
                FtmsUuids.USER_EMAIL,
                FtmsUuids.USER_AGE,
                FtmsUuids.USER_GENDER,
                FtmsUuids.USER_LANGUAGE,
                FtmsUuids.USER_HMAC,
                FtmsUuids.USER_MEASUREMENT_UNIT,
                FtmsUuids.USER_WEIGHT,
                FtmsUuids.USER_HEIGHT,
                FtmsUuids.LF_PRESET_SUMMARY,
                FtmsUuids.LF_CLIENT_MESSAGE,
            ),
            transport.writes.map { it.charUuid },
        )
        assertEquals(LifeFitnessLoginStateMachine.State.SENDING_DATA_COMPLETE, machine.state)
        assertEquals(FtmsUuids.LF_CLIENT_MESSAGE, transport.writes.last().charUuid)
        assertArrayEquals(byteArrayOf(0x02), transport.writes.last().payload)

        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        assertEquals(LifeFitnessLoginStateMachine.State.WAITING_LOGIN_COMPLETE, machine.state)

        machine.onCharacteristicChanged(FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x04, 0x01))
        assertTrue(machine.gotComplete)
        assertEquals(LifeFitnessLoginStateMachine.State.COMPLETED, machine.state)
        assertEquals(1, transport.completedCount)
        assertTrue(transport.logs.any { "hex=07" in it })
        assertTrue(transport.logs.any { "hex=0401" in it })
    }

    @Test
    fun loginStateMachine_logsConsoleRejectionWithoutMarkingComplete() {
        val transport = FakeTransport()
        val profile = UserProfile(age = 28, male = true, targetKg = 70.0, heightCm = 175.0)
        val machine = LifeFitnessLoginStateMachine(transport, profile, Locale.US)

        machine.start()
        machine.onMtuChanged(512, 0)
        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        machine.onCharacteristicChanged(FtmsUuids.LF_CURRENT_STATE, byteArrayOf(0x07))
        repeat(11) {
            machine.onCharacteristicWrite(transport.writes.last().charUuid, 0)
        }
        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        assertEquals(LifeFitnessLoginStateMachine.State.WAITING_LOGIN_COMPLETE, machine.state)

        machine.onCharacteristicChanged(FtmsUuids.LF_CURRENT_STATE, byteArrayOf(0x04, 0x00))
        assertFalse(machine.gotComplete)
        assertEquals(LifeFitnessLoginStateMachine.State.WAITING_LOGIN_COMPLETE, machine.state)
        assertTrue(transport.logs.any { "hex=0400" in it })
        assertTrue(transport.logs.any { "rejected" in it })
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

    @Test
    fun loginStateMachine_retriesBusyWriteDispatchWithoutSkipping() {
        val codes = mutableMapOf(
            FtmsUuids.LF_CLIENT_MESSAGE to ArrayDeque(listOf(201, 0, 0)),
            FtmsUuids.USER_EMAIL to ArrayDeque(listOf(201, 0)),
        )
        val transport = FakeTransport(writeReturnCodes = codes)
        val profile = UserProfile(age = 28, male = true, targetKg = 70.0, heightCm = 175.0)
        val machine = LifeFitnessLoginStateMachine(transport, profile, Locale.SIMPLIFIED_CHINESE)

        machine.start()
        machine.onMtuChanged(512, 0)
        assertEquals(LifeFitnessLoginStateMachine.State.SENDING_LOGIN_START, machine.state)
        assertEquals(0, transport.writes.size)

        // Fire retry timeout for busy login-start dispatch
        transport.triggerNextTimeout()
        assertEquals(1, transport.writes.size)
        assertEquals(FtmsUuids.LF_CLIENT_MESSAGE, transport.writes.last().charUuid)

        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        machine.onCharacteristicChanged(FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x07))

        // First two User Data writes: FIRST_NAME (rc=0), LAST_NAME (rc=0), then EMAIL (rc=201 -> deferred)
        machine.onCharacteristicWrite(FtmsUuids.USER_FIRST_NAME, 0)
        machine.onCharacteristicWrite(FtmsUuids.USER_LAST_NAME, 0)
        // EMAIL returned 201, not yet recorded in transport.writes
        assertEquals(3, transport.writes.size)

        // Retry timeout dispatches USER_EMAIL with rc=0
        transport.triggerNextTimeout()
        assertEquals(4, transport.writes.size)
        assertEquals(FtmsUuids.USER_EMAIL, transport.writes.last().charUuid)

        // Finish remaining 8 User Data + Preset Summary writes (including EMAIL ack -> AGE, ..., PRESET_SUMMARY)
        repeat(9) {
            machine.onCharacteristicWrite(transport.writes.last().charUuid, 0)
        }
        assertEquals(LifeFitnessLoginStateMachine.State.SENDING_DATA_COMPLETE, machine.state)
        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        machine.onCharacteristicChanged(FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x04, 0x01))

        assertTrue(machine.gotConfirm)
        assertTrue(machine.gotComplete)
        assertEquals(LifeFitnessLoginStateMachine.State.COMPLETED, machine.state)
        assertEquals(13, transport.writes.size)
        assertTrue(transport.logs.any { "login-start dispatch rc=201 attempt=0" in it })
        assertTrue(transport.logs.any { "user-data dispatch" in it && "rc=201 attempt=0" in it })
    }
}
