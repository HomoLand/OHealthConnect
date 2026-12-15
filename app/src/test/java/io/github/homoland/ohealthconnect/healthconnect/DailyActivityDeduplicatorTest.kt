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

    @Test
    fun perMetricSelectionPreservesPhoneStepsWhenWatchHasZeroSteps_andReconcilesMergedWorkoutTotals() {
        val m0 = baseMs // Phone has steps=85, cal=0; Watch has steps=0, cal=1000
        val wStart = baseMs + 5 * minMs
        val wEnd = wStart + 4 * minMs
        val nowMs = wEnd + 2 * minMs

        val rows = listOf(
            DailyActivityDeduplicator.RawDailyActivityRow(m0, m0 + minMs, 85, 0L, 60, 0, 1, "phone-1", "Phone", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(m0, m0 + minMs, 0, 1000L, 0, 0, 1, "watch-1", "Watch", "+08:00"),
            // Overlapping merged workout minutes: Watch recorded 150 steps/min (600 total), Treadmill/Phone recorded 200 steps/min (800 total)
            DailyActivityDeduplicator.RawDailyActivityRow(wStart, wStart + minMs, 150, 8000L, 90, 1, 1, "watch-1", "Watch", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(wStart + minMs, wStart + 2 * minMs, 150, 8000L, 90, 1, 1, "watch-1", "Watch", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(wStart + 2 * minMs, wStart + 3 * minMs, 150, 8000L, 90, 1, 1, "watch-1", "Watch", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(wStart + 3 * minMs, wStart + 4 * minMs, 150, 8000L, 90, 1, 1, "watch-1", "Watch", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(wStart, wStart + minMs, 200, 9000L, 120, 1, 1, "treadmill-1", "Phone", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(wStart + minMs, wStart + 2 * minMs, 200, 9000L, 120, 1, 1, "treadmill-1", "Phone", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(wStart + 2 * minMs, wStart + 3 * minMs, 200, 9000L, 120, 1, 1, "treadmill-1", "Phone", "+08:00"),
            DailyActivityDeduplicator.RawDailyActivityRow(wStart + 3 * minMs, wStart + 4 * minMs, 200, 9000L, 120, 1, 1, "treadmill-1", "Phone", "+08:00"),
        )
        val workouts = listOf(
            DailyActivityDeduplicator.WorkoutInterval(
                startMs = wStart,
                endMs = wEnd,
                isAbnormalOrDeleted = false,
                workoutSteps = 600,
                workoutCaloriesCal = 32_000L,
                timezone = "+08:00",
            ),
        )

        val plan = DailyActivityDeduplicator.plan(rows, workouts, nowMs)
        assertEquals(1, plan.stepsBuckets.size)
        assertEquals(85, plan.stepsBuckets.single().steps)
        assertEquals(1, plan.calorieBuckets.size)
        assertEquals(1000L, plan.calorieBuckets.single().caloriesCal)

        assertEquals(1, plan.workoutOverrides.size)
        assertEquals(800, plan.workoutOverrides.single().steps)
        assertEquals(36_000L, plan.workoutOverrides.single().caloriesCal)

        assertEquals(1, plan.activeWorkoutCalories.size)
        assertEquals(36_000L, plan.activeWorkoutCalories.single().caloriesCal)

        val (parsedSteps, parsedCal) = DailyActivityDeduplicator.parseWorkoutStats(
            """{"totalSteps":5831,"totalCalories":515000,"abnormalTrack":0}""",
        )
        assertEquals(5831, parsedSteps)
        assertEquals(515_000L, parsedCal)
    }

    @Test
    fun boundaryMinuteProration_preventsPrePostWorkoutInflation_andPreservesJustFinishedFinalMinute() {
        // Workout [baseMs + 24s, baseMs + 143s] (119s):
        // - m0 [0s..60s]: 36s overlap (60% of 60s). Pre-workout walk + workout = 100 steps, 6000 cal -> prorated 60 steps, 3600 cal.
        // - m1 [60s..120s]: 60s full overlap -> 120 steps, 8000 cal.
        // - m2 [120s..180s]: at nowMs = baseMs + 150s, effective bucket end = 150s (30s elapsed), overlap = 23s (120..143).
        //   Bucket has 60 steps, 3000 cal -> prorated 60 * 23/30 = 46 steps, 3000 * 23/30 = 2300 cal.
        // - m3 [180s..240s]: future-tolerated (startMs > nowMs) with workoutFlag=1 -> must NOT be marked obsolete yet.
        val m0 = baseMs
        val m1 = baseMs + minMs
        val m2 = baseMs + 2 * minMs
        val m3 = baseMs + 3 * minMs
        val wStart = baseMs + 24_000L
        val wEnd = baseMs + 143_000L
        val nowMs = baseMs + 150_000L

        val rows = listOf(
            DailyActivityDeduplicator.RawDailyActivityRow(m0, m0 + minMs, 100, 6000L, 80, 1, 1, "watch-1", "Watch"),
            DailyActivityDeduplicator.RawDailyActivityRow(m1, m1 + minMs, 120, 8000L, 95, 1, 1, "watch-1", "Watch"),
            DailyActivityDeduplicator.RawDailyActivityRow(m2, m2 + minMs, 60, 3000L, 45, 1, 1, "watch-1", "Watch"),
            DailyActivityDeduplicator.RawDailyActivityRow(m3, m3 + minMs, 10, 500L, 8, 1, 1, "watch-1", "Watch"),
        )
        // Watch workout totals are 240 steps, 14_500 cal (higher than prorated 60+120+46=226 steps & 3600+8000+2300=13_900 cal,
        // whereas unprorated 100+120+60=280 would have falsely triggered overrideSteps/overrideCal!).
        val workouts = listOf(
            DailyActivityDeduplicator.WorkoutInterval(
                startMs = wStart,
                endMs = wEnd,
                workoutSteps = 240,
                workoutCaloriesCal = 14_500L,
                timezone = "+08:00",
            ),
        )

        val plan = DailyActivityDeduplicator.plan(rows, workouts, nowMs)
        assertTrue(plan.stepsBuckets.isEmpty())
        assertTrue(plan.workoutOverrides.isEmpty())
        assertEquals(setOf(m0.toString(), m1.toString(), m2.toString()), plan.obsoleteDailyClientIds)
        assertFalse(m3.toString() in plan.obsoleteDailyClientIds)
        assertEquals(1, plan.activeWorkoutCalories.size)
        assertEquals(14_500L, plan.activeWorkoutCalories.single().caloriesCal)

        // When OneTimeSport omits totalSteps/totalCalories (null), host overrides align with detail stats
        val omittedStatsPlan = DailyActivityDeduplicator.plan(
            rows = rows,
            workouts = listOf(
                DailyActivityDeduplicator.WorkoutInterval(
                    startMs = wStart,
                    endMs = wEnd,
                    workoutSteps = null,
                    workoutCaloriesCal = null,
                    timezone = "+08:00",
                ),
            ),
            nowMs = nowMs,
        )
        assertEquals(1, omittedStatsPlan.workoutOverrides.size)
        assertEquals(226, omittedStatsPlan.workoutOverrides.single().steps)
        assertEquals(13_900L, omittedStatsPlan.workoutOverrides.single().caloriesCal)
        assertEquals(13_900L, omittedStatsPlan.activeWorkoutCalories.single().caloriesCal)
    }
}
