package io.github.homoland.ohealthconnect.hook.oppo

import android.health.connect.datatypes.Device
import android.health.connect.datatypes.Record
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.healthconnect.DailyActivityDeduplicator
import io.github.homoland.ohealthconnect.healthconnect.ExtractedScaleSample
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectSleepBuilder
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectSyncPolicy
import io.github.homoland.ohealthconnect.healthconnect.PlatformHealthConnectApi34
import io.github.homoland.ohealthconnect.healthconnect.ScaleBodyCompositionExtractor
import io.github.homoland.ohealthconnect.healthconnect.WristTempDailyStat
import io.github.homoland.ohealthconnect.healthconnect.WristTempGroupedResult
import io.github.homoland.ohealthconnect.healthconnect.WristTempPoint
import io.github.homoland.ohealthconnect.healthconnect.WristTempSession
import io.github.homoland.ohealthconnect.healthconnect.WristTempSessionGrouper
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Paginated reader and Health Connect Record mapper for OPPO Health `SportHealthDataAPI` tables. */
internal object OppoHealthDbReader {
    private const val PAGE_SIZE = 5000
    private const val HR_CHUNK_MS = 2L * HealthConnectSyncPolicy.DAY_MS
    private const val DAILY_ACTIVITY_BOUNDARY_OVERLAP_MS = 60_000L
    private const val EMPTY_RESULT_ERROR_CODE = 101005
    private const val TABLE_SPORT_DATA_DETAIL = 1001
    private const val TABLE_ONE_TIME_SPORT = 1004
    private const val TABLE_HEART_RATE = 1008
    private const val TABLE_SLEEP = 1010
    private const val TABLE_SPO2 = 1014
    private const val TABLE_WEIGHT_BODY_FAT = 1021
    private const val TABLE_WRIST_TEMPERATURE = 1063
    private const val TABLE_WRIST_TEMPERATURE_STAT = 1064
    private const val TABLE_PHYSICAL_MENTAL_STATUS = 1073

    internal data class CollectedBatch(
        val records: List<Record>,
        val maxTimestampMs: Long?,
        val truncated: Boolean = false,
        val completedUpToMs: Long? = null,
    )

    internal data class PaginatedResult<T>(
        val rows: List<T>,
        val truncated: Boolean,
        val completedUpToMs: Long?,
    )

    internal data class WorkoutIntervalsResult(
        val intervals: List<DailyActivityDeduplicator.WorkoutInterval>,
        val querySucceeded: Boolean,
    )

    internal data class DistanceCandidate(
        val startTs: Long,
        val distance: Int,
        val deviceUniqueId: String,
        val deviceType: String,
    )

    internal fun isWearableDistanceDeviceType(deviceType: String?): Boolean {
        val clean = deviceType?.trim().orEmpty()
        return clean.isNotEmpty() &&
            !clean.equals("Phone", ignoreCase = true) &&
            !clean.equals("mobile", ignoreCase = true)
    }

    internal fun selectDailyDistanceCandidates(candidates: List<DistanceCandidate>): List<DistanceCandidate> {
        val bestByTs = LinkedHashMap<Long, DistanceCandidate>()
        for (candidate in candidates) {
            if (!isWearableDistanceDeviceType(candidate.deviceType)) continue
            val existing = bestByTs[candidate.startTs]
            if (existing == null || compareDistanceCandidate(candidate, existing) < 0) {
                bestByTs[candidate.startTs] = candidate
            }
        }
        return bestByTs.values.sortedBy { it.startTs }
    }

    private fun compareDistanceCandidate(a: DistanceCandidate, b: DistanceCandidate): Int {
        val rankA = deviceTypePriority(a.deviceType)
        val rankB = deviceTypePriority(b.deviceType)
        if (rankA != rankB) return rankA.compareTo(rankB)
        if (a.distance != b.distance) return b.distance.compareTo(a.distance)
        return a.deviceUniqueId.compareTo(b.deviceUniqueId)
    }

    private fun deviceTypePriority(deviceType: String): Int = when {
        deviceType.equals("Watch", ignoreCase = true) -> 0
        deviceType.equals("Band", ignoreCase = true) -> 1
        else -> 2
    }

