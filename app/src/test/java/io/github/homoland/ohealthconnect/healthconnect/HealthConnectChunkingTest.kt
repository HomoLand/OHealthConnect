package io.github.homoland.ohealthconnect.healthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectChunkingTest {
    @Test
    fun encodeChunks_splitsOversizedPayloadAndRoundTripsLosslessly() {
        val scales = (1..24).map { idx ->
            ExtractedScaleSample(
                timestampMs = 1_700_000_000_000L + idx * 60_000L,
                zoneOffsetSeconds = 28_800,
                weightKg = 60.0 + idx * 0.1,
                bodyFatPct = 18.0,
                heartRateBpm = 72,
                leanBodyMassKg = 49.0,
                boneMassKg = 3.0,
                bodyWaterMassKg = 36.0,
                bmrKcalPerDay = 1500.0,
                deviceModel = "XIAOMI-MS3001",
            )
        }
        val temps = (1..8).map { idx ->
            val start = 1_700_100_000_000L + idx * 86_400_000L
            WristTempSession(
                startTimeMs = start,
                endTimeMs = start + 180_000L,
                zoneOffsetSeconds = 28_800,
                baselineCelsius = 34.2,
                deltas = listOf(
                    WristTempDelta(start, 0.1),
                    WristTempDelta(start + 60_000L, 0.2),
                ),
                deviceModel = "OPPO Watch X2",
            )
        }
        val payload = CompanionSyncPayload(scaleSamples = scales, wristTempSessions = temps)
        val chunks = HealthConnectPayloadCodec.encodeChunks(payload, maxChars = 1024)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 1024 })

        val decodedScales = mutableListOf<ExtractedScaleSample>()
        val decodedTemps = mutableListOf<WristTempSession>()
        for (chunk in chunks) {
            val part = HealthConnectPayloadCodec.decode(chunk)
            decodedScales += part.scaleSamples
            decodedTemps += part.wristTempSessions
        }
        assertEquals(scales, decodedScales)
        assertEquals(temps, decodedTemps)
    }
}
