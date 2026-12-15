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

    @Test
    fun roundTripsAndChunksActiveCaloriesAndObsoleteIds() {
        val entries = (1..20).map { idx ->
            ActiveCalorieEntry(
                startMs = 1_765_000_000_000L + idx * 60_000L,
                endMs = 1_765_000_060_000L + idx * 60_000L,
                zoneOffsetSeconds = 28800,
                caloriesCal = 3_000L + idx,
                clientRecordId = "ohealthconnect-acal-${1_765_000_000_000L + idx * 60_000L}",
                version = 1_765_005_000_000L,
            )
        }
        val payload = CompanionSyncPayload(
            activeCalories = entries,
            obsoleteActiveCalIds = listOf("ohealthconnect-acal-1764999940000", "bad-prefix-ignored"),
        )
        val encoded = HealthConnectPayloadCodec.encode(payload)
        val decoded = HealthConnectPayloadCodec.decodeOrNull(encoded)!!
        assertEquals(entries, decoded.activeCalories)
        assertEquals(listOf("ohealthconnect-acal-1764999940000"), decoded.obsoleteActiveCalIds)

        val chunks = HealthConnectPayloadCodec.encodeChunks(payload, maxChars = 1024)
        assertTrue(chunks.size > 1)
        val reassembled = chunks.flatMap { HealthConnectPayloadCodec.decode(it).activeCalories }
        assertEquals(entries, reassembled)
    }

    @Test
    fun encodeChunks_splitsMoreThan1000ObsoleteIdsAndEmitsDeletesBeforeInserts() {
        val obsoleteIds = (1..2_500).map { "ohealthconnect-acal-${1_765_000_000_000L + it * 60_000L}" }
        val entries = (1..40).map { idx ->
            ActiveCalorieEntry(
                startMs = 1_765_500_000_000L + idx * 60_000L,
                endMs = 1_765_500_060_000L + idx * 60_000L,
                zoneOffsetSeconds = 28800,
                caloriesCal = 4_000L + idx,
                clientRecordId = "ohealthconnect-acal-w-${1_765_500_000_000L + idx * 60_000L}",
                version = 1_765_505_000_000L,
            )
        }
        val payload = CompanionSyncPayload(
            supersededSkinTempClientIds = listOf("ohealthconnect-skintemp-1765000000000"),
            obsoleteActiveCalIds = obsoleteIds,
            activeCalories = entries,
        )
        val chunks = HealthConnectPayloadCodec.encodeChunks(payload, maxChars = 4096)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= 4096 })

        val decodedChunks = chunks.map { HealthConnectPayloadCodec.decodeOrNull(it)!! }
        val allObsolete = decodedChunks.flatMap { it.obsoleteActiveCalIds }
        val allInserted = decodedChunks.flatMap { it.activeCalories }
        assertEquals(obsoleteIds, allObsolete)
        assertEquals(entries, allInserted)
        assertEquals(listOf("ohealthconnect-skintemp-1765000000000"), decodedChunks.flatMap { it.supersededSkinTempClientIds })

        val lastDeleteChunkIdx = decodedChunks.indexOfLast {
            it.obsoleteActiveCalIds.isNotEmpty() || it.supersededSkinTempClientIds.isNotEmpty()
        }
        val firstInsertChunkIdx = decodedChunks.indexOfFirst {
            it.activeCalories.isNotEmpty() || it.wristTempSessions.isNotEmpty() || it.scaleSamples.isNotEmpty()
        }
        assertTrue(lastDeleteChunkIdx <= firstInsertChunkIdx)
    }

    @Test
    fun encodeBounded_dropsOldestActiveCaloriesBeforeObsoleteIdsAndHandlesMaxEntriesQuickly() {
        val entries = (1..HealthConnectPayloadCodec.MAX_ACTIVE_CAL_ENTRIES).map { idx ->
            ActiveCalorieEntry(
                startMs = 1_765_000_000_000L + idx * 60_000L,
                endMs = 1_765_000_060_000L + idx * 60_000L,
                zoneOffsetSeconds = 28800,
                caloriesCal = 2_500L + idx,
                clientRecordId = "ohealthconnect-acal-${1_765_000_000_000L + idx * 60_000L}",
                version = 1_765_900_000_000L,
            )
        }
        val obsolete = (1..HealthConnectPayloadCodec.MAX_OBSOLETE_ACAL_IDS).map { idx ->
            "ohealthconnect-acal-${1_760_000_000_000L + idx * 60_000L}"
        }
        val temps = (1..10).map { sIdx ->
            val start = 1_765_100_000_000L + sIdx * 86_400_000L
            WristTempSession(
                startTimeMs = start,
                endTimeMs = start + 600 * 60_000L,
                zoneOffsetSeconds = 28800,
                baselineCelsius = 36.1,
                deltas = (0 until 500).map { dIdx ->
                    WristTempDelta(start + dIdx * 60_000L, 0.1)
                },
                deviceModel = "OPPO Watch",
            )
        }
        val payload = CompanionSyncPayload(
            wristTempSessions = temps,
            activeCalories = entries,
            obsoleteActiveCalIds = obsolete,
        )
        // Verify full payload exceeds MAX_PAYLOAD_BYTES before bounding
        assertTrue(HealthConnectPayloadCodec.encode(payload).toByteArray(Charsets.UTF_8).size > HealthConnectPayloadCodec.MAX_PAYLOAD_BYTES)

        val (bounded, encoded) = HealthConnectPayloadCodec.encodeBounded(payload)
        assertTrue(encoded.length <= HealthConnectPayloadCodec.MAX_PAYLOAD_BYTES)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= HealthConnectPayloadCodec.MAX_PAYLOAD_BYTES)
        assertEquals(temps, bounded.wristTempSessions)
        assertEquals(obsolete, bounded.obsoleteActiveCalIds)
        assertTrue(bounded.activeCalories.size < entries.size)
        assertTrue(bounded.activeCalories.isNotEmpty())
        assertEquals(entries.last().clientRecordId, bounded.activeCalories.last().clientRecordId)
    }
}