    internal fun computeWristTempQueryBounds(
        rawTempStartMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Triple<Long, Long, LocalDate?> {
        if (rawTempStartMs <= 0L) return Triple(0L, 0L, null)
        val noonMs = HealthConnectSyncPolicy.snapToLocalNoon(rawTempStartMs, zoneId)
        val noonDate = Instant.ofEpochMilli(noonMs).atZone(zoneId).toLocalDate()
        val query1063StartMs = noonDate.minusDays(1)
            .atTime(12, 0)
            .atZone(zoneId)
            .toInstant()
            .toEpochMilli()
            .coerceAtLeast(0L)
        val minStatDate = Instant.ofEpochMilli(rawTempStartMs).atZone(zoneId).toLocalDate()
        return Triple(query1063StartMs, noonMs, minStatDate)
    }

    fun collectHrvRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val queryResult = queryChunkedPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_PHYSICAL_MENTAL_STATUS,
            startMs = startMs,
            endMs = endMs,
            maxPagesPerChunk = 10,
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seenTimestamps = HashSet<Long>()
        val records = mutableListOf<Record>()
        var maxTs: Long? = null
        for (item in queryResult.rows) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val value = (OppoReflect.read(item, "getValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || value !in 1..200 || ts <= 0L) continue
            if (!seenTimestamps.add(ts)) continue
            if (maxTs == null || ts > maxTs) maxTs = ts
            val model = OppoReflect.readString(item, "getClientModel") ?: "OPPO Watch"
            records += PlatformHealthConnectApi34.hrvRecord(
                timestampMs = ts,
                zoneOffsetSeconds = zoneOffsetSeconds(ts),
                rmssdMs = value.toDouble(),
                deviceModel = model,
            )
        }
        val effectiveMaxTs = if (queryResult.truncated) queryResult.completedUpToMs else maxTs
        return CollectedBatch(
            records = records,
            maxTimestampMs = effectiveMaxTs,
            truncated = queryResult.truncated,
            completedUpToMs = queryResult.completedUpToMs,
        )
    }

    fun collectScaleSamples(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): List<ExtractedScaleSample> {
        // count = 0 with non-empty weightUserTagId queries DBWeightBodyFatTable directly in [startMs, endMs].
        val raw = queryTable(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_WEIGHT_BODY_FAT,
            startMs = startMs,
            endMs = endMs,
            count = 0,
            weightUserTagId = rawSsoid,
        )
        val byTimestamp = LinkedHashMap<Long, ExtractedScaleSample>()
        for (item in raw) {
            val sample = extractScaleSample(item) ?: continue
            if (sample.timestampMs in startMs..endMs) {
                byTimestamp[sample.timestampMs] = sample
            }
        }
        return byTimestamp.values.sortedBy { it.timestampMs }
    }

    fun collectHighResHeartRateRecords(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): CollectedBatch {
        val queryResult = queryChunkedPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_HEART_RATE,
            startMs = startMs,
            endMs = endMs,
            maxPagesPerChunk = 40,
            chunkMs = HR_CHUNK_MS,
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val buckets = LinkedHashMap<Pair<String, Long>, MutableList<Pair<Long, Long>>>()
        var maxObservedRawTs: Long? = null
        var maxEmittedTs: Long? = null
        for (item in queryResult.rows) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val hrType = (OppoReflect.read(item, "getHeartRateType") as? Number)?.toInt() ?: 0
            val bpm = (OppoReflect.read(item, "getHeartRateValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || hrType == 1 || hrType == 4 || hrType == 5 || bpm !in 25..250 || ts <= 0L) continue
            if (maxObservedRawTs == null || ts > maxObservedRawTs) maxObservedRawTs = ts
            val devId = OppoReflect.readString(item, "getDeviceUniqueId").orEmpty()
            val minuteKey = ts / 60_000L
            buckets.getOrPut(devId to minuteKey) { mutableListOf() } += (ts to bpm.toLong())
        }
        val records = mutableListOf<Record>()
        for ((key, rawSamples) in buckets) {
            val sorted = rawSamples.sortedBy { it.first }.distinctBy { it.first }
            if (sorted.size <= 4) continue
            val (devId, minuteKey) = key
            val bucketStartMs = minuteKey * 60_000L
            val minTs = sorted.first().first
            val maxSampleTs = sorted.last().first
            if (maxEmittedTs == null || maxSampleTs > maxEmittedTs) maxEmittedTs = maxSampleTs
            val bucketEndMs = if (maxSampleTs > minTs) maxSampleTs else minTs + 1000L
            val clientRecordId = "hr-${Integer.toHexString(devId.hashCode())}-$bucketStartMs"
            records += PlatformHealthConnectApi34.heartRateRecord(
                startMs = minTs,
                endMs = bucketEndMs,
                zoneOffsetSeconds = zoneOffsetSeconds(bucketStartMs),
                samples = sorted,
                clientRecordId = clientRecordId,
                clientRecordVersion = maxSampleTs + 1L,
                deviceType = Device.DEVICE_TYPE_WATCH,
                deviceModel = null,
            )
        }
        val effectiveMaxTs = if (queryResult.truncated) {
            queryResult.completedUpToMs
        } else {
            maxObservedRawTs ?: maxEmittedTs
        }
        return CollectedBatch(
            records = records,
            maxTimestampMs = effectiveMaxTs,
            truncated = queryResult.truncated,
            completedUpToMs = queryResult.completedUpToMs,
        )
    }

    fun collectSpo2Type4Records(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val queryResult = queryChunkedPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_SPO2,
            startMs = startMs,
            endMs = endMs,
            maxPagesPerChunk = 30,
            readHealthDataType = 4,
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seen = HashSet<Long>()
        val records = mutableListOf<Record>()
        var maxTs: Long? = null
        for (item in queryResult.rows) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val spo2 = (OppoReflect.read(item, "getBloodOxygenSaturationValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || spo2 !in 50..100 || ts <= 0L) continue
            if (!seen.add(ts)) continue
            if (maxTs == null || ts > maxTs) maxTs = ts
            records += PlatformHealthConnectApi34.spo2Record(
                timestampMs = ts,
                zoneOffsetSeconds = zoneOffsetSeconds(ts),
                spo2Pct = spo2.toDouble(),
                deviceModel = "OPPO Watch",
            )
        }
        val effectiveMaxTs = if (queryResult.truncated) queryResult.completedUpToMs else maxTs
        return CollectedBatch(
            records = records,
            maxTimestampMs = effectiveMaxTs,
            truncated = queryResult.truncated,
            completedUpToMs = queryResult.completedUpToMs,
        )
    }

    fun collectSleepRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val queryStart = (startMs - HealthConnectSyncPolicy.DAY_MS).coerceAtLeast(0L)
        val rawRowsByKey = LinkedHashMap<String, HealthConnectSleepBuilder.RawSleepRow>()
        for ((chunkStart, chunkEnd) in HealthConnectSyncPolicy.chunkRange(queryStart, endMs)) {
            val chunkQueryStart = (chunkStart - HealthConnectSyncPolicy.DAY_MS).coerceAtLeast(queryStart)
            val raw = queryTable(
                cl = cl,
                rawSsoid = rawSsoid,
                tableId = TABLE_SLEEP,
                startMs = chunkQueryStart,
                endMs = chunkEnd,
                count = 0,
            )
            for (item in raw) {
                val devId = OppoReflect.readString(item, "getDeviceUniqueId") ?: continue
                val sleepType = (OppoReflect.read(item, "getSleepType") as? Number)?.toInt() ?: 0
                val sleepState = (OppoReflect.read(item, "getSleepState") as? Number)?.toInt() ?: continue
                val startTs = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: continue
                val endTs = (OppoReflect.read(item, "getEndTimestamp") as? Number)?.toLong() ?: startTs
                val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: 0
                val key = "$devId#$sleepType#$startTs"
                val candidate = HealthConnectSleepBuilder.RawSleepRow(
                    deviceUniqueId = devId,
                    sleepType = sleepType,
                    sleepState = sleepState,
                    startTimestampMs = startTs,
                    endTimestampMs = endTs,
                    display = display,
                )
                val existing = rawRowsByKey[key]
                if (existing == null || candidate.endTimestampMs > existing.endTimestampMs) {
                    rawRowsByKey[key] = candidate
                }
            }
        }
        val built = HealthConnectSleepBuilder.buildSessions(rawRowsByKey.values.toList(), nowMs = endMs)
            .filter { it.endMs >= startMs }
        var maxEndTs: Long? = null
        val records = built.map { session ->
            if (maxEndTs == null || session.endMs > maxEndTs) {
                maxEndTs = session.endMs
            }
            val (startOffsetSec, endOffsetSec) = sleepSessionZoneOffsets(session.startMs, session.endMs)
            PlatformHealthConnectApi34.sleepSessionRecord(
                session = session,
                startZoneOffsetSeconds = startOffsetSec,
                endZoneOffsetSeconds = endOffsetSec,
            )
        }
        return CollectedBatch(records, maxEndTs)
    }

    fun collectWorkoutIntervalsWithStatus(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): WorkoutIntervalsResult {
        val seen = LinkedHashMap<Pair<Long, Long>, DailyActivityDeduplicator.WorkoutInterval>()
        var allChunksSucceeded = true
        for ((chunkStart, chunkEnd) in HealthConnectSyncPolicy.chunkRange(startMs, endMs)) {
            val (raw, ok) = queryTableWithStatus(
                cl = cl,
                rawSsoid = rawSsoid,
                tableId = TABLE_ONE_TIME_SPORT,
                startMs = chunkStart,
                endMs = chunkEnd,
                count = 0,
            )
            if (!ok) {
                allChunksSucceeded = false
            }
            for (item in raw) {
                val s = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: continue
                val e = (OppoReflect.read(item, "getEndTimestamp") as? Number)?.toLong() ?: continue
                if (s <= 0L || e <= s) continue
                val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: 1
                val meta = OppoReflect.readString(item, "getMetaData")
                val abnormal = display == 2 || DailyActivityDeduplicator.parseAbnormalTrack(meta) != 0
                val (workoutSteps, workoutCaloriesCal) = DailyActivityDeduplicator.parseWorkoutStats(meta)
                val timezone = OppoReflect.readString(item, "getTimezone")
                val key = s to e
                val existing = seen[key]
                // If an active non-abnormal track shares the exact [s, e], keep the active status.
                if (existing == null || (existing.isAbnormalOrDeleted && !abnormal)) {
                    seen[key] = DailyActivityDeduplicator.WorkoutInterval(
                        startMs = s,
                        endMs = e,
                        isAbnormalOrDeleted = abnormal,
                        workoutSteps = workoutSteps,
                        workoutCaloriesCal = workoutCaloriesCal,
                        timezone = timezone,
                    )
                }
            }
        }
        return WorkoutIntervalsResult(
            intervals = seen.values.sortedBy { it.startMs },
            querySucceeded = allChunksSucceeded,
        )
    }

    fun collectWorkoutIntervals(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): List<DailyActivityDeduplicator.WorkoutInterval> =
        collectWorkoutIntervalsWithStatus(cl, rawSsoid, startMs, endMs).intervals

    internal fun dailyActivityChunkRanges(
        startMs: Long,
        endMs: Long,
        chunkMs: Long = 7L * HealthConnectSyncPolicy.DAY_MS,
        boundaryOverlapMs: Long = DAILY_ACTIVITY_BOUNDARY_OVERLAP_MS,
    ): List<Pair<Long, Long>> =
        HealthConnectSyncPolicy.chunkRange(startMs = startMs, endMs = endMs, chunkMs = chunkMs)
            .map { (chunkStart, chunkEnd) ->
                val overlappedEnd = if (chunkEnd <= Long.MAX_VALUE - boundaryOverlapMs) {
                    chunkEnd + boundaryOverlapMs
                } else {
                    Long.MAX_VALUE
                }
                chunkStart to overlappedEnd
            }

    internal fun deduplicateDailyActivityRows(
        rows: List<DailyActivityDeduplicator.RawDailyActivityRow>,
    ): List<DailyActivityDeduplicator.RawDailyActivityRow> {
        if (rows.size <= 1) return rows
        val byKey = LinkedHashMap<Triple<String, Long, Long>, DailyActivityDeduplicator.RawDailyActivityRow>(rows.size)
        for (row in rows) {
            val key = Triple(row.deviceUniqueId, row.startMs, row.endMs)
            val existing = byKey[key]
            val replace = existing == null ||
                (row.display == 1 && existing.display != 1) ||
                (row.display == existing.display && (
                    row.steps > existing.steps ||
                        row.caloriesCal > existing.caloriesCal ||
                        row.distanceMeters > existing.distanceMeters
                    ))
            if (replace) {
                byKey[key] = row
            }
        }
        return byKey.values.toList()
    }

    fun collectDailyActivityPlan(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
        workouts: List<DailyActivityDeduplicator.WorkoutInterval>,
        disappearedWorkoutClientIds: Set<String> = emptySet(),
    ): DailyActivityDeduplicator.DailyActivityPlan {
        val raw = mutableListOf<Any>()
        for ((chunkStart, chunkEnd) in dailyActivityChunkRanges(startMs = startMs, endMs = endMs)) {
            raw.addAll(
                queryTable(
                    cl = cl,
                    rawSsoid = rawSsoid,
                    tableId = TABLE_SPORT_DATA_DETAIL,
                    startMs = chunkStart,
                    endMs = chunkEnd,
                    count = 0,
                ),
            )
        }
        val rows = deduplicateDailyActivityRows(
            raw.mapNotNull { item ->
                val startTs = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: return@mapNotNull null
                val endTs = (OppoReflect.read(item, "getEndTimestamp") as? Number)?.toLong() ?: startTs
                val steps = (OppoReflect.read(item, "getSteps") as? Number)?.toInt() ?: 0
                val calories = (OppoReflect.read(item, "getCalories") as? Number)?.toLong() ?: 0L
                val distance = (OppoReflect.read(item, "getDistance") as? Number)?.toInt() ?: 0
                val workoutFlag = (OppoReflect.read(item, "getWorkout") as? Number)?.toInt() ?: 0
                val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: 0
                val devId = OppoReflect.readString(item, "getDeviceUniqueId").orEmpty()
                val devType = OppoReflect.readString(item, "getDeviceType").orEmpty()
                val timezone = OppoReflect.readString(item, "getTimezone")
                DailyActivityDeduplicator.RawDailyActivityRow(
                    startMs = startTs,
                    endMs = endTs,
                    steps = steps,
                    caloriesCal = calories,
                    distanceMeters = distance,
                    workoutFlag = workoutFlag,
                    display = display,
                    deviceUniqueId = devId,
                    deviceType = devType,
                    timezone = timezone,
                )
            },
        )
        val plan = DailyActivityDeduplicator.plan(
            rows = rows,
            workouts = workouts,
            nowMs = endMs,
            disappearedWorkoutClientIds = disappearedWorkoutClientIds,
        )
        BridgeLog.i(
            "HC dailyPlan rawRows=${rows.size} workouts=${workouts.size} steps=${plan.stepsBuckets.size} cal=${plan.calorieBuckets.size} dist=${plan.distanceBuckets.size} obsoleteDaily=${plan.obsoleteDailyClientIds.size} obsoleteWorkout=${plan.obsoleteWorkoutClientIds.size}",
        )
        return plan
    }

    fun buildDailyStepsAndCaloriesRecords(
        plan: DailyActivityDeduplicator.DailyActivityPlan,
        minStartMs: Long,
        allowSteps: Boolean,
        allowCalories: Boolean,
        versionStampMs: Long = System.currentTimeMillis(),
    ): List<Record> {
        val records = mutableListOf<Record>()
        if (allowSteps) {
            for (bucket in plan.stepsBuckets) {
                if (bucket.startMs < minStartMs) continue
                records += PlatformHealthConnectApi34.stepsRecord(
                    startMs = bucket.startMs,
                    endMs = bucket.endMs,
                    zoneOffsetSeconds = resolveZoneOffsetSeconds(bucket.timezone, bucket.endMs),
                    steps = bucket.steps.toLong(),
                    clientRecordId = bucket.startMs.toString(),
                    version = versionStampMs,
                )
            }
        }
        if (allowCalories) {
            for (bucket in plan.calorieBuckets) {
                if (bucket.startMs < minStartMs) continue
                records += PlatformHealthConnectApi34.totalCaloriesBurnedRecord(
                    startMs = bucket.startMs,
                    endMs = bucket.endMs,
                    zoneOffsetSeconds = resolveZoneOffsetSeconds(bucket.timezone, bucket.endMs),
                    caloriesSmallCal = bucket.caloriesCal.toDouble(),
                    clientRecordId = bucket.startMs.toString(),
                    version = versionStampMs,
                )
            }
        }
        for (override in plan.workoutOverrides) {
            if (override.endMs < minStartMs || override.endMs <= override.startMs) continue
            val zoneOffsetSec = resolveZoneOffsetSeconds(override.timezone, override.endMs)
            val cid = override.startMs.toString()
            if (allowSteps && override.steps != null) {
                records += PlatformHealthConnectApi34.stepsRecord(
                    startMs = override.startMs,
                    endMs = override.endMs,
                    zoneOffsetSeconds = zoneOffsetSec,
                    steps = override.steps.toLong(),
                    clientRecordId = cid,
                    version = versionStampMs,
                )
            }
            if (allowCalories && override.caloriesCal != null) {
                records += PlatformHealthConnectApi34.totalCaloriesBurnedRecord(
                    startMs = override.startMs,
                    endMs = override.endMs,
                    zoneOffsetSeconds = zoneOffsetSec,
                    caloriesSmallCal = override.caloriesCal.toDouble(),
                    clientRecordId = cid,
                    version = versionStampMs,
                )
            }
        }
        return records
    }

    fun buildDailyDistanceRecords(
        plan: DailyActivityDeduplicator.DailyActivityPlan,
        minStartMs: Long,
    ): CollectedBatch {
        var maxTs: Long? = null
        val records = plan.distanceBuckets
            .filter { it.startMs >= minStartMs }
            .map { bucket ->
                if (maxTs == null || bucket.startMs > maxTs) maxTs = bucket.startMs
                PlatformHealthConnectApi34.distanceRecord(
                    startMs = bucket.startMs,
                    endMs = bucket.endMs,
                    zoneOffsetSeconds = resolveZoneOffsetSeconds(bucket.timezone, bucket.endMs),
                    meters = bucket.distanceMeters.toDouble(),
                    clientRecordId = DailyActivityDeduplicator.dailyDistanceClientId(bucket.deviceUniqueId, bucket.startMs),
                )
            }
        return CollectedBatch(records, maxTs ?: plan.maxObservedTsMs)
    }

    fun collectDailyDistanceRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val workouts = collectWorkoutIntervals(cl, rawSsoid, (startMs - 12L * 60 * 60 * 1000L).coerceAtLeast(0L), endMs)
        val plan = collectDailyActivityPlan(cl, rawSsoid, startMs, endMs, workouts)
        return buildDailyDistanceRecords(plan, startMs)
    }

    fun collectWristTempSessions(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): List<WristTempSession> = collectWristTempResult(cl, rawSsoid, startMs, endMs).sessions

    fun collectWristTempResult(
        cl: ClassLoader,
        rawSsoid: String,
        rawStartMs: Long,
        endMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): WristTempGroupedResult {
        val (query1063StartMs, query1064StartMs, minStatDate) = computeWristTempQueryBounds(rawStartMs, zoneId)
        val raw1063 = queryChunkedPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_WRIST_TEMPERATURE,
            startMs = query1063StartMs,
            endMs = endMs,
            maxPagesPerChunk = 10,
            tsExtractor = { (OppoReflect.read(it, "getStartTimestamp") as? Number)?.toLong() ?: 0L },
        ).rows
        val raw1064 = queryTable(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_WRIST_TEMPERATURE_STAT,
            startMs = query1064StartMs,
            endMs = endMs,
            count = 0,
        )

        val points = raw1063.mapNotNull { item ->
            val ts = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: return@mapNotNull null
            val value = (OppoReflect.read(item, "getValue") as? Number)?.toInt() ?: return@mapNotNull null
            val baseLine = (OppoReflect.read(item, "getBaseLine") as? Number)?.toInt() ?: return@mapNotNull null
            val confidence = (OppoReflect.read(item, "getConfidence") as? Number)?.toInt() ?: 1
            val model = OppoReflect.readString(item, "getClientModel")
            WristTempPoint(
                timestampMs = ts,
                valueCentiC = value,
                baseLineCentiC = baseLine,
                deviceModel = model,
                confidence = confidence,
            )
        }
        val dailyStats = raw1064.mapNotNull { item ->
            val date = (OppoReflect.read(item, "getDate") as? Number)?.toInt() ?: return@mapNotNull null
            val value = (OppoReflect.read(item, "getWristTemperature") as? Number)?.toInt() ?: return@mapNotNull null
            val baseLine = (OppoReflect.read(item, "getDayBaseLineWristTemperature") as? Number)?.toInt()
                ?: return@mapNotNull null
            val confidence = (OppoReflect.read(item, "getConfidence") as? Number)?.toInt() ?: 0
            val model = OppoReflect.readString(item, "getClientModel")
            WristTempDailyStat(
                dateYyyyMmDd = date,
                valueCentiC = value,
                baselineCentiC = baseLine,
                confidence = confidence,
                deviceModel = model,
            )
        }
        val grouped = WristTempSessionGrouper.groupWithStatsDetailed(
            points = points,
            dailyStats = dailyStats,
            zoneId = zoneId,
            nowMs = endMs,
            minStatDate = minStatDate,
        )
        val sample1063 = raw1063.firstOrNull()?.let { item ->
            val v = (OppoReflect.read(item, "getValue") as? Number)?.toInt()
            val b = (OppoReflect.read(item, "getBaseLine") as? Number)?.toInt()
            val c = (OppoReflect.read(item, "getConfidence") as? Number)?.toInt()
            "(v=$v,b=$b,c=$c)"
        } ?: "none"
        val sample1064 = raw1064.firstOrNull()?.let { item ->
            val d = (OppoReflect.read(item, "getDate") as? Number)?.toInt()
            val v = (OppoReflect.read(item, "getWristTemperature") as? Number)?.toInt()
            val b = (OppoReflect.read(item, "getDayBaseLineWristTemperature") as? Number)?.toInt()
            val c = (OppoReflect.read(item, "getConfidence") as? Number)?.toInt()
            "(d=$d,v=$v,b=$b,c=$c)"
        } ?: "none"
        BridgeLog.i(
            "HC wristTemp raw1063=${raw1063.size} sample1063=$sample1063 " +
                "raw1064=${raw1064.size} sample1064=$sample1064 sessions=${grouped.sessions.size} " +
                "superseded=${grouped.supersededStatClientIds.size}",
        )
        return grouped
    }

