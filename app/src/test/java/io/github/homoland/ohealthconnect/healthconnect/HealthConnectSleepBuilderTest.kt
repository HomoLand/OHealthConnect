package io.github.homoland.ohealthconnect.healthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectSleepBuilderTest {
    private val minMs = 60_000L
    private val hourMs = 60L * minMs

    @Test
    fun daytimeSleepEnding10SecondsAgoIsIncludedImmediatelyWithoutHoldback() {
        val start = 1_797_200_000_000L
        val nowMs = start + 180 * minMs + 10_000L // woken just 10s ago (inside old 30-min holdback!)
        val rows = listOf(
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 1, start, start + minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 4, start, start + 60 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 2, start + 60 * minMs, start + 120 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 3, start + 120 * minMs, start + 170 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 5, start + 170 * minMs, start + 180 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 6, start + 180 * minMs, start + 180 * minMs, 1),
        )

        val sessions = HealthConnectSleepBuilder.buildSessions(rows, nowMs)
        assertEquals(1, sessions.size)
        val s = sessions.single()
        assertEquals(start, s.startMs)
        assertEquals(start + 180 * minMs, s.endMs)
        assertEquals("sleep-${Integer.toHexString("watch-1".hashCode())}-$start", s.clientRecordId)
        assertEquals(
            listOf(
                HealthConnectSleepBuilder.STAGE_TYPE_SLEEPING_LIGHT,
                HealthConnectSleepBuilder.STAGE_TYPE_SLEEPING_DEEP,
                HealthConnectSleepBuilder.STAGE_TYPE_SLEEPING_REM,
                HealthConnectSleepBuilder.STAGE_TYPE_AWAKE,
            ),
            s.stages.map { it.platformStageType },
        )
    }

    @Test
    fun splitsSessionsByStateMarkersAndFourHourGap_andFiltersHiddenRows() {
        val t0 = 1_797_200_000_000L
        val session2Start = t0 + 5 * hourMs // > 4h gap even without marker
        val rows = listOf(
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 4, t0, t0 + 30 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 0, t0 + 30 * minMs, t0 + 35 * minMs, 1),
            // Hidden row must be excluded
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 2, t0 + 35 * minMs, t0 + 45 * minMs, 2),
            // Session 2 after > 4h gap, point rows with end == start derive 1-min duration
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 4, session2Start, session2Start, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 2, session2Start + minMs, session2Start + minMs, 1),
        )

        val sessions = HealthConnectSleepBuilder.buildSessions(rows, nowMs = session2Start + 10 * minMs)
        assertEquals(2, sessions.size)
        assertEquals(t0, sessions[0].startMs)
        assertEquals(t0 + 35 * minMs, sessions[0].endMs)
        assertEquals(session2Start, sessions[1].startMs)
        assertEquals(session2Start + 2 * minMs, sessions[1].endMs)
        assertEquals(2, sessions[1].stages.size)
    }

    @Test
    fun clampsOverlappingStagesAndDropsZeroStageBoundaryMarkers() {
        val t0 = 1_797_200_000_000L
        val rows = listOf(
            // Degenerate single boundary marker
            HealthConnectSleepBuilder.RawSleepRow("watch-a", 2, 1, t0, t0 + 1000L, 1),
            // Overlapping stages on watch-b
            HealthConnectSleepBuilder.RawSleepRow("watch-b", 1, 4, t0, t0 + 10 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-b", 1, 2, t0 + 5 * minMs, t0 + 15 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-b", 1, 3, t0 + 10 * minMs, t0 + 20 * minMs, 1),
        )
        val sessions = HealthConnectSleepBuilder.buildSessions(rows, nowMs = t0 + 30 * minMs)
        assertEquals(1, sessions.size)
        val s = sessions.single()
        assertEquals(2, s.stages.size)
        assertEquals(HealthConnectSleepBuilder.STAGE_TYPE_SLEEPING_LIGHT, s.stages[0].platformStageType)
        assertEquals(HealthConnectSleepBuilder.STAGE_TYPE_SLEEPING_REM, s.stages[1].platformStageType)
        assertTrue(s.stages[1].startMs >= s.stages[0].endMs)
    }

    @Test
    fun clampsFutureSessionEndAndStagesToNowMs_andRejectsFarFutureOrNotYetStarted() {
        val t0 = 1_797_200_000_000L
        val nowMs = t0 + 10 * minMs + 20_000L
        val ongoingRows = listOf(
            // Last point row starts 20s before nowMs; 1-min derived end is nowMs + 40s (within 5-min tolerance)
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 4, t0, t0 + 10 * minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 2, t0 + 10 * minMs, t0 + 10 * minMs, 1),
        )
        val clamped = HealthConnectSleepBuilder.buildSessions(ongoingRows, nowMs)
        assertEquals(1, clamped.size)
        assertEquals(nowMs, clamped.single().endMs)
        assertEquals(nowMs, clamped.single().stages.last().endMs)

        // Session starting at nowMs or ending > 5 min in future must be dropped
        val notStartedOrFarFuture = listOf(
            HealthConnectSleepBuilder.RawSleepRow("watch-2", 1, 4, nowMs, nowMs + minMs, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-3", 1, 4, t0, nowMs + 6 * minMs, 1),
        )
        assertTrue(HealthConnectSleepBuilder.buildSessions(notStartedOrFarFuture, nowMs).isEmpty())
    }

    @Test
    fun splitsMorningSleepAndAfternoonNapAcross170MinuteGap_andKeeps30MinGapMergedWithMonotonicVersion() {
        val nightStart = 1_797_278_640_000L // 04:04
        val nightEnd = nightStart + 398 * minMs // 10:42
        val napStart = nightEnd + 170 * minMs // 13:32 (170-min daytime gap)
        val napEnd = napStart + 29 * minMs // 14:01
        val mergedGapStart = napEnd + 30 * minMs // exactly 30 min gap -> stays merged per `> 30 min`
        val mergedGapEnd = mergedGapStart + 10 * minMs
        val nowMs = mergedGapEnd + 3 * hourMs

        val rows = listOf(
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 4, nightStart, nightEnd, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 4, napStart, napEnd, 1),
            HealthConnectSleepBuilder.RawSleepRow("watch-1", 1, 4, mergedGapStart, mergedGapEnd, 1),
        )

        val sessions = HealthConnectSleepBuilder.buildSessions(rows, nowMs)
        assertEquals(2, sessions.size)
        assertEquals(nightStart, sessions[0].startMs)
        assertEquals(nightEnd, sessions[0].endMs)
        // Monotonic version >= nowMs ensures split morning session overwrites older stitched [nightStart..napEnd]
        assertTrue(sessions[0].version >= nowMs)
        assertTrue(sessions[0].version > napEnd)

        assertEquals(napStart, sessions[1].startMs)
        assertEquals(mergedGapEnd, sessions[1].endMs)
    }
}
