package io.github.homoland.ohealthconnect.device.ftms

import io.github.homoland.ohealthconnect.BridgeFormat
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
    val isActivelyMoving: Boolean = !isPaused && speedKmhX100 > 0,
)

data class SeriesPoint(
    val offsetMs: Long,
    val value: Number,
)

data class ElevationDelta(
    val timestampMs: Long,
    val deltaMeters: Int,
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
    val elevationDeltas: List<ElevationDelta> = emptyList(),
    val effectiveSportMode: Int = machineType.oppoSportMode,
    val avgCadence: Int = 0,
    val maxCadence: Int = 0,
) {
    fun climbMetersInWindow(startTimestampMs: Long, endTimestampMs: Long = startTimestampMs + 60_000L): Int {
        var total = 0
        for (delta in elevationDeltas) {
            if (delta.timestampMs in startTimestampMs until endTimestampMs) {
                total += delta.deltaMeters
            }
        }
        return total
    }

    fun minuteClimbMeters(startTimestampMs: Long): Int {
        val minuteStart = (startTimestampMs / 60_000L) * 60_000L
        return climbMetersInWindow(minuteStart, minuteStart + 60_000L)
    }
}

/** Stateful per-session FTMS sample merger, metric fallback integrator, and time-series buffer. */
class FtmsSampleAggregator(
    val mac: String,
    val machineType: FtmsMachineType,
    private val sessionStartMs: Long = System.currentTimeMillis(),
    initialTreadmillMode: FtmsTreadmillMode? = null,
) {
    @Volatile
    private var treadmillSportModeOverride: Int? =
        if (machineType == FtmsMachineType.TREADMILL) initialTreadmillMode?.sportMode else null

    @Synchronized
    fun setTreadmillMode(mode: FtmsTreadmillMode) {
        if (machineType == FtmsMachineType.TREADMILL) {
            treadmillSportModeOverride = mode.sportMode
        }
    }

    @Synchronized
    fun effectiveSportMode(): Int =
        if (machineType == FtmsMachineType.TREADMILL) {
            treadmillSportModeOverride ?: machineType.oppoSportMode
        } else {
            machineType.oppoSportMode
        }
    private class MonotonicCounter {
        var hasValue: Boolean = false
            private set
        var total: Int = 0
            private set
        private var prevRaw: Int = -1
        private var allowReset: Boolean = false

        fun markReconnected() {
            allowReset = true
        }

        fun reset() {
            hasValue = false
            total = 0
            prevRaw = -1
            allowReset = false
        }

        /** Updates the monotonic total from [raw] and returns the positive delta integrated on this sample. */
        fun update(raw: Int?, ignoreZeroIfEstablished: Boolean = true): Int {
            if (raw == null || raw < 0) return 0
            if (prevRaw < 0) {
                hasValue = true
                total = raw
                prevRaw = raw
                allowReset = false
                return raw
            }
            if (ignoreZeroIfEstablished && raw == 0 && prevRaw > 0) {
                // Keep prevRaw and allowReset intact across transient zero packets on reconnect/coast-down.
                return 0
            }
            if (raw >= prevRaw) {
                val delta = raw - prevRaw
                total += delta
                prevRaw = raw
                allowReset = false
                return delta
            }
            if (allowReset) {
                hasValue = true
                total += raw
                prevRaw = raw
                allowReset = false
                return raw
            }
            return 0
        }
    }

    private var lastTickMs: Long = 0L
    private var lastSeriesMs: Long = 0L
    private var seriesOriginMs: Long = 0L

    private var machinePaused: Boolean = false
    private var machineStopped: Boolean = false
    private var pausedAtMs: Long = 0L
    private var seenZeroSincePause: Boolean = false

    private var latestSpeedKmhX100: Int = 0
    private val distanceCounter = MonotonicCounter()
    private var integratedDistanceMeters: Double = 0.0
    private val energyCounter = MonotonicCounter()
    private val elapsedCounter = MonotonicCounter()
    private var syntheticElapsedSecDouble: Double = 0.0
    private var latestStepRateOrCadence: Int = 0
    private var estimatedStepCountDouble: Double = 0.0
    private var lastMachineHrBpm: Int = 0
    private var lastMachineHrAtMs: Long = 0L
    private var latestInclinePctX10: Int? = null
    private var latestPosElevMeters: Int = 0
    private val elevationCounter = MonotonicCounter()
    private var latestPowerWatts: Int = 0
    private var latestPaceSecPerKm: Int = 0
    private var latestResistanceLevel: Int? = null
    private val stepCounter = MonotonicCounter()
    private val floorCounter = MonotonicCounter()

    private data class SeriesTick(
        val offsetMs: Long,
        val heartRate: Int,
        val slopePct10: Int?,
        val elevationMeters: Int,
        val paceSecPerKm: Int,
        val cadence: Int,
        val powerWatts: Int,
    )

    private val seriesTicks = ArrayList<SeriesTick>()
    private var hasHrSeries = false
    private var hasSlopeSeries = false
    private var hasElevationSeries = false
    private var hasPaceSeries = false
    private var hasCadenceSeries = false
    private var hasPowerSeries = false
    private val elevationDeltas = ArrayList<ElevationDelta>()

    private var minHr = Int.MAX_VALUE
    private var maxHr = 0
    private var hrSum = 0L
    private var hrCount = 0

    private var slopeSum = 0L
    private var slopeCount = 0
    private var maxSlopePct10 = Int.MIN_VALUE

    private var cadenceSum = 0L
    private var cadenceCount = 0
    private var maxCadence = 0

    @Synchronized
    fun onStatusPaused(paused: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val wasPaused = machinePaused
        machinePaused = paused
        if (paused || wasPaused) {
            lastTickMs = 0L
        }
        if (paused) {
            machineStopped = false
            pausedAtMs = nowMs
            seenZeroSincePause = false
            clearInstantMotion()
        } else {
            machineStopped = false
            pausedAtMs = 0L
            seenZeroSincePause = false
        }
    }

    @Synchronized
    fun onStatusReset(nowMs: Long = System.currentTimeMillis()) {
        onStatusPaused(true, nowMs)
        markCountersAllowReset()
    }

    @Synchronized
    fun onStatusStopped(nowMs: Long = System.currentTimeMillis()) {
        machinePaused = true
        machineStopped = true
        lastTickMs = 0L
        pausedAtMs = nowMs
        seenZeroSincePause = false
        clearInstantMotion()
        markCountersAllowReset()
    }

    @Synchronized
    fun markCountersAllowReset() {
        distanceCounter.markReconnected()
        energyCounter.markReconnected()
        elapsedCounter.markReconnected()
        stepCounter.markReconnected()
        floorCounter.markReconnected()
        elevationCounter.markReconnected()
    }

    @Synchronized
    fun resetForNewRun() {
        distanceCounter.reset()
        energyCounter.reset()
        elapsedCounter.reset()
        stepCounter.reset()
        floorCounter.reset()
        elevationCounter.reset()
        integratedDistanceMeters = 0.0
        syntheticElapsedSecDouble = 0.0
        estimatedStepCountDouble = 0.0
        lastTickMs = 0L
        lastSeriesMs = 0L
        seriesOriginMs = 0L
        machinePaused = false
        machineStopped = false
        pausedAtMs = 0L
        seenZeroSincePause = false
        clearInstantMotion()
        latestInclinePctX10 = null
        latestPosElevMeters = 0
        latestResistanceLevel = null
        seriesTicks.clear()
        hasHrSeries = false
        hasSlopeSeries = false
        hasElevationSeries = false
        hasPaceSeries = false
        hasCadenceSeries = false
        hasPowerSeries = false
        elevationDeltas.clear()
        minHr = Int.MAX_VALUE
        maxHr = 0
        hrSum = 0L
        hrCount = 0
        slopeSum = 0L
        slopeCount = 0
        maxSlopePct10 = Int.MIN_VALUE
        cadenceSum = 0L
        cadenceCount = 0
        maxCadence = 0
    }

    @Synchronized
    fun onReconnected() {
        distanceCounter.markReconnected()
        energyCounter.markReconnected()
        elapsedCounter.markReconnected()
        stepCounter.markReconnected()
        floorCounter.markReconnected()
        elevationCounter.markReconnected()
        machineStopped = false
        clearInstantMotion()
        lastTickMs = 0L
    }

    private fun clearInstantMotion() {
        latestSpeedKmhX100 = 0
        latestStepRateOrCadence = 0
        latestPowerWatts = 0
        latestPaceSecPerKm = 0
    }

    @Synchronized
    fun onMachineHr(bpm: Int, nowMs: Long = System.currentTimeMillis()) {
        if (bpm in BridgeFormat.VALID_HR_RANGE) {
            lastMachineHrBpm = bpm
            lastMachineHrAtMs = nowMs
        }
    }

    @Synchronized
    fun ingest(
        sample: FtmsSample,
        watchHrBpm: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
        watchHrIsLive: Boolean = true,
    ): AggregatedRunSnapshot {
        val dtSec = if (lastTickMs > 0L && nowMs > lastTickMs) {
            ((nowMs - lastTickMs) / 1000.0).coerceIn(0.0, 5.0)
        } else {
            0.0
        }
        lastTickMs = nowMs

        distanceCounter.update(sample.totalDistanceMeters?.takeIf { it > 0 || distanceCounter.hasValue })
        energyCounter.update(sample.totalEnergyKcal)
        elapsedCounter.update(sample.elapsedTimeSec?.takeIf { it > 0 })
        val stepDelta = stepCounter.update(sample.stepCount)
        val floorDelta = floorCounter.update(sample.floorCount)
        sample.inclinePctX10?.let { latestInclinePctX10 = it }
        sample.resistanceLevel?.let { latestResistanceLevel = it }

        sample.positiveElevationGainMeters?.let { elev ->
            val elevDelta = elevationCounter.update(elev)
            if (elevDelta > 0) {
                elevationDeltas += ElevationDelta(timestampMs = nowMs, deltaMeters = elevDelta)
            }
            latestPosElevMeters = elev
        }

        sample.heartRateBpm?.let { bpm ->
            if (bpm in BridgeFormat.VALID_HR_RANGE) {
                lastMachineHrBpm = bpm
                lastMachineHrAtMs = nowMs
            }
        }

        val hasMotionField = sample.speedKmhX100 != null ||
            sample.cadenceRpmOrSpm != null ||
            sample.strokeRateSpm != null ||
            sample.instantPowerWatts != null ||
            sample.stepCount != null ||
            sample.floorCount != null

        val freshMotion = (sample.speedKmhX100 ?: 0) > 0 ||
            (sample.cadenceRpmOrSpm ?: 0) > 0 ||
            (sample.strokeRateSpm ?: 0) > 0 ||
            (sample.instantPowerWatts ?: 0) > 0 ||
            stepDelta > 0 ||
            floorDelta > 0

        if (machinePaused) {
            if (hasMotionField && !freshMotion) {
                seenZeroSincePause = true
            } else if (freshMotion) {
                val pastCoastGrace = pausedAtMs == 0L || (nowMs - pausedAtMs >= PAUSE_COAST_GRACE_MS)
                val canResume = (!machineStopped && (seenZeroSincePause || pastCoastGrace)) ||
                    (machineStopped && seenZeroSincePause && pastCoastGrace)
                if (canResume) {
                    machinePaused = false
                    machineStopped = false
                    pausedAtMs = 0L
                    seenZeroSincePause = false
                }
            }
        }

        if (!machinePaused) {
            sample.speedKmhX100?.let { latestSpeedKmhX100 = it }
            sample.instantPowerWatts?.let { if (it >= 0) latestPowerWatts = it }
            sample.cadenceRpmOrSpm?.let { if (it >= 0) latestStepRateOrCadence = it }
            sample.strokeRateSpm?.let { if (it > 0) latestStepRateOrCadence = it }
        } else {
            clearInstantMotion()
        }

        val isMoving = !machinePaused &&
            (latestSpeedKmhX100 > 0 || latestStepRateOrCadence > 0 || latestPowerWatts > 0 || stepDelta > 0 || floorDelta > 0)
        val paused = machinePaused
        val effectiveSpeedKmhX100 = computeEffectiveSpeedKmhX100(isMoving)

        val effectiveCadence = when {
            latestStepRateOrCadence > 0 -> latestStepRateOrCadence
            !paused && machineType == FtmsMachineType.TREADMILL && effectiveSpeedKmhX100 > 0 ->
                (95.0 + (effectiveSpeedKmhX100 / 100.0) * 8.0).coerceIn(90.0, 195.0).roundToInt()
            else -> 0
        }

        if (!paused && isMoving) {
            if (dtSec > 0.0) {
                if (effectiveSpeedKmhX100 > 0) {
                    // speed is 0.01 km/h => m/s is speed / 360.0
                    integratedDistanceMeters += (effectiveSpeedKmhX100 / 360.0) * dtSec
                }
                syntheticElapsedSecDouble += dtSec
                if (effectiveCadence > 0) {
                    estimatedStepCountDouble += (effectiveCadence / 60.0) * dtSec
                }
            }
        } else {
            lastTickMs = 0L
        }

        latestPaceSecPerKm = if (paused || (effectiveSpeedKmhX100 < 50 && sample.instantPaceSecPerKm == null)) {
            0
        } else {
            resolvePaceSecPerKm(sample.instantPaceSecPerKm, effectiveSpeedKmhX100)
        }

        val effectiveElapsedSec = when {
            elapsedCounter.total > 0 -> elapsedCounter.total
            syntheticElapsedSecDouble >= 1.0 -> syntheticElapsedSecDouble.roundToInt()
            isMoving -> 1
            else -> 0
        }

        val effectiveSteps = if (stepCounter.hasValue) {
            stepCounter.total
        } else {
            estimatedStepCountDouble.roundToInt()
        }

        val effectiveDistance = when {
            distanceCounter.hasValue -> distanceCounter.total
            machineType.isClimber -> {
                val fromClimb = max(max(elevationCounter.total * 4, floorCounter.total * 12), effectiveSteps / 2)
                max(fromClimb, integratedDistanceMeters.roundToInt())
            }
            else -> integratedDistanceMeters.roundToInt()
        }

        val freshMachineHr = if (nowMs - lastMachineHrAtMs <= 10_000L && lastMachineHrBpm in BridgeFormat.VALID_HR_RANGE) {
            lastMachineHrBpm
        } else {
            0
        }
        val validWatchHr = watchHrBpm?.takeIf { it in BridgeFormat.VALID_HR_RANGE }
        val effectiveHr = when {
            watchHrIsLive && validWatchHr != null -> validWatchHr
            freshMachineHr > 0 -> freshMachineHr
            validWatchHr != null -> validWatchHr
            else -> 0
        }

        if (!paused && effectiveElapsedSec > 0 && (lastSeriesMs == 0L || nowMs - lastSeriesMs >= 1000L)) {
            lastSeriesMs = nowMs
            if (seriesOriginMs == 0L) {
                val shouldBackfill = (effectiveElapsedSec > 60 && effectiveDistance > 0) || effectiveElapsedSec <= 5
                val anchored = if (shouldBackfill) {
                    nowMs - effectiveElapsedSec * 1000L
                } else {
                    nowMs
                }
                val preWaitMs = anchored - sessionStartMs
                seriesOriginMs = if (kotlin.math.abs(preWaitMs) > PRE_WORKOUT_IDLE_GRACE_MS) anchored else sessionStartMs
            }
            val offsetMs = (nowMs - seriesOriginMs).coerceAtLeast(0L)
            val hr = if (effectiveHr in BridgeFormat.VALID_HR_RANGE) effectiveHr else 0
            if (hr > 0) {
                hasHrSeries = true
                minHr = minOf(minHr, hr)
                maxHr = maxOf(maxHr, hr)
                hrSum += hr
                hrCount++
            }
            val slope = latestInclinePctX10
            if (slope != null) {
                hasSlopeSeries = true
                slopeSum += slope
                slopeCount++
                maxSlopePct10 = maxOf(maxSlopePct10, slope)
            }
            val elev = max(elevationCounter.total, latestPosElevMeters)
            if (elev > 0) {
                hasElevationSeries = true
            }
            val pace = if (latestPaceSecPerKm > 0) latestPaceSecPerKm else 0
            if (pace > 0) {
                hasPaceSeries = true
            }
            val cadence = if (effectiveCadence > 0) effectiveCadence else 0
            if (cadence > 0) {
                hasCadenceSeries = true
                cadenceSum += cadence
                cadenceCount++
                maxCadence = maxOf(maxCadence, cadence)
            }
            val power = if (latestPowerWatts > 0) latestPowerWatts else 0
            if (power > 0) {
                hasPowerSeries = true
            }
            if (seriesTicks.isNotEmpty() || hr > 0 || slope != null || elev > 0 || pace > 0 || cadence > 0 || power > 0) {
                seriesTicks += SeriesTick(
                    offsetMs = offsetMs,
                    heartRate = hr,
                    slopePct10 = slope,
                    elevationMeters = elev,
                    paceSecPerKm = pace,
                    cadence = cadence,
                    powerWatts = power,
                )
            }
        }

        return AggregatedRunSnapshot(
            totalDistanceMeters = effectiveDistance,
            speedKmhX100 = effectiveSpeedKmhX100,
            stepCount = effectiveSteps,
            totalEnergyKcal = energyCounter.total,
            heartRateBpm = effectiveHr,
            elapsedTimeSec = effectiveElapsedSec,
            isPaused = paused,
            timestampMs = nowMs,
            isActivelyMoving = isMoving,
        )
    }

    companion object {
        private const val PAUSE_COAST_GRACE_MS = 5_000L
        private const val PRE_WORKOUT_IDLE_GRACE_MS = 5_000L
    }

    @Synchronized
    fun snapshotSummary(): FtmsSessionSummary = FtmsSessionSummary(
        mac = mac,
        machineType = machineType,
        sessionStartMs = sessionStartMs,
        heartRateSeries = if (hasHrSeries) seriesTicks.map { SeriesPoint(it.offsetMs, it.heartRate) } else emptyList(),
        slopePct10Series = if (hasSlopeSeries) seriesTicks.map { SeriesPoint(it.offsetMs, it.slopePct10 ?: 0) } else emptyList(),
        elevationMetersSeries = if (hasElevationSeries) seriesTicks.map { SeriesPoint(it.offsetMs, it.elevationMeters) } else emptyList(),
        paceSeries = if (hasPaceSeries) seriesTicks.map { SeriesPoint(it.offsetMs, it.paceSecPerKm) } else emptyList(),
        cadenceSeries = if (hasCadenceSeries) seriesTicks.map { SeriesPoint(it.offsetMs, it.cadence) } else emptyList(),
        powerSeries = if (hasPowerSeries) seriesTicks.map { SeriesPoint(it.offsetMs, it.powerWatts) } else emptyList(),
        avgHeartRate = if (hrCount > 0) (hrSum.toDouble() / hrCount).roundToInt() else 0,
        maxHeartRate = maxHr,
        minHeartRate = if (minHr == Int.MAX_VALUE) 0 else minHr,
        totalClimbMeters = max(elevationCounter.total, latestPosElevMeters),
        avgSlopePct10 = if (slopeCount > 0) (slopeSum.toDouble() / slopeCount).roundToInt() else null,
        maxSlopePct10 = if (slopeCount > 0 && maxSlopePct10 != Int.MIN_VALUE) maxSlopePct10 else null,
        elevationDeltas = elevationDeltas.toList(),
        effectiveSportMode = effectiveSportMode(),
        avgCadence = if (cadenceCount > 0) (cadenceSum.toDouble() / cadenceCount).roundToInt() else 0,
        maxCadence = maxCadence,
    )

    @Synchronized
    fun latestLiveBannerText(): String? {
        val parts = ArrayList<String>(4)
        if (machineType != FtmsMachineType.TREADMILL) {
            parts += machineType.labelZh
        } else if (effectiveSportMode() != FtmsUuids.OPPO_INDOOR_RUN_SPORT_MODE) {
            parts += FtmsTreadmillMode.fromSportMode(effectiveSportMode()).labelZh
        }
        latestInclinePctX10?.let { inc ->
            val sign = if (inc < 0) "-" else ""
            val abs = kotlin.math.abs(inc)
            parts += "坡度 $sign${abs / 10}.${abs % 10}%"
        }
        val climb = max(elevationCounter.total, latestPosElevMeters)
        if (climb > 0) {
            parts += "爬升 $climb m"
        }
        if (machineType.isClimber && floorCounter.total > 0) {
            parts += "${floorCounter.total} 层"
        }
        if (machineType == FtmsMachineType.ROWER && latestStepRateOrCadence > 0) {
            parts += "桨频 $latestStepRateOrCadence spm"
        } else if (machineType.usesCadenceLabel && latestStepRateOrCadence > 0) {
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

    private fun computeEffectiveSpeedKmhX100(isMoving: Boolean): Int {
        if (latestSpeedKmhX100 > 0) return latestSpeedKmhX100
        if (!isMoving) return 0
        return when (machineType) {
            FtmsMachineType.INDOOR_BIKE -> when {
                latestPowerWatts > 0 -> (5.8 * Math.cbrt(latestPowerWatts.toDouble()) * 100.0).roundToInt().coerceIn(500, 6000)
                latestStepRateOrCadence > 0 -> (latestStepRateOrCadence * 30).coerceIn(500, 4500)
                else -> 0
            }
            FtmsMachineType.ROWER -> when {
                latestPowerWatts > 0 -> (Math.cbrt(latestPowerWatts / 2.80) * 360.0).roundToInt().coerceIn(300, 3000)
                latestStepRateOrCadence > 0 -> (latestStepRateOrCadence * 45).coerceIn(300, 2200)
                else -> 0
            }
            FtmsMachineType.CROSS_TRAINER -> when {
                latestStepRateOrCadence > 0 -> ((latestStepRateOrCadence / 60.0) * 0.55 * 360.0).roundToInt().coerceIn(200, 2000)
                latestPowerWatts > 0 -> (3.0 * Math.cbrt(latestPowerWatts.toDouble()) * 100.0).roundToInt().coerceIn(200, 2000)
                else -> 0
            }
            else -> 0
        }
    }

    private fun resolvePaceSecPerKm(rawSamplePace: Int?, effectiveSpeedKmhX100: Int): Int =
        if (machineType == FtmsMachineType.TREADMILL) {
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
        formatSeriesCsv("pace", summary.paceSeries)?.let { obj.put("pace", it) }
        val freqKey = summary.machineType.oppoFreqSeriesKey
        var wroteAlignedSeries = summary.heartRateSeries.isNotEmpty() ||
            summary.slopePct10Series.isNotEmpty() ||
            summary.elevationMetersSeries.isNotEmpty() ||
            summary.paceSeries.isNotEmpty()
        if (freqKey != null) {
            formatSeriesCsv(freqKey, summary.cadenceSeries)?.let {
                obj.put(freqKey, it)
                wroteAlignedSeries = true
            }
        }
        if (summary.powerSeries.isNotEmpty()) {
            formatSeriesCsv("runningPower", summary.powerSeries)?.let {
                obj.put("runningPower", it)
                wroteAlignedSeries = true
            }
        }
        if (wroteAlignedSeries && freqKey != "frequency") {
            obj.remove("frequency")
        }

        return if (obj.length() == 0) existingDataJson else obj.toString()
    }

    fun enrichTrackMetaDataJson(existingMetaJson: String?, summary: FtmsSessionSummary): String? {
        if (existingMetaJson.isNullOrBlank()) return null
        val meta = runCatching { JSONObject(existingMetaJson) }.getOrNull() ?: return existingMetaJson
        if (summary.effectiveSportMode != FtmsUuids.OPPO_INDOOR_RUN_SPORT_MODE) {
            meta.put("sportMode", summary.effectiveSportMode)
        }
        if (summary.avgHeartRate > 0) {
            meta.put("avgHeartRate", summary.avgHeartRate)
            meta.put("maxHeartRate", summary.maxHeartRate)
            meta.put("minHeartRate", summary.minHeartRate)
        }
        if (summary.totalClimbMeters > 0) {
            meta.put("totalClimb", summary.totalClimbMeters)
        }
        val hasSlopeExtra = summary.slopePct10Series.isNotEmpty()
        val hasEllipticalFreqExtra = summary.machineType == FtmsMachineType.CROSS_TRAINER && summary.avgCadence > 0
        val hasRowingFreqExtra = summary.machineType == FtmsMachineType.ROWER && summary.avgCadence > 0
        if (hasSlopeExtra || hasEllipticalFreqExtra || hasRowingFreqExtra) {
            val existingRunExtra = meta.optString("runExtra", "")
            val runExtraObj = runCatching {
                if (existingRunExtra.isBlank()) JSONObject() else JSONObject(existingRunExtra)
            }.getOrElse { JSONObject() }
            if (hasSlopeExtra) {
                runExtraObj.put("supportTreadmillSlope", 1)
                summary.avgSlopePct10?.let { runExtraObj.put("avgSlopeGradePct10", it) }
                summary.maxSlopePct10?.let { runExtraObj.put("maxTreadmillSlopePct10", it) }
            }
            if (hasEllipticalFreqExtra) {
                runExtraObj.put("avgEllipticalFreq", summary.avgCadence)
                runExtraObj.put("maxEllipticalFreq", summary.maxCadence)
            }
            if (hasRowingFreqExtra) {
                runExtraObj.put("avgRowingFreq", summary.avgCadence)
                runExtraObj.put("maxRowingFreq", summary.maxCadence)
            }
            meta.put("runExtra", runExtraObj.toString())
        }
        return meta.toString()
    }
}