    fun extractScaleSample(weightBodyFat: Any): ExtractedScaleSample? {
        val ts = (OppoReflect.read(weightBodyFat, "getMeasurementTime") as? Number)?.toLong() ?: return null
        if (ts <= 0L) return null
        val weightRaw = OppoReflect.readString(weightBodyFat, "getWeight")
        val bodyFatRate = (OppoReflect.read(weightBodyFat, "getBodyFatRate") as? Number)?.toInt()
        val heartRateRaw = OppoReflect.readString(weightBodyFat, "getHeartRate")
        val detailJson = OppoReflect.readString(weightBodyFat, "getBodyCompositionDetail")
        val deviceName = OppoReflect.readString(weightBodyFat, "getDeviceName")
        return ScaleBodyCompositionExtractor.extract(
            measurementTimeMs = ts,
            weightRaw = weightRaw,
            bodyFatRateHundredths = bodyFatRate,
            heartRateRaw = heartRateRaw,
            bodyCompositionDetailJson = detailJson,
            deviceModel = deviceName,
            zoneOffsetSeconds = zoneOffsetSeconds(ts),
        )
    }

    internal fun <T> paginateChunks(
        startMs: Long,
        endMs: Long,
        chunkMs: Long = HealthConnectSyncPolicy.MAX_QUERY_CHUNK_MS,
        pageSize: Int = PAGE_SIZE,
        maxPagesPerChunk: Int,
        tsExtractor: (T) -> Long,
        fetchPage: (queryStartMs: Long, queryEndMs: Long) -> List<T>,
    ): PaginatedResult<T> {
        val chunks = HealthConnectSyncPolicy.chunkRange(startMs, endMs, chunkMs)
        if (chunks.isEmpty()) return PaginatedResult(emptyList(), truncated = false, completedUpToMs = null)
        val out = mutableListOf<T>()
        var completedUpToMs: Long? = null
        for ((chunkStart, chunkEnd) in chunks) {
            var cursor = chunkStart
            var chunkCompleted = false
            for (page in 0 until maxPagesPerChunk) {
                if (cursor > chunkEnd) {
                    chunkCompleted = true
                    break
                }
                val batch = fetchPage(cursor, chunkEnd)
                if (batch.isEmpty()) {
                    chunkCompleted = true
                    break
                }
                out.addAll(batch)
                if (batch.size < pageSize) {
                    chunkCompleted = true
                    break
                }
                val lastTs = batch.maxOfOrNull(tsExtractor)
                if (lastTs == null || lastTs < cursor) {
                    break
                }
                completedUpToMs = lastTs
                cursor = lastTs + 1L
                if (cursor > chunkEnd) {
                    chunkCompleted = true
                    break
                }
            }
            if (!chunkCompleted) {
                return PaginatedResult(
                    rows = out,
                    truncated = true,
                    completedUpToMs = completedUpToMs,
                )
            }
            completedUpToMs = chunkEnd
        }
        return PaginatedResult(
            rows = out,
            truncated = false,
            completedUpToMs = completedUpToMs,
        )
    }

