package io.github.homoland.ohealthconnect.healthconnect

import org.json.JSONObject

/**
 * Deduplicates 1-minute `DBSportDataDetail` daily activity buckets against active `OneTimeSport` workouts
 * to prevent Health Connect step/calorie double-counting, while also identifying obsolete/abnormal records
 * to delete cleanly.
 */
internal object DailyActivityDeduplicator {
    private const val MINUTE_MS = 60_000L
    private const val FUTURE_TOLERANCE_MS = 60_000L
    private const val MAX_STEPS_PER_MINUTE = 1_000_000
    private const val MAX_CALORIES_PER_MINUTE = 1_000_000_000L
    private const val MAX_WORKOUT_STEPS = 1_000_000
    private const val MAX_WORKOUT_CALORIES_CAL = 1_000_000_000L
    private const val MAX_DISTANCE_METERS_PER_MINUTE = 100_000
    const val MAX_WORKOUT_LEDGER_ENTRIES = 2000

    internal data class WorkoutInterval(
        val startMs: Long,
        val endMs: Long,
        val isAbnormalOrDeleted: Boolean = false,
        val workoutSteps: Int? = null,
        val workoutCaloriesCal: Long? = null,
        val timezone: String? = null,
    )

    internal data class WorkoutActivityOverride(
        val startMs: Long,
        val endMs: Long,
        val steps: Int?,
        val caloriesCal: Long?,
        val timezone: String?,
    )

    internal data class RawDailyActivityRow(
        val startMs: Long,
        val endMs: Long,
        val steps: Int,
        val caloriesCal: Long,
        val distanceMeters: Int,
        val workoutFlag: Int,
        val display: Int,
        val deviceUniqueId: String,
        val deviceType: String,
        val timezone: String? = null,
    )

    internal data class DailyBucket(
        val startMs: Long,
        val endMs: Long,
        val steps: Int,
        val caloriesCal: Long,
        val distanceMeters: Int,
        val deviceUniqueId: String,
        val deviceType: String,
        val timezone: String?,
    )

    internal data class DailyActivityPlan(
        val stepsBuckets: List<DailyBucket>,
        val calorieBuckets: List<DailyBucket>,
        val distanceBuckets: List<DailyBucket>,
        val obsoleteDailyClientIds: Set<String>,
        val obsoleteDailyDistanceClientIds: Set<String>,
        val obsoleteWorkoutClientIds: Set<String>,
        val maxObservedTsMs: Long?,
        val workoutOverrides: List<WorkoutActivityOverride> = emptyList(),
        val activeWorkoutCalories: List<DailyBucket> = emptyList(),
    )

    fun parseAbnormalTrack(metaDataJson: String?): Int {
        val raw = metaDataJson?.trim().orEmpty()
        if (raw.isEmpty() || !raw.startsWith("{")) return 0
        return runCatching { JSONObject(raw).optInt("abnormalTrack", 0) }.getOrDefault(0)
    }

    fun parseWorkoutStats(metaDataJson: String?): Pair<Int?, Long?> {
        val raw = metaDataJson?.trim().orEmpty()
        if (raw.isEmpty() || !raw.startsWith("{")) return null to null
        return runCatching {
            val json = JSONObject(raw)
            val steps = if (json.has("totalSteps") && !json.isNull("totalSteps")) {
                json.optInt("totalSteps", -1).takeIf { it >= 0 }
            } else {
                null
            }
            val calories = if (json.has("totalCalories") && !json.isNull("totalCalories")) {
                json.optLong("totalCalories", -1L).takeIf { it >= 0L }
            } else {
                null
            }
            steps to calories
        }.getOrDefault(null to null)
    }

    fun isWearableDeviceType(deviceType: String?): Boolean {
        val clean = deviceType?.trim().orEmpty()
        return clean.isNotEmpty() &&
            !clean.equals("Phone", ignoreCase = true) &&
            !clean.equals("mobile", ignoreCase = true)
    }

    fun dailyDistanceClientId(deviceUniqueId: String, startMs: Long): String =
        "ohealthconnect-dist-${Integer.toHexString(deviceUniqueId.hashCode())}-$startMs"

