package io.github.homoland.ohealthconnect.healthconnect

import io.github.homoland.ohealthconnect.hook.oppo.OppoHealthDbReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyActivityDeduplicatorTest {
    private val minMs = 60_000L
    private val baseMs = 1_797_240_000_000L

    @Test
    fun excludesWorkoutOverlapsAndCollectsObsoleteDailyAndAbnormalWorkoutIds() {
        val m0 = baseMs // non-workout minute
        val m1 = baseMs + minMs // overlaps active workout [baseMs + 70s, baseMs + 250s]
        val m2 = baseMs + 2 * minMs // starts right on exact active workout start? Let's test exact match separately
        val m3 = baseMs + 3 * minMs // inside active workout with workoutFlag = 0
        val m4 = baseMs + 5 * minMs // post-workout minute, in progress (end == m4 + 60s > now)

        val nowMs = m4 + 25_000L
        val activeStart = baseMs + 70_000L
        val activeEnd = baseMs + 250_000L
        val abnormalStart = baseMs - 600_000L
        val abnormalEnd = baseMs - 300_000L

        val rows = listOf(
            // Phone and Watch duplicate at m0 -> Watch wins
            DailyActivityDeduplicator.RawDailyActivityRow(m0, m0 + minMs, 20, 2000L, 15, 0, 1, "phone-1", "Phone", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(m0, m0 + minMs, 35, 3000L, 28, 0, 1, "watch-1", "Watch", "+08:00"),
            // Workout-marked minute at m1 -> excluded and marked obsolete
            DailyActivityDeduplicator.RawDailyActivityRow(m1, m1 + minMs, 110, 8000L, 90, 1, 1, "watch-1", "Watch", "+08:00"),
            // Unflagged workout overlap at m2,m3 -> excluded and marked obsolete
            DailyActivityDeduplicator.RawDailyActivityRow(m2, m2 + minMs, 120, 9000L, 100, 0, 1, "watch-1", "Watch", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(m3, m3 + minMs, 130, 9500L, 105, 0, 1, "watch-1", "Watch", "+08:00"),
            // In-progress minute at m4 -> included with end clamped to nowMs
            DailyActivityDeduplicator.RawDailyActivityRow(m4, m4 + minMs, 18, 1500L, 14, 0, 1, "watch-1", "Watch", "+08:00"),
            // Hidden row must be skipped
            DailyActivityDeduplicator.RawDailyActivityRow(m4 + minMs, m4 + 2 * minMs, 50, 4000L, 40, 0, 2, "watch-1", "Watch", "+08:00"),
        )

        val workouts = listOf(
            DailyActivityDeduplicator.WorkoutInterval(activeStart, activeEnd, isAbnormalOrDeleted = false),
            DailyActivityDeduplicator.WorkoutInterval(abnormalStart, abnormalEnd, isAbnormalOrDeleted = true),
        )

        val plan = DailyActivityDeduplicator.plan(rows, workouts, nowMs)
        assertEquals(listOf(m0, m4), plan.stepsBuckets.map { it.startMs })
        assertEquals(35, plan.stepsBuckets[0].steps)
        assertEquals(m0 + minMs, plan.stepsBuckets[0].endMs)
        assertEquals(nowMs, plan.stepsBuckets[1].endMs) // in-progress clamped!
        assertEquals(listOf(m0, m4), plan.calorieBuckets.map { it.startMs })
        assertEquals(listOf(m0, m4), plan.distanceBuckets.map { it.startMs })
        assertEquals(setOf(m1.toString(), m2.toString(), m3.toString()), plan.obsoleteDailyClientIds)
        assertEquals(setOf(abnormalStart.toString()), plan.obsoleteWorkoutClientIds)
        assertEquals(
            setOf(
                DailyActivityDeduplicator.dailyDistanceClientId("watch-1", m1),
                DailyActivityDeduplicator.dailyDistanceClientId("watch-1", m2),
                DailyActivityDeduplicator.dailyDistanceClientId("watch-1", m3),
            ),
            plan.obsoleteDailyDistanceClientIds,
        )
        assertEquals(m4, plan.maxObservedTsMs)
    }

    @Test
    fun activeWorkoutStartingOnMinuteBoundaryNeverDeletedAsObsoleteDailyId_andParsesAbnormalTrack() {
        val exactStart = baseMs
        val rows = listOf(
            DailyActivityDeduplicator.RawDailyActivityRow(exactStart, exactStart + minMs, 80, 6000L, 70, 1, 1, "watch-1", "Watch"),
        )
        val workouts = listOf(
            DailyActivityDeduplicator.WorkoutInterval(exactStart, exactStart + 10 * minMs, isAbnormalOrDeleted = false),
            // Abnormal duplicate that somehow shares exactStart must NOT cause active workout to be deleted
            DailyActivityDeduplicator.WorkoutInterval(exactStart, exactStart + 10 * minMs, isAbnormalOrDeleted = true),
        )
        val plan = DailyActivityDeduplicator.plan(rows, workouts, exactStart + 20 * minMs)
        assertTrue(plan.stepsBuckets.isEmpty())
        assertFalse(exactStart.toString() in plan.obsoleteDailyClientIds)
        assertFalse(exactStart.toString() in plan.obsoleteWorkoutClientIds)

        assertEquals(0, DailyActivityDeduplicator.parseAbnormalTrack(null))
        assertEquals(0, DailyActivityDeduplicator.parseAbnormalTrack(""))
        assertEquals(0, DailyActivityDeduplicator.parseAbnormalTrack("""{"totalTime":60000}"""))
        assertEquals(1000, DailyActivityDeduplicator.parseAbnormalTrack("""{"abnormalTrack":1000,"sportMode":21}"""))
    }

    @Test
    fun dailyActivityChunkRangesAndDeduplicateRawRows_preserveBoundaryAndInProgressMinutes() {
        val start = baseMs
        val sevenDaysMs = 7L * 24L * 60L * 60L * 1000L
        val end = start + 14L * 24L * 60L * 60L * 1000L + 25_000L
        val chunks = OppoHealthDbReader.dailyActivityChunkRanges(start, end)
        assertEquals(3, chunks.size)
        // Each 7-day chunk extends +60_000L so a minute starting on chunkEnd passes `end_time <= ?`
        assertEquals(start + sevenDaysMs + minMs, chunks[0].second)
        assertEquals(start + sevenDaysMs + 1L, chunks[1].first)
        assertEquals(start + 2 * sevenDaysMs + 1L + minMs, chunks[1].second)
        assertEquals(end + minMs, chunks[2].second)

        val boundaryMinute = start + sevenDaysMs
        val raw = listOf(
            DailyActivityDeduplicator.RawDailyActivityRow(boundaryMinute, boundaryMinute + minMs, 42, 3200L, 30, 0, 1, "watch-1", "Watch"),
            // Duplicate emitted by overlapping boundary chunk
            DailyActivityDeduplicator.RawDailyActivityRow(boundaryMinute, boundaryMinute + minMs, 42, 3200L, 30, 0, 1, "watch-1", "Watch"),
            // In-progress minute starting right before `end`
            DailyActivityDeduplicator.RawDailyActivityRow(start + 14L * 24L * 60L * 60L * 1000L, start + 14L * 24L * 60L * 60L * 1000L + minMs, 12, 900L, 8, 0, 1, "watch-1", "Watch"),
        )
        val deduped = OppoHealthDbReader.deduplicateDailyActivityRows(raw)
        assertEquals(2, deduped.size)

        val plan = DailyActivityDeduplicator.plan(deduped, emptyList(), nowMs = end)
        assertEquals(2, plan.stepsBuckets.size)
        assertEquals(boundaryMinute + minMs, plan.stepsBuckets[0].endMs)
        assertEquals(end, plan.stepsBuckets[1].endMs)
    }

    @Test
    fun workoutLedger_detectsSoftDeletedWorkoutsAndRemovesOnlyAfterCleanupSucceeds() {
        val wOld = baseMs - 10 * minMs // outside [planStart, now]
        val wDeleted = baseMs + 2 * minMs // inside [planStart, now], soft-deleted (missing from queriedWorkouts)
        val wActive = baseMs + 5 * minMs // still active
        val wFuture = baseMs + 15 * minMs // ends after now

        val planStart = baseMs
        val nowMs = baseMs + 12 * minMs

        val initialLedger = DailyActivityDeduplicator.parseWorkoutLedger(
            """
            $wOld:${wOld + 3 * minMs}
            $wDeleted:${wDeleted + 2 * minMs}
            $wActive:${wActive + 4 * minMs}
            $wFuture:${nowMs + 5 * minMs}
            bad-line
            """.trimIndent(),
        )
        assertEquals(4, initialLedger.size)

        val queried = listOf(
            DailyActivityDeduplicator.WorkoutInterval(wActive, wActive + 4 * minMs, isAbnormalOrDeleted = false),
        )
        val disappeared = DailyActivityDeduplicator.findDisappearedWorkoutIds(
            ledger = initialLedger,
            queriedWorkouts = queried,
            windowStartMs = planStart,
            windowEndMs = nowMs,
        )
        assertEquals(setOf(wDeleted.toString()), disappeared)

        val plan = DailyActivityDeduplicator.plan(
            rows = emptyList(),
            workouts = queried,
            nowMs = nowMs,
            disappearedWorkoutClientIds = disappeared,
        )
        assertEquals(setOf(wDeleted.toString()), plan.obsoleteWorkoutClientIds)

        // Failed cleanup must keep wDeleted in ledger for retry
        val afterFailedCleanup = DailyActivityDeduplicator.applyWorkoutLedgerUpdates(
            ledger = initialLedger,
            queriedWorkouts = queried,
            cleanedWorkoutIds = emptySet(),
        )
        assertTrue(afterFailedCleanup.containsKey(wDeleted))

        // Succeeded cleanup removes wDeleted from ledger and bounds size
        val afterSucceededCleanup = DailyActivityDeduplicator.applyWorkoutLedgerUpdates(
            ledger = initialLedger,
            queriedWorkouts = queried,
            cleanedWorkoutIds = setOf(wDeleted.toString()),
            maxEntries = 2,
        )
        assertFalse(afterSucceededCleanup.containsKey(wDeleted))
        assertEquals(2, afterSucceededCleanup.size)
        val reParsed = DailyActivityDeduplicator.parseWorkoutLedger(
            DailyActivityDeduplicator.encodeWorkoutLedger(afterSucceededCleanup, maxEntries = 2),
        )
        assertEquals(afterSucceededCleanup, reParsed)
    }
}