    private fun queryChunkedPaginated(
        cl: ClassLoader,
        rawSsoid: String,
        tableId: Int,
        startMs: Long,
        endMs: Long,
        maxPagesPerChunk: Int,
        chunkMs: Long = HealthConnectSyncPolicy.MAX_QUERY_CHUNK_MS,
        readHealthDataType: Int? = null,
        tsExtractor: (Any) -> Long,
    ): PaginatedResult<Any> {
        val result = paginateChunks(
            startMs = startMs,
            endMs = endMs,
            chunkMs = chunkMs,
            pageSize = PAGE_SIZE,
            maxPagesPerChunk = maxPagesPerChunk,
            tsExtractor = tsExtractor,
        ) { queryStartMs, queryEndMs ->
            queryTable(
                cl = cl,
                rawSsoid = rawSsoid,
                tableId = tableId,
                startMs = queryStartMs,
                endMs = queryEndMs,
                count = PAGE_SIZE,
                readHealthDataType = readHealthDataType,
            )
        }
        if (result.truncated) {
            BridgeLog.i(
                "HC table $tableId hit maxPagesPerChunk=$maxPagesPerChunk; stopped early at completedUpToMs=${result.completedUpToMs}",
            )
        }
        return result
    }

    private fun queryTable(
        cl: ClassLoader,
        rawSsoid: String,
        tableId: Int,
        startMs: Long,
        endMs: Long,
        count: Int = PAGE_SIZE,
        readHealthDataType: Int? = null,
        weightUserTagId: String? = null,
    ): List<Any> = queryTableWithStatus(
        cl = cl,
        rawSsoid = rawSsoid,
        tableId = tableId,
        startMs = startMs,
        endMs = endMs,
        count = count,
        readHealthDataType = readHealthDataType,
        weightUserTagId = weightUserTagId,
    ).first