    fun plan(
        rows: List<RawDailyActivityRow>,
        workouts: List<WorkoutInterval>,
        nowMs: Long,
        disappearedWorkoutClientIds: Set<String> = emptySet(),
    ): DailyActivityPlan {
        val activeWorkouts = workouts.filter {
            !it.isAbnormalOrDeleted && it.startMs > 0L && it.endMs > it.startMs
        }
        val activeWorkoutStartIds = activeWorkouts.mapTo(HashSet()) { it.startMs.toString() }
        val obsoleteWorkoutClientIds = workouts
            .asSequence()
            .filter { it.isAbnormalOrDeleted && it.startMs > 0L }
            .map { it.startMs.toString() }
            .filter { it !in activeWorkoutStartIds }
            .toCollection(LinkedHashSet())
        for (id in disappearedWorkoutClientIds) {
            val clean = id.trim()
            if (clean.isNotEmpty() && clean !in activeWorkoutStartIds) {
                obsoleteWorkoutClientIds += clean
            }
        }

        val validRows = rows.filter {
            it.display == 1 && it.startMs > 0L && it.startMs <= nowMs + FUTURE_TOLERANCE_MS
        }
        val maxObservedTs = validRows.maxOfOrNull { minOf(it.startMs, nowMs) }

        val bestStepsByStart = LinkedHashMap<Long, RawDailyActivityRow>()
        val bestCaloriesByStart = LinkedHashMap<Long, RawDailyActivityRow>()
        val bestDistanceByStart = LinkedHashMap<Long, RawDailyActivityRow>()
        val rowsByStart = LinkedHashMap<Long, MutableList<RawDailyActivityRow>>()
        val distIdsByStart = LinkedHashMap<Long, MutableSet<String>>()
        for (row in validRows) {
            rowsByStart.getOrPut(row.startMs) { mutableListOf() } += row
            if (isWearableDeviceType(row.deviceType) && row.distanceMeters in 1..MAX_DISTANCE_METERS_PER_MINUTE) {
                distIdsByStart.getOrPut(row.startMs) { LinkedHashSet() } +=
                    dailyDistanceClientId(row.deviceUniqueId, row.startMs)
                val existingDist = bestDistanceByStart[row.startMs]
                if (existingDist == null || compareDistanceCandidate(row, existingDist) < 0) {
                    bestDistanceByStart[row.startMs] = row
                }
            }
            val existingSteps = bestStepsByStart[row.startMs]
            if (existingSteps == null || compareStepsCandidate(row, existingSteps) < 0) {
                bestStepsByStart[row.startMs] = row
            }
            val existingCal = bestCaloriesByStart[row.startMs]
            if (existingCal == null || compareCaloriesCandidate(row, existingCal) < 0) {
                bestCaloriesByStart[row.startMs] = row
            }
        }

        val stepsBuckets = mutableListOf<DailyBucket>()
        val calorieBuckets = mutableListOf<DailyBucket>()
        val distanceBuckets = mutableListOf<DailyBucket>()
        val obsoleteDailyClientIds = LinkedHashSet<String>()
        val obsoleteDistanceClientIds = LinkedHashSet<String>()

        // Accumulate detail sums per active workout so merged workouts recover treadmill/merged steps & calories.
        val dedupedStepsByWorkout = HashMap<WorkoutInterval, Long>()
        val dedupedCalByWorkout = HashMap<WorkoutInterval, Long>()
        val deviceStepsByWorkout = HashMap<WorkoutInterval, HashMap<String, Long>>()
        val deviceCalByWorkout = HashMap<WorkoutInterval, HashMap<String, Long>>()

        for ((startMs, minuteRows) in rowsByStart.entries.sortedBy { it.key }) {
            val stepsRow = bestStepsByStart[startMs] ?: continue
            val calRow = bestCaloriesByStart[startMs] ?: stepsRow
            val rawEndMs = maxOf(
                if (stepsRow.endMs > startMs) stepsRow.endMs else startMs + MINUTE_MS,
                if (calRow.endMs > startMs) calRow.endMs else startMs + MINUTE_MS,
            )
            val matchingWorkouts = activeWorkouts.filter { startMs < it.endMs && rawEndMs > it.startMs }
            val overlapsWorkout = matchingWorkouts.isNotEmpty() || minuteRows.any { it.workoutFlag != 0 }

            if (overlapsWorkout) {
                if (startMs < nowMs) {
                    val id = startMs.toString()
                    if (id !in activeWorkoutStartIds) {
                        obsoleteDailyClientIds += id
                    }
                    distIdsByStart[startMs]?.let { obsoleteDistanceClientIds += it }

                    fun prorateForWorkout(value: Long, rowEndMs: Long, workout: WorkoutInterval): Long {
                        val rowRawEnd = if (rowEndMs > startMs) rowEndMs else startMs + MINUTE_MS
                        val effEnd = minOf(rowRawEnd, nowMs)
                        if (effEnd <= startMs) return 0L
                        val bucketDurMs = effEnd - startMs
                        val overlapMs = minOf(effEnd, workout.endMs) - maxOf(startMs, workout.startMs)
                        if (overlapMs <= 0L) return 0L
                        if (overlapMs >= bucketDurMs) return value
                        return kotlin.math.round(
                            value.toDouble() * overlapMs.toDouble() / bucketDurMs.toDouble(),
                        ).toLong()
                    }

                    for (w in matchingWorkouts) {
                        if (stepsRow.steps in 1..MAX_STEPS_PER_MINUTE) {
                            val proratedSteps = prorateForWorkout(stepsRow.steps.toLong(), stepsRow.endMs, w)
                            if (proratedSteps > 0L) {
                                dedupedStepsByWorkout[w] = (dedupedStepsByWorkout[w] ?: 0L) + proratedSteps
                            }
                        }
                        if (calRow.caloriesCal in 1L..MAX_CALORIES_PER_MINUTE) {
                            val proratedCal = prorateForWorkout(calRow.caloriesCal, calRow.endMs, w)
                            if (proratedCal > 0L) {
                                dedupedCalByWorkout[w] = (dedupedCalByWorkout[w] ?: 0L) + proratedCal
                            }
                        }
                        val devSteps = deviceStepsByWorkout.getOrPut(w) { HashMap() }
                        val devCal = deviceCalByWorkout.getOrPut(w) { HashMap() }
                        for (r in minuteRows) {
                            if (r.steps in 1..MAX_STEPS_PER_MINUTE) {
                                val prorated = prorateForWorkout(r.steps.toLong(), r.endMs, w)
                                if (prorated > 0L) {
                                    devSteps[r.deviceUniqueId] = (devSteps[r.deviceUniqueId] ?: 0L) + prorated
                                }
                            }
                            if (r.caloriesCal in 1L..MAX_CALORIES_PER_MINUTE) {
                                val prorated = prorateForWorkout(r.caloriesCal, r.endMs, w)
                                if (prorated > 0L) {
                                    devCal[r.deviceUniqueId] = (devCal[r.deviceUniqueId] ?: 0L) + prorated
                                }
                            }
                        }
                    }
                }
                continue
            }

            // Clamp an in-progress minute's endTime to nowMs so Health Connect accepts it immediately
            // without rejecting future end times; subsequent syncs upsert the completed 60s bucket.
            fun effectiveEnd(row: RawDailyActivityRow): Long? {
                val rowEnd = if (row.endMs > startMs) row.endMs else startMs + MINUTE_MS
                val eff = when {
                    rowEnd <= nowMs -> rowEnd
                    startMs < nowMs -> nowMs
                    else -> return null
                }
                return eff.takeIf { it > startMs }
            }

            if (stepsRow.steps in 1..MAX_STEPS_PER_MINUTE) {
                effectiveEnd(stepsRow)?.let { endMs ->
                    stepsBuckets += DailyBucket(
                        startMs = startMs,
                        endMs = endMs,
                        steps = stepsRow.steps,
                        caloriesCal = stepsRow.caloriesCal,
                        distanceMeters = stepsRow.distanceMeters,
                        deviceUniqueId = stepsRow.deviceUniqueId,
                        deviceType = stepsRow.deviceType,
                        timezone = stepsRow.timezone,
                    )
                }
            }
            if (calRow.caloriesCal in 1L..MAX_CALORIES_PER_MINUTE) {
                effectiveEnd(calRow)?.let { endMs ->
                    calorieBuckets += DailyBucket(
                        startMs = startMs,
                        endMs = endMs,
                        steps = calRow.steps,
                        caloriesCal = calRow.caloriesCal,
                        distanceMeters = calRow.distanceMeters,
                        deviceUniqueId = calRow.deviceUniqueId,
                        deviceType = calRow.deviceType,
                        timezone = calRow.timezone,
                    )
                }
            }
            bestDistanceByStart[startMs]?.let { distRow ->
                effectiveEnd(distRow)?.let { endMs ->
                    distanceBuckets += DailyBucket(
                        startMs = startMs,
                        endMs = endMs,
                        steps = distRow.steps,
                        caloriesCal = distRow.caloriesCal,
                        distanceMeters = distRow.distanceMeters,
                        deviceUniqueId = distRow.deviceUniqueId,
                        deviceType = distRow.deviceType,
                        timezone = distRow.timezone,
                    )
                }
            }
        }

        val workoutOverrides = mutableListOf<WorkoutActivityOverride>()
        val activeWorkoutCalories = mutableListOf<DailyBucket>()
        for (w in activeWorkouts) {
            val wEnd = minOf(w.endMs, nowMs)
            if (wEnd <= w.startMs) continue
            val maxSingleDevSteps = deviceStepsByWorkout[w]?.values?.maxOrNull() ?: 0L
            val bestDetailSteps = maxOf(dedupedStepsByWorkout[w] ?: 0L, maxSingleDevSteps)
            val maxSingleDevCal = deviceCalByWorkout[w]?.values?.maxOrNull() ?: 0L
            val bestDetailCal = maxOf(dedupedCalByWorkout[w] ?: 0L, maxSingleDevCal)

            val overrideSteps = if (
                bestDetailSteps > (w.workoutSteps?.toLong() ?: 0L) &&
                bestDetailSteps in 1L..MAX_WORKOUT_STEPS.toLong()
            ) {
                bestDetailSteps.toInt()
            } else {
                null
            }
            val overrideCal = if (
                bestDetailCal > (w.workoutCaloriesCal ?: 0L) &&
                bestDetailCal in 1L..MAX_WORKOUT_CALORIES_CAL
            ) {
                bestDetailCal
            } else {
                null
            }
            if (overrideSteps != null || overrideCal != null) {
                workoutOverrides += WorkoutActivityOverride(
                    startMs = w.startMs,
                    endMs = wEnd,
                    steps = overrideSteps,
                    caloriesCal = overrideCal,
                    timezone = w.timezone,
                )
            }
            val effectiveCal = maxOf(w.workoutCaloriesCal ?: 0L, bestDetailCal)
            if (effectiveCal in 1L..MAX_WORKOUT_CALORIES_CAL) {
                activeWorkoutCalories += DailyBucket(
                    startMs = w.startMs,
                    endMs = wEnd,
                    steps = overrideSteps ?: w.workoutSteps ?: 0,
                    caloriesCal = effectiveCal,
                    distanceMeters = 0,
                    deviceUniqueId = "",
                    deviceType = "Watch",
                    timezone = w.timezone,
                )
            }
        }

        return DailyActivityPlan(
            stepsBuckets = stepsBuckets,
            calorieBuckets = calorieBuckets,
            distanceBuckets = distanceBuckets,
            obsoleteDailyClientIds = obsoleteDailyClientIds,
            obsoleteDailyDistanceClientIds = obsoleteDistanceClientIds,
            obsoleteWorkoutClientIds = obsoleteWorkoutClientIds,
            maxObservedTsMs = maxObservedTs,
            workoutOverrides = workoutOverrides,
            activeWorkoutCalories = activeWorkoutCalories,
        )
    }

