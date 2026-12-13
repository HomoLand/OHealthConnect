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
                        WristTempDelta(1_765_019_999_000L, 0.20),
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

    @Test
    fun decodeDropsOutOfRangeEndBoundaryDeltaAndEncodeRetainsNewestSlice() {
        val boundarySession = WristTempSession(
            startTimeMs = 1_765_010_000_000L,
            endTimeMs = 1_765_020_000_000L,
            zoneOffsetSeconds = 28800,
            baselineCelsius = 36.15,
            deltas = listOf(
                WristTempDelta(1_765_010_000_000L, -0.15),
                WristTempDelta(1_765_020_000_000L, 0.25),
            ),
            deviceModel = "OPPO Watch",
        )
        val decodedBoundary = HealthConnectPayloadCodec.decode(
            HealthConnectPayloadCodec.encode(CompanionSyncPayload(wristTempSessions = listOf(boundarySession))),
        )
        assertEquals(1, decodedBoundary.wristTempSessions.size)
        assertEquals(listOf(WristTempDelta(1_765_010_000_000L, -0.15)), decodedBoundary.wristTempSessions[0].deltas)

        val manyScale = (1..205).map { idx ->
            ExtractedScaleSample(
                timestampMs = 1_765_000_000_000L + idx * 1_000L,
                zoneOffsetSeconds = 28800,
                weightKg = 60.0 + idx * 0.01,
                bodyFatPct = null,
                heartRateBpm = null,
                leanBodyMassKg = null,
                boneMassKg = null,
                bodyWaterMassKg = null,
                bmrKcalPerDay = null,
                deviceModel = "XIAOMI-S800",
            )
        }
        val manyTemp = (1..105).map { idx ->
            WristTempSession(
                startTimeMs = 1_765_100_000_000L + idx * 100_000L,
                endTimeMs = 1_765_100_060_000L + idx * 100_000L,
                zoneOffsetSeconds = 28800,
                baselineCelsius = 36.1,
                deltas = listOf(WristTempDelta(1_765_100_000_000L + idx * 100_000L, 0.1)),
                deviceModel = "OPPO Watch",
            )
        }
        val sliced = HealthConnectPayloadCodec.decode(
            HealthConnectPayloadCodec.encode(CompanionSyncPayload(scaleSamples = manyScale, wristTempSessions = manyTemp)),
        )
        assertEquals(200, sliced.scaleSamples.size)
        assertEquals(1_765_000_000_000L + 6 * 1_000L, sliced.scaleSamples.first().timestampMs)
        assertEquals(1_765_000_000_000L + 205 * 1_000L, sliced.scaleSamples.last().timestampMs)
        assertEquals(100, sliced.wristTempSessions.size)
        assertEquals(1_765_100_000_000L + 6 * 100_000L, sliced.wristTempSessions.first().startTimeMs)
        assertEquals(1_765_100_000_000L + 105 * 100_000L, sliced.wristTempSessions.last().startTimeMs)
    }

    @Test
    fun decodeOrNullDistinguishesEmptyFromMalformedAndEncodeBoundedFitsMaxBytes() {
        assertEquals(CompanionSyncPayload(), HealthConnectPayloadCodec.decodeOrNull(""))
        assertEquals(CompanionSyncPayload(), HealthConnectPayloadCodec.decodeOrNull("""{"v":1,"scales":[],"temps":[]}"""))
        assertEquals(null, HealthConnectPayloadCodec.decodeOrNull("{bad json"))
        assertEquals(null, HealthConnectPayloadCodec.decodeOrNull("""{"v":99,"scales":[],"temps":[]}"""))
        assertEquals(null, HealthConnectPayloadCodec.decodeOrNull("x".repeat(HealthConnectPayloadCodec.MAX_PAYLOAD_BYTES + 1)))

        val payload = CompanionSyncPayload(
            scaleSamples = (1..20).map { idx ->
                ExtractedScaleSample(
                    timestampMs = 1_765_000_000_000L + idx * 1_000L,
                    zoneOffsetSeconds = 28800,
                    weightKg = 65.0 + idx * 0.1,
                    bodyFatPct = 18.0,
                    heartRateBpm = 65,
                    leanBodyMassKg = 52.0,
                    boneMassKg = 2.8,
                    bodyWaterMassKg = 39.0,
                    bmrKcalPerDay = 1520.0,
                    deviceModel = "XIAOMI-S800",
                )
            },
        )
        val (bounded, encoded) = HealthConnectPayloadCodec.encodeBounded(payload, maxBytes = 600)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= 600)
        assertTrue(bounded.scaleSamples.size < payload.scaleSamples.size)
        assertTrue(bounded.scaleSamples.isNotEmpty())
        assertEquals(payload.scaleSamples.last().timestampMs, bounded.scaleSamples.last().timestampMs)
    }
}
