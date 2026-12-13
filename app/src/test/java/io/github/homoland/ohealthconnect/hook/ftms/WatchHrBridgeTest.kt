package io.github.homoland.ohealthconnect.hook.ftms

import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.ftms.watch.BleHrsGattServer
import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WatchHrBridgeTest {
    @Before
    fun setUp() {
        WatchHrBridge.resetForTest()
    }

    @Test
    fun sportCastTakesPrecedenceOverPassiveStoreUntilExpired() {
        val baseMs = 1_000_000L
        WatchHrBridge.onRemoteWatchHr(118, baseMs, WatchHrBridge.SOURCE_PASSIVE_STORE)
        assertEquals(118, WatchHrBridge.latestHrBpm(baseMs + 200_000L))

        WatchHrBridge.onRemoteWatchHr(142, baseMs + 201_000L, WatchHrBridge.SOURCE_SPORT_CAST)
        assertEquals(142, WatchHrBridge.latestHrBpm(baseMs + 205_000L))

        // After 15s Sport Cast TTL expires, falls back to passive store within 5-minute TTL
        assertEquals(118, WatchHrBridge.latestHrBpm(baseMs + 220_000L))

        // After 5-minute passive store TTL expires, returns null
        assertNull(WatchHrBridge.latestHrBpm(baseMs + 305_000L))
    }

    @Test
    fun invalidHeartRateReadingsAreIgnored() {
        val now = 2_000_000L
        WatchHrBridge.onRemoteWatchHr(20, now, WatchHrBridge.SOURCE_SPORT_CAST)
        WatchHrBridge.onRemoteWatchHr(250, now, WatchHrBridge.SOURCE_PASSIVE_STORE)
        assertNull(WatchHrBridge.latestHrBpm(now))
    }

    @Test
    fun latestHrSample_distinguishesLiveSportCastFromPassiveStore() {
        WatchHrBridge.resetForTest()
        val now = 1_700_000_000_000L
        WatchHrBridge.onPassiveStoreHr(108, now - 30_000L, relay = false)
        val passive = WatchHrBridge.latestHrSample(now)!!
        assertEquals(108, passive.bpm)
        org.junit.Assert.assertFalse(passive.isLive)

        WatchHrBridge.onSportCastHr(152, now, relay = false)
        val live = WatchHrBridge.latestHrSample(now + 2_000L)!!
        assertEquals(152, live.bpm)
        org.junit.Assert.assertTrue(live.isLive)
    }

    @Test
    fun bleHrsPacketCodecAndCccdValidation_enforceLiveContactAndStrictCccdChecks() {
        assertArrayEquals(
            byteArrayOf(0x06, 148.toByte()),
            BleHrsGattServer.buildHrMeasurementPayload(148, contactDetected = true),
        )
        assertArrayEquals(
            byteArrayOf(0x04, 0x00),
            BleHrsGattServer.buildHrMeasurementPayload(null, contactDetected = false),
        )
        assertArrayEquals(
            byteArrayOf(0x04, 0x00),
            BleHrsGattServer.buildHrMeasurementPayload(148, contactDetected = false),
        )

        val enable = byteArrayOf(0x01, 0x00)
        assertTrue(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 0,
                preparedWrite = false,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.BODY_SENSOR_LOCATION,
                offset = 0,
                preparedWrite = false,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 1,
                preparedWrite = false,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 0,
                preparedWrite = true,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 0,
                preparedWrite = false,
                value = null,
            ),
        )
    }
}
