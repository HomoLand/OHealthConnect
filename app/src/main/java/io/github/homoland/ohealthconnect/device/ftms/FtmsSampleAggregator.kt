package io.github.homoland.ohealthconnect.device.ftms

import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

data class AggregatedRunSnapshot(
    val totalDistanceMeters: Int,
    val speedKmhX100: Int,
    val stepCount: Int,
    val totalEnergyKcal: Int,
    val heartRateBpm: Int,
    val elapsedTimeSec: Int,
    val isPaused: Boolean,
    val timestampMs: Long,
)

data class SeriesPoint(
    val offsetMs: Long,
    val value: Number,
)

data class FtmsSessionSummary(
    val mac: String,
    val machineType: FtmsMachineType,
    val sessionStartMs: Long,
    val heartRateSeries: List<SeriesPoint>,
    val slopePct10Series: List<SeriesPoint>,
    val elevationMetersSeries: List<SeriesPoint>,
    val paceSeries: List<SeriesPoint>,
    val cadenceSeries: List<SeriesPoint>,
    val powerSeries: List<SeriesPoint>,
    val avgHeartRate: Int,
    val maxHeartRate: Int,
    val minHeartRate: Int,
    val totalClimbMeters: Int,
    val avgSlopePct10: Int?,
    val maxSlopePct10: Int?,
    val minuteClimbMetersByEpochMin: Map<Long, Int>,
) {
    fun minuteClimbMeters(startTimestampMs: Long): Int {
        val minuteBucket = (startTimestampMs / 60_000L) * 60_000L
        return minuteClimbMetersByEpochMin[minuteBucket] ?: 0
    }
}