    private fun compareStepsCandidate(a: RawDailyActivityRow, b: RawDailyActivityRow): Int {
        val posA = a.steps > 0
        val posB = b.steps > 0
        if (posA != posB) return if (posA) -1 else 1
        val rankA = deviceTypePriority(a.deviceType)
        val rankB = deviceTypePriority(b.deviceType)
        if (rankA != rankB) return rankA.compareTo(rankB)
        if (a.steps != b.steps) return b.steps.compareTo(a.steps)
        return a.deviceUniqueId.compareTo(b.deviceUniqueId)
    }

    private fun compareCaloriesCandidate(a: RawDailyActivityRow, b: RawDailyActivityRow): Int {
        val posA = a.caloriesCal > 0L
        val posB = b.caloriesCal > 0L
        if (posA != posB) return if (posA) -1 else 1
        val rankA = deviceTypePriority(a.deviceType)
        val rankB = deviceTypePriority(b.deviceType)
        if (rankA != rankB) return rankA.compareTo(rankB)
        if (a.caloriesCal != b.caloriesCal) return b.caloriesCal.compareTo(a.caloriesCal)
        return a.deviceUniqueId.compareTo(b.deviceUniqueId)
    }

    private fun compareDistanceCandidate(a: RawDailyActivityRow, b: RawDailyActivityRow): Int {
        val rankA = deviceTypePriority(a.deviceType)
        val rankB = deviceTypePriority(b.deviceType)
        if (rankA != rankB) return rankA.compareTo(rankB)
        if (a.distanceMeters != b.distanceMeters) return b.distanceMeters.compareTo(a.distanceMeters)
        return a.deviceUniqueId.compareTo(b.deviceUniqueId)
    }

