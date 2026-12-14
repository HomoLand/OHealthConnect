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
    private const val MAX_DISTANCE_METERS_PER_MINUTE = 100_000
    const val MAX_WORKOUT_LEDGER_ENTRIES = 2000

    internal data class WorkoutInterval(
        val startMs: Long,
        val endMs: Long,
        val isAbnormalOrDeleted: Boolean = false,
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
    )

    fun parseAbnormalTrack(metaDataJson: String?): Int {
        val raw = metaDataJson?.trim().orEmpty()
        if (raw.isEmpty() || !raw.startsWith("{")) return 0
        return runCatching { JSONObject(raw).optInt("abnormalTrack", 0) }.getOrDefault(0)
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

        val bestRowByStart = LinkedHashMap<Long, RawDailyActivityRow>()
        val distIdsByStart = LinkedHashMap<Long, MutableSet<String>>()
        for (row in validRows) {
            if (isWearableDeviceType(row.deviceType) && row.distanceMeters in 1..MAX_DISTANCE_METERS_PER_MINUTE) {
                distIdsByStart.getOrPut(row.startMs) { LinkedHashSet() } +=
                    dailyDistanceClientId(row.deviceUniqueId, row.startMs)
            }
            val existing = bestRowByStart[row.startMs]
            if (existing == null || compareCandidate(row, existing) < 0) {
                bestRowByStart[row.startMs] = row
            }
        }

        val stepsBuckets = mutableListOf<DailyBucket>()
        val calorieBuckets = mutableListOf<DailyBucket>()
        val distanceBuckets = mutableListOf<DailyBucket>()
        val obsoleteDailyClientIds = LinkedHashSet<String>()
        val obsoleteDistanceClientIds = LinkedHashSet<String>()

        for ((startMs, row) in bestRowByStart.entries.sortedBy { it.key }) {
            val rawEndMs = if (row.endMs > startMs) row.endMs else startMs + MINUTE_MS
            val overlapsWorkout = row.workoutFlag != 0 ||
                activeWorkouts.any { w -> startMs < w.endMs && rawEndMs > w.startMs }

            if (overlapsWorkout) {
                val id = startMs.toString()
                if (id !in activeWorkoutStartIds) {
                    obsoleteDailyClientIds += id
                }
                distIdsByStart[startMs]?.let { obsoleteDistanceClientIds += it }
                continue
            }

            // Clamp an in-progress minute's endTime to nowMs so Health Connect accepts it immediately
            // without rejecting future end times; subsequent syncs upsert the completed 60s bucket.
            val effectiveEndMs = when {
                rawEndMs <= nowMs -> rawEndMs
                startMs < nowMs -> nowMs
                else -> continue
            }
            if (effectiveEndMs <= startMs) continue

            val bucket = DailyBucket(
                startMs = startMs,
                endMs = effectiveEndMs,
                steps = row.steps,
                caloriesCal = row.caloriesCal,
                distanceMeters = row.distanceMeters,
                deviceUniqueId = row.deviceUniqueId,
                deviceType = row.deviceType,
                timezone = row.timezone,
            )
            if (row.steps in 1..MAX_STEPS_PER_MINUTE) {
                stepsBuckets += bucket
            }
            if (row.caloriesCal in 1L..MAX_CALORIES_PER_MINUTE) {
                calorieBuckets += bucket
            }
            if (isWearableDeviceType(row.deviceType) && row.distanceMeters in 1..MAX_DISTANCE_METERS_PER_MINUTE) {
                distanceBuckets += bucket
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
        )
    }

    private fun compareCandidate(a: RawDailyActivityRow, b: RawDailyActivityRow): Int {
        val rankA = deviceTypePriority(a.deviceType)
        val rankB = deviceTypePriority(b.deviceType)
        if (rankA != rankB) return rankA.compareTo(rankB)
        if (a.steps != b.steps) return b.steps.compareTo(a.steps)
        if (a.caloriesCal != b.caloriesCal) return b.caloriesCal.compareTo(a.caloriesCal)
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