/** Stateful per-session FTMS sample merger, metric fallback integrator, and time-series buffer. */
class FtmsSampleAggregator(
    val mac: String,
    val machineType: FtmsMachineType,
    private val sessionStartMs: Long = System.currentTimeMillis(),
) {
    private var lastTickMs: Long = 0L
    private var lastSeriesMs: Long = 0L

    private var machinePaused: Boolean = false
    private var latestSpeedKmhX100: Int = 0
    private var latestMachineDistanceMeters: Int = -1
    private var integratedDistanceMeters: Double = 0.0
    private var latestEnergyKcal: Int = 0
    private var latestMachineElapsedSec: Int = -1
    private var syntheticElapsedSecDouble: Double = 0.0
    private var latestStepRateOrCadence: Int = 0
    private var estimatedStepCountDouble: Double = 0.0
    private var lastMachineHrBpm: Int = 0
    private var lastMachineHrAtMs: Long = 0L
    private var latestInclinePctX10: Int? = null
    private var latestPosElevMeters: Int = 0
    private var prevRecordedElevMeters: Int = 0
    private var totalClimbAccMeters: Int = 0
    private var latestPowerWatts: Int = 0
    private var latestPaceSecPerKm: Int = 0
    private var latestResistanceLevel: Int? = null
    private var latestMachineStepCount: Int = -1
    private var latestFloorCount: Int = 0

    private val heartRateSeries = ArrayList<SeriesPoint>()
    private val slopePct10Series = ArrayList<SeriesPoint>()
    private val elevationSeries = ArrayList<SeriesPoint>()
    private val paceSeries = ArrayList<SeriesPoint>()
    private val cadenceSeries = ArrayList<SeriesPoint>()
    private val powerSeries = ArrayList<SeriesPoint>()
    private val minuteClimbMap = LinkedHashMap<Long, Int>()

    private var minHr = Int.MAX_VALUE
    private var maxHr = 0
    private var hrSum = 0L
    private var hrCount = 0

    private var slopeSum = 0L
    private var slopeCount = 0
    private var maxSlopePct10 = Int.MIN_VALUE

    @Synchronized
    fun onStatusPaused(paused: Boolean) {
        machinePaused = paused
    }

    @Synchronized
    fun onMachineHr(bpm: Int, nowMs: Long = System.currentTimeMillis()) {
        if (bpm in 35..230) {
            lastMachineHrBpm = bpm
            lastMachineHrAtMs = nowMs
        }
    }

    @Synchronized
    fun ingest(
        sample: FtmsSample,
        watchHrBpm: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): AggregatedRunSnapshot {
        val dtSec = if (lastTickMs > 0L && nowMs > lastTickMs) {
            ((nowMs - lastTickMs) / 1000.0).coerceIn(0.0, 5.0)
        } else {
            0.0
        }
        lastTickMs = nowMs

        sample.speedKmhX100?.let { latestSpeedKmhX100 = it }
        sample.totalDistanceMeters?.let { if (it >= 0) latestMachineDistanceMeters = it }
        sample.totalEnergyKcal?.let { if (it >= 0) latestEnergyKcal = it }
        sample.elapsedTimeSec?.let { if (it > 0) latestMachineElapsedSec = it }
        sample.inclinePctX10?.let { latestInclinePctX10 = it }
        sample.instantPowerWatts?.let { if (it >= 0) latestPowerWatts = it }
        sample.cadenceRpmOrSpm?.let { if (it >= 0) latestStepRateOrCadence = it }
        sample.strokeRateSpm?.let { if (it > 0) latestStepRateOrCadence = it }
        sample.resistanceLevel?.let { latestResistanceLevel = it }
        sample.stepCount?.let { if (it >= 0) latestMachineStepCount = it }
        sample.floorCount?.let { if (it >= 0) latestFloorCount = it }

        sample.positiveElevationGainMeters?.let { elev ->
            if (elev > prevRecordedElevMeters) {
                val delta = elev - prevRecordedElevMeters
                totalClimbAccMeters += delta
                val bucket = (nowMs / 60_000L) * 60_000L
                minuteClimbMap[bucket] = (minuteClimbMap[bucket] ?: 0) + delta
                prevRecordedElevMeters = elev
            }
            latestPosElevMeters = elev
        }

        sample.heartRateBpm?.let { bpm ->
            if (bpm in 35..230) {
                lastMachineHrBpm = bpm
                lastMachineHrAtMs = nowMs
            }
        }

        val isMoving = latestSpeedKmhX100 > 0 || latestStepRateOrCadence > 0 || latestPowerWatts > 0
        val paused = machinePaused && !isMoving

        val effectiveSpeedKmhX100 = when {
            latestSpeedKmhX100 > 0 -> latestSpeedKmhX100
            !isMoving -> 0
            machineType == FtmsMachineType.INDOOR_BIKE -> when {
                latestPowerWatts > 0 -> (5.8 * Math.cbrt(latestPowerWatts.toDouble()) * 100.0).roundToInt().coerceIn(500, 6000)
                latestStepRateOrCadence > 0 -> (latestStepRateOrCadence * 30).coerceIn(500, 4500)
                else -> 0
            }
            machineType == FtmsMachineType.ROWER -> when {
                latestPowerWatts > 0 -> (Math.cbrt(latestPowerWatts / 2.80) * 360.0).roundToInt().coerceIn(300, 3000)
                latestStepRateOrCadence > 0 -> (latestStepRateOrCadence * 45).coerceIn(300, 2200)
                else -> 0
            }
            machineType == FtmsMachineType.CROSS_TRAINER -> when {
                latestStepRateOrCadence > 0 -> ((latestStepRateOrCadence / 60.0) * 0.55 * 360.0).roundToInt().coerceIn(200, 2000)
                latestPowerWatts > 0 -> (3.0 * Math.cbrt(latestPowerWatts.toDouble()) * 100.0).roundToInt().coerceIn(200, 2000)
                else -> 0
            }
            else -> 0
        }

        if (!paused && dtSec > 0.0 && isMoving) {
            if (effectiveSpeedKmhX100 > 0) {
                // speed is 0.01 km/h => m/s is speed / 360.0
                integratedDistanceMeters += (effectiveSpeedKmhX100 / 360.0) * dtSec
            }
            syntheticElapsedSecDouble += dtSec
            if (latestStepRateOrCadence > 0) {
                estimatedStepCountDouble += (latestStepRateOrCadence / 60.0) * dtSec
            } else if (machineType == FtmsMachineType.TREADMILL && effectiveSpeedKmhX100 > 0) {
                // Heuristic step cadence (~110..180 spm) when treadmill doesn't advertise cadence
                val kmh = effectiveSpeedKmhX100 / 100.0
                val estSpm = (95.0 + kmh * 8.0).coerceIn(90.0, 195.0)
                latestStepRateOrCadence = estSpm.roundToInt()
                estimatedStepCountDouble += (estSpm / 60.0) * dtSec
            }
        }

        val rawSamplePace = sample.instantPaceSecPerKm
        latestPaceSecPerKm = if (machineType == FtmsMachineType.TREADMILL) {
            when {
                effectiveSpeedKmhX100 >= 50 -> (360_000.0 / effectiveSpeedKmhX100).roundToInt()
                rawSamplePace != null && rawSamplePace in 90..3600 -> rawSamplePace
                else -> latestPaceSecPerKm
            }
        } else {
            when {
                rawSamplePace != null && rawSamplePace in 60..3600 -> rawSamplePace
                effectiveSpeedKmhX100 >= 50 -> (360_000.0 / effectiveSpeedKmhX100).roundToInt()
                else -> latestPaceSecPerKm
            }
        }

        val effectiveElapsedSec = when {
            latestMachineElapsedSec > 0 -> latestMachineElapsedSec
            syntheticElapsedSecDouble >= 1.0 -> syntheticElapsedSecDouble.roundToInt()
            isMoving -> 1
            else -> 0
        }

        val effectiveSteps = if (latestMachineStepCount >= 0) {
            latestMachineStepCount
        } else {
            estimatedStepCountDouble.roundToInt()
        }

        val effectiveDistance = when {
            latestMachineDistanceMeters >= 0 -> latestMachineDistanceMeters
            machineType == FtmsMachineType.STAIR_CLIMBER || machineType == FtmsMachineType.STEP_CLIMBER -> {
                val fromClimb = max(max(totalClimbAccMeters * 4, latestFloorCount * 12), effectiveSteps / 2)
                max(fromClimb, integratedDistanceMeters.roundToInt())
            }
            else -> integratedDistanceMeters.roundToInt()
        }

        val freshMachineHr = if (nowMs - lastMachineHrAtMs <= 10_000L && lastMachineHrBpm in 35..230) {
            lastMachineHrBpm
        } else {
            0
        }
        val effectiveHr = when {
            freshMachineHr > 0 -> freshMachineHr
            watchHrBpm != null && watchHrBpm in 35..230 -> watchHrBpm
            else -> 0
        }

        if (effectiveElapsedSec > 0 && (lastSeriesMs == 0L || nowMs - lastSeriesMs >= 1000L)) {
            lastSeriesMs = nowMs
            val offsetMs = (nowMs - sessionStartMs).coerceAtLeast(0L)
            if (effectiveHr in 35..230) {
                heartRateSeries += SeriesPoint(offsetMs, effectiveHr)
                minHr = minOf(minHr, effectiveHr)
                maxHr = maxOf(maxHr, effectiveHr)
                hrSum += effectiveHr
                hrCount++
            }
            latestInclinePctX10?.let { inc ->
                slopePct10Series += SeriesPoint(offsetMs, inc)
                slopeSum += inc
                slopeCount++
                maxSlopePct10 = maxOf(maxSlopePct10, inc)
            }
            if (totalClimbAccMeters > 0 || latestPosElevMeters > 0) {
                elevationSeries += SeriesPoint(offsetMs, max(totalClimbAccMeters, latestPosElevMeters))
            }
            if (latestPaceSecPerKm > 0) {
                paceSeries += SeriesPoint(offsetMs, latestPaceSecPerKm)
            }
            if (latestStepRateOrCadence > 0) {
                cadenceSeries += SeriesPoint(offsetMs, latestStepRateOrCadence)
            }
            if (latestPowerWatts > 0) {
                powerSeries += SeriesPoint(offsetMs, latestPowerWatts)
            }
        }

        return AggregatedRunSnapshot(
            totalDistanceMeters = effectiveDistance,
            speedKmhX100 = effectiveSpeedKmhX100,
            stepCount = effectiveSteps,
            totalEnergyKcal = latestEnergyKcal,
            heartRateBpm = effectiveHr,
            elapsedTimeSec = effectiveElapsedSec,
            isPaused = paused,
            timestampMs = nowMs,
        )
    }

    @Synchronized
    fun snapshotSummary(): FtmsSessionSummary = FtmsSessionSummary(
        mac = mac,
        machineType = machineType,
        sessionStartMs = sessionStartMs,
        heartRateSeries = heartRateSeries.toList(),
        slopePct10Series = slopePct10Series.toList(),
        elevationMetersSeries = elevationSeries.toList(),
        paceSeries = paceSeries.toList(),
        cadenceSeries = cadenceSeries.toList(),
        powerSeries = powerSeries.toList(),
        avgHeartRate = if (hrCount > 0) (hrSum.toDouble() / hrCount).roundToInt() else 0,
        maxHeartRate = maxHr,
        minHeartRate = if (minHr == Int.MAX_VALUE) 0 else minHr,
        totalClimbMeters = max(totalClimbAccMeters, latestPosElevMeters),
        avgSlopePct10 = if (slopeCount > 0) (slopeSum.toDouble() / slopeCount).roundToInt() else null,
        maxSlopePct10 = if (slopeCount > 0 && maxSlopePct10 != Int.MIN_VALUE) maxSlopePct10 else null,
        minuteClimbMetersByEpochMin = LinkedHashMap(minuteClimbMap),
    )

    @Synchronized
    fun latestLiveBannerText(): String? {
        val parts = ArrayList<String>(4)
        if (machineType != FtmsMachineType.TREADMILL) {
            parts += machineType.labelZh
        }
        latestInclinePctX10?.let { inc ->
            val sign = if (inc < 0) "-" else ""
            val abs = kotlin.math.abs(inc)
            parts += "坡度 $sign${abs / 10}.${abs % 10}%"
        }
        val climb = max(totalClimbAccMeters, latestPosElevMeters)
        if (climb > 0) {
            parts += "爬升 $climb m"
        }
        if ((machineType == FtmsMachineType.STAIR_CLIMBER || machineType == FtmsMachineType.STEP_CLIMBER) && latestFloorCount > 0) {
            parts += "$latestFloorCount 层"
        }
        if (machineType == FtmsMachineType.ROWER && latestStepRateOrCadence > 0) {
            parts += "桨频 $latestStepRateOrCadence spm"
        } else if ((machineType == FtmsMachineType.CROSS_TRAINER ||
                machineType == FtmsMachineType.INDOOR_BIKE ||
                machineType == FtmsMachineType.STAIR_CLIMBER ||
                machineType == FtmsMachineType.STEP_CLIMBER) && latestStepRateOrCadence > 0
        ) {
            parts += "踏频 $latestStepRateOrCadence"
        }
        if (latestPowerWatts > 0) {
            parts += "$latestPowerWatts W"
        }
        latestResistanceLevel?.let { res ->
            if (machineType != FtmsMachineType.TREADMILL && res >= 0) {
                parts += "阻力 $res"
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }
}

/** Serializes enriched FTMS series into OPPO Health `OneTimeSport.data` and `TrackMetaData`. */
object FtmsSportPayloadBuilder {
    fun formatSeriesCsv(key: String, points: List<SeriesPoint>): String? {
        if (points.isEmpty()) return null
        val sb = StringBuilder("2,time,").append(key)
        for (pt in points) {
            sb.append(',').append(pt.offsetMs).append(',').append(pt.value)
        }
        return sb.toString()
    }

    fun enrichOneTimeSportDataJson(existingDataJson: String?, summary: FtmsSessionSummary): String? {
        val obj = runCatching {
            if (existingDataJson.isNullOrBlank()) JSONObject() else JSONObject(existingDataJson)
        }.getOrElse { JSONObject() }

        formatSeriesCsv("heartRate", summary.heartRateSeries)?.let { obj.put("heartRate", it) }
        formatSeriesCsv("treadmillSlope", summary.slopePct10Series)?.let { obj.put("treadmillSlope", it) }
        formatSeriesCsv("elevation", summary.elevationMetersSeries)?.let { obj.put("elevation", it) }
        if (!obj.has("pace")) {
            formatSeriesCsv("pace", summary.paceSeries)?.let { obj.put("pace", it) }
        }
        if (summary.machineType == FtmsMachineType.CROSS_TRAINER) {
            formatSeriesCsv("ellipticalFreq", summary.cadenceSeries)?.let { obj.put("ellipticalFreq", it) }
        } else if (summary.machineType == FtmsMachineType.ROWER) {
            formatSeriesCsv("rowingFreq", summary.cadenceSeries)?.let { obj.put("rowingFreq", it) }
        }
        if (summary.powerSeries.isNotEmpty()) {
            formatSeriesCsv("runningPower", summary.powerSeries)?.let { obj.put("runningPower", it) }
        }

        return if (obj.length() == 0) existingDataJson else obj.toString()
    }

    fun enrichTrackMetaDataJson(existingMetaJson: String?, summary: FtmsSessionSummary): String? {
        if (existingMetaJson.isNullOrBlank()) return null
        val meta = runCatching { JSONObject(existingMetaJson) }.getOrNull() ?: return existingMetaJson
        if (summary.machineType != FtmsMachineType.TREADMILL) {
            meta.put("sportMode", summary.machineType.oppoSportMode)
        }
        if (summary.avgHeartRate > 0) {
            meta.put("avgHeartRate", summary.avgHeartRate)
            meta.put("maxHeartRate", summary.maxHeartRate)
            meta.put("minHeartRate", summary.minHeartRate)
        }
        if (summary.totalClimbMeters > 0) {
            meta.put("totalClimb", summary.totalClimbMeters)
        }
        if (summary.slopePct10Series.isNotEmpty()) {
            val existingRunExtra = meta.optString("runExtra", "")
            val runExtraObj = runCatching {
                if (existingRunExtra.isBlank()) JSONObject() else JSONObject(existingRunExtra)
            }.getOrElse { JSONObject() }
            runExtraObj.put("supportTreadmillSlope", 1)
            summary.avgSlopePct10?.let { runExtraObj.put("avgSlopeGradePct10", it) }
            summary.maxSlopePct10?.let { runExtraObj.put("maxTreadmillSlopePct10", it) }
            meta.put("runExtra", runExtraObj.toString())
        }
        return meta.toString()
    }
}