    fun parseWorkoutLedger(raw: String?): LinkedHashMap<Long, Long> {
        val out = LinkedHashMap<Long, Long>()
        if (raw.isNullOrBlank()) return out
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val sep = trimmed.indexOf(':')
            if (sep <= 0 || sep >= trimmed.lastIndex) return@forEach
            val startMs = trimmed.substring(0, sep).toLongOrNull() ?: return@forEach
            val endMs = trimmed.substring(sep + 1).toLongOrNull() ?: return@forEach
            if (startMs > 0L && endMs > startMs) {
                out[startMs] = endMs
            }
        }
        return out
    }

    fun encodeWorkoutLedger(
        ledger: Map<Long, Long>,
        maxEntries: Int = MAX_WORKOUT_LEDGER_ENTRIES,
    ): String {
        val cap = maxEntries.coerceAtLeast(1)
        return ledger.entries
            .asSequence()
            .filter { (startMs, endMs) -> startMs > 0L && endMs > startMs }
            .sortedBy { it.key }
            .toList()
            .takeLast(cap)
            .joinToString("\n") { "${it.key}:${it.value}" }
    }

    fun findDisappearedWorkoutIds(
        ledger: Map<Long, Long>,
        queriedWorkouts: List<WorkoutInterval>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): Set<String> {
        if (ledger.isEmpty() || windowEndMs < windowStartMs) return emptySet()
        val activeStarts = queriedWorkouts.asSequence()
            .filter { !it.isAbnormalOrDeleted && it.startMs > 0L && it.endMs > it.startMs }
            .mapTo(HashSet()) { it.startMs }
        val disappeared = LinkedHashSet<String>()
        for ((startMs, endMs) in ledger) {
            if (startMs in windowStartMs..windowEndMs && endMs <= windowEndMs && startMs !in activeStarts) {
                disappeared += startMs.toString()
            }
        }
        return disappeared
    }

    fun applyWorkoutLedgerUpdates(
        ledger: Map<Long, Long>,
        queriedWorkouts: List<WorkoutInterval>,
        cleanedWorkoutIds: Set<String>,
        maxEntries: Int = MAX_WORKOUT_LEDGER_ENTRIES,
    ): LinkedHashMap<Long, Long> {
        val updated = LinkedHashMap<Long, Long>(ledger.size + queriedWorkouts.size)
        for ((startMs, endMs) in ledger) {
            if (startMs > 0L && endMs > startMs) {
                updated[startMs] = endMs
            }
        }
        for (id in cleanedWorkoutIds) {
            val startMs = id.trim().toLongOrNull() ?: continue
            updated.remove(startMs)
        }
        for (workout in queriedWorkouts) {
            if (!workout.isAbnormalOrDeleted && workout.startMs > 0L && workout.endMs > workout.startMs) {
                updated[workout.startMs] = workout.endMs
            }
        }
        val cap = maxEntries.coerceAtLeast(1)
        if (updated.size <= cap) return updated
        val bounded = LinkedHashMap<Long, Long>(cap)
        updated.entries
            .sortedBy { it.key }
            .takeLast(cap)
            .forEach { bounded[it.key] = it.value }
        return bounded
    }

    private fun deviceTypePriority(deviceType: String): Int = when {
        deviceType.equals("Watch", ignoreCase = true) -> 0
        deviceType.equals("Band", ignoreCase = true) -> 1
        isWearableDeviceType(deviceType) -> 2
        else -> 3
    }
}