    private fun queryTableWithStatus(
        cl: ClassLoader,
        rawSsoid: String,
        tableId: Int,
        startMs: Long,
        endMs: Long,
        count: Int = PAGE_SIZE,
        readHealthDataType: Int? = null,
        weightUserTagId: String? = null,
    ): Pair<List<Any>, Boolean> = runCatching {
        val option = cl.loadClass(OppoHostContract.DATA_READ_OPTION).getDeclaredConstructor().newInstance()
        OppoReflect.call(option, "setSsoid", rawSsoid)
        OppoReflect.call(option, "setStartTime", startMs)
        OppoReflect.call(option, "setEndTime", endMs)
        OppoReflect.call(option, "setDataTable", tableId)
        OppoReflect.call(option, "setSortOrder", 0)
        OppoReflect.call(option, "setCount", count)
        if (readHealthDataType != null) {
            OppoReflect.call(option, "setReadHealthDataType", readHealthDataType)
        }
        if (weightUserTagId != null) {
            OppoReflect.call(option, "setWeightUserTagId", weightUserTagId)
        }
        val api = cl.loadClass(OppoHostContract.SPORT_HEALTH_DATA_API).getMethod("getInstance").invoke(null)
            ?: return emptyList<Any>() to false
        val observable = OppoReflect.call(api, "readSportHealthData", option)
            ?: return emptyList<Any>() to false
        val bean = OppoReflect.call(observable, "blockingFirst")
            ?: return emptyList<Any>() to false
        val code = (OppoReflect.read(bean, "getErrorCode") as? Number)?.toInt() ?: -1
        if (code != 0) {
            BridgeLog.i("HC table $tableId returned errorCode=$code")
            return emptyList<Any>() to (code == EMPTY_RESULT_ERROR_CODE)
        }
        val rows = (OppoReflect.read(bean, "getObj") as? List<*>)?.filterNotNull().orEmpty()
        rows to true
    }.onFailure {
        BridgeLog.e("HC table $tableId query failed: ${it.javaClass.simpleName}")
    }.getOrDefault(emptyList<Any>() to false)

    internal fun sleepSessionZoneOffsets(
        startMs: Long,
        endMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Pair<Int, Int> =
        zoneOffsetSeconds(startMs, zoneId) to zoneOffsetSeconds(endMs, zoneId)

    private fun zoneOffsetSeconds(timestampMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): Int =
        zoneId.rules.getOffset(Instant.ofEpochMilli(timestampMs)).totalSeconds

    internal fun resolveZoneOffsetSeconds(timezone: String?, timestampMs: Long): Int {
        val clean = timezone?.trim().orEmpty()
        if (clean.isEmpty()) return zoneOffsetSeconds(timestampMs)
        return runCatching {
            if (clean.startsWith("+") || clean.startsWith("-")) {
                ZoneOffset.of(clean).totalSeconds
            } else {
                ZoneId.of(clean).rules.getOffset(Instant.ofEpochMilli(timestampMs)).totalSeconds
            }
        }.getOrElse { zoneOffsetSeconds(timestampMs) }
    }
}
