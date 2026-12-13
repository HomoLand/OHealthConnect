package io.github.homoland.ohealthconnect.hook.oppo

import android.health.connect.datatypes.Device
import android.health.connect.datatypes.Record
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.healthconnect.ExtractedScaleSample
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

/** Paginated reader and Health Connect Record mapper for OPPO Health `SportHealthDataAPI` tables. */
internal object OppoHealthDbReader {
    private const val PAGE_SIZE = 5000
    private const val TABLE_SPORT_DATA_DETAIL = 1001
    private const val TABLE_HEART_RATE = 1008
    private const val TABLE_SPO2 = 1014
    private const val TABLE_WEIGHT_BODY_FAT = 1021
    private const val TABLE_WRIST_TEMPERATURE = 1063
    private const val TABLE_WRIST_TEMPERATURE_STAT = 1064
    private const val TABLE_PHYSICAL_MENTAL_STATUS = 1073

    internal data class CollectedBatch(
        val records: List<Record>,
        val maxTimestampMs: Long?,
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
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_PHYSICAL_MENTAL_STATUS,
            startMs = startMs,
            endMs = endMs,
            maxPages = 10,
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seenTimestamps = HashSet<Long>()
        val records = mutableListOf<Record>()
        var maxTs: Long? = null
        for (item in raw) {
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
        return CollectedBatch(records, maxTs)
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
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_HEART_RATE,
            startMs = startMs,
            endMs = endMs,
            maxPages = 40,
            dataReadType = "one_day_or_one_data",
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val buckets = LinkedHashMap<Pair<String, Long>, MutableList<Pair<Long, Long>>>()
        var maxObservedRawTs: Long? = null
        var maxEmittedTs: Long? = null
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val bpm = (OppoReflect.read(item, "getHeartRateValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || bpm !in 25..250 || ts <= 0L) continue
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
        return CollectedBatch(records, maxObservedRawTs ?: maxEmittedTs)
    }

    fun collectSpo2Type4Records(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_SPO2,
            startMs = startMs,
            endMs = endMs,
            maxPages = 30,
            readHealthDataType = 4,
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seen = HashSet<Long>()
        val records = mutableListOf<Record>()
        var maxTs: Long? = null
        for (item in raw) {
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
        return CollectedBatch(records, maxTs)
    }

    fun collectDailyDistanceRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_SPORT_DATA_DETAIL,
            startMs = startMs,
            endMs = endMs,
            maxPages = 40,
            dataReadType = "one_day_or_one_data",
            tsExtractor = { (OppoReflect.read(it, "getStartTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val candidates = mutableListOf<DistanceCandidate>()
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val workout = (OppoReflect.read(item, "getWorkout") as? Number)?.toInt() ?: continue
            val distance = (OppoReflect.read(item, "getDistance") as? Number)?.toInt() ?: continue
            val startTs = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || workout != 0 || distance !in 1..100_000 || startTs <= 0L) continue
            val deviceType = OppoReflect.readString(item, "getDeviceType").orEmpty()
            if (!isWearableDistanceDeviceType(deviceType)) continue
            val devId = OppoReflect.readString(item, "getDeviceUniqueId").orEmpty()
            candidates += DistanceCandidate(
                startTs = startTs,
                distance = distance,
                deviceUniqueId = devId,
                deviceType = deviceType,
            )
        }
        val selected = selectDailyDistanceCandidates(candidates)
        var maxTs: Long? = null
        val records = selected.map { candidate ->
            if (maxTs == null || candidate.startTs > maxTs) maxTs = candidate.startTs
            val clientRecordId =
                "ohealthconnect-dist-${Integer.toHexString(candidate.deviceUniqueId.hashCode())}-${candidate.startTs}"
            PlatformHealthConnectApi34.distanceRecord(
                startMs = candidate.startTs,
                endMs = candidate.startTs + 60_000L,
                zoneOffsetSeconds = zoneOffsetSeconds(candidate.startTs),
                meters = candidate.distance.toDouble(),
                clientRecordId = clientRecordId,
            )
        }
        return CollectedBatch(records, maxTs)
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
        val raw1063 = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_WRIST_TEMPERATURE,
            startMs = query1063StartMs,
            endMs = endMs,
            maxPages = 10,
            tsExtractor = { (OppoReflect.read(it, "getStartTimestamp") as? Number)?.toLong() ?: 0L },
        )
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

    private inline fun queryPaginated(
        cl: ClassLoader,
        rawSsoid: String,
        tableId: Int,
        startMs: Long,
        endMs: Long,
        maxPages: Int,
        readHealthDataType: Int? = null,
        dataReadType: String? = null,
        tsExtractor: (Any) -> Long,
    ): List<Any> {
        val out = mutableListOf<Any>()
        var cursor = startMs
        for (page in 0 until maxPages) {
            if (cursor > endMs) break
            val batch = queryTable(
                cl = cl,
                rawSsoid = rawSsoid,
                tableId = tableId,
                startMs = cursor,
                endMs = endMs,
                count = PAGE_SIZE,
                readHealthDataType = readHealthDataType,
                dataReadType = dataReadType,
            )
            if (batch.isEmpty()) break
            out.addAll(batch)
            if (batch.size < PAGE_SIZE) break
            val lastTs = batch.maxOfOrNull(tsExtractor) ?: break
            if (lastTs < cursor) break
            cursor = lastTs + 1L
        }
        return out
    }

    private fun queryTable(
        cl: ClassLoader,
        rawSsoid: String,
        tableId: Int,
        startMs: Long,
        endMs: Long,
        count: Int = PAGE_SIZE,
        readHealthDataType: Int? = null,
        dataReadType: String? = null,
        weightUserTagId: String? = null,
    ): List<Any> = runCatching {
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
        if (dataReadType != null) {
            OppoReflect.call(option, "setDataReadType", dataReadType)
        }
        if (weightUserTagId != null) {
            OppoReflect.call(option, "setWeightUserTagId", weightUserTagId)
        }
        val api = cl.loadClass(OppoHostContract.SPORT_HEALTH_DATA_API).getMethod("getInstance").invoke(null)
            ?: return emptyList()
        val observable = OppoReflect.call(api, "readSportHealthData", option) ?: return emptyList()
        val bean = OppoReflect.call(observable, "blockingFirst") ?: return emptyList()
        val code = (OppoReflect.read(bean, "getErrorCode") as? Number)?.toInt() ?: -1
        if (code != 0) return emptyList()
        (OppoReflect.read(bean, "getObj") as? List<*>)?.filterNotNull().orEmpty()
    }.onFailure {
        BridgeLog.e("HC table $tableId query failed: ${it.javaClass.simpleName}")
    }.getOrDefault(emptyList())

    private fun zoneOffsetSeconds(timestampMs: Long): Int =
        ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(timestampMs)).totalSeconds
}
