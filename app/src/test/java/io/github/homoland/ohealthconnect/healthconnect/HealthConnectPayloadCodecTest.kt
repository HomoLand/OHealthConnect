package io.github.homoland.ohealthconnect.healthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectPayloadCodecTest {
    @Test
    fun roundTripsScaleSamplesAndTempSessionsWithoutDataLoss() {
        val payload = CompanionSyncPayload(
            scaleSamples = listOf(
                ExtractedScaleSample(
                    timestampMs = 1_765_000_000_000L,
                    zoneOffsetSeconds = 28800,
                    weightKg = 68.5,
                    bodyFatPct = 18.2,
                    heartRateBpm = 65,
                    leanBodyMassKg = 56.03,
                    boneMassKg = 2.9,
                    bodyWaterMassKg = 40.5,
                    bmrKcalPerDay = 1580.0,
                    deviceModel = "XIAOMI-S800",
                ),
            ),
            wristTempSessions = listOf(
                WristTempSession(
                    startTimeMs = 1_765_010_000_000L,
                    endTimeMs = 1_765_020_000_000L,
                    zoneOffsetSeconds = 28800,
                    baselineCelsius = 36.15,
                    deltas = listOf(
                        WristTempDelta(1_765_010_000_000L, -0.15),
                        WristTempDelta(1_765_020_000_000L, 0.20),
                    ),
                    deviceModel = "OPPO Watch",
                ),
            ),
        )

        val encoded = HealthConnectPayloadCodec.encode(payload)
        val decoded = HealthConnectPayloadCodec.decode(encoded)

        assertEquals(1, decoded.scaleSamples.size)
        assertEquals(payload.scaleSamples[0], decoded.scaleSamples[0])
        assertEquals(1, decoded.wristTempSessions.size)
        assertEquals(payload.wristTempSessions[0], decoded.wristTempSessions[0])
    }

    @Test
    fun decodeRejectsMalformedOrEmptyInputGracefully() {
        assertTrue(HealthConnectPayloadCodec.decode("").isEmpty)
        assertTrue(HealthConnectPayloadCodec.decode("{bad json").isEmpty)
    }
}
