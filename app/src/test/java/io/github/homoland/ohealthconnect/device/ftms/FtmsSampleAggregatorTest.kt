package io.github.homoland.ohealthconnect.device.ftms

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FtmsSampleAggregatorTest {
    @Test
    fun splitPackets_distanceIntegration_watchHr_andPayloadEnrichment() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.TREADMILL, t0)

        // Frame 1 at t=0: speed 10.80 km/h (3.0 m/s), incline 3.0% (pct10=30), no machine HR -> use Watch HR 140
        val s1 = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 1080,
                inclinePctX10 = 30,
                positiveElevationGainMeters = 1,
                elapsedTimeSec = 1,
            ),
            watchHrBpm = 140,
            nowMs = t0 + 1_000L,
        )
        assertEquals(140, s1.heartRateBpm)
        assertEquals(1, s1.elapsedTimeSec)

        // Frame 2 at t=2s: split frame without speed or distance, carries incline 5.0% (50) and Watch HR 150
        // Integrated distance: ~3.0 m/s * 1.0s = 3 m
        val s2 = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = true,
                inclinePctX10 = 50,
                positiveElevationGainMeters = 3,
                totalEnergyKcal = 12,
                elapsedTimeSec = 2,
            ),
            watchHrBpm = 150,
            nowMs = t0 + 2_000L,
        )
        assertEquals(1080, s2.speedKmhX100)
        assertEquals(3, s2.totalDistanceMeters)
        assertEquals(150, s2.heartRateBpm)
        assertEquals(12, s2.totalEnergyKcal)

        val summary = agg.snapshotSummary()
        assertEquals(145, summary.avgHeartRate)
        assertEquals(150, summary.maxHeartRate)
        assertEquals(140, summary.minHeartRate)
        assertEquals(40, summary.avgSlopePct10)
        assertEquals(50, summary.maxSlopePct10)
        assertEquals(3, summary.totalClimbMeters)

        val dataJson = JSONObject(FtmsSportPayloadBuilder.enrichOneTimeSportDataJson(null, summary)!!)
        assertTrue(dataJson.getString("heartRate").startsWith("2,time,heartRate,1000,140,2000,150"))
        assertTrue(dataJson.getString("treadmillSlope").startsWith("2,time,treadmillSlope,1000,30,2000,50"))
        assertTrue(dataJson.getString("elevation").startsWith("2,time,elevation,1000,1,2000,3"))

        val baseMeta = JSONObject().put("sportMode", 21).put("runExtra", "{\"dataSource\":1}").toString()
        val enrichedMeta = JSONObject(FtmsSportPayloadBuilder.enrichTrackMetaDataJson(baseMeta, summary)!!)
        assertEquals(145, enrichedMeta.getInt("avgHeartRate"))
        assertEquals(150, enrichedMeta.getInt("maxHeartRate"))
        assertEquals(3, enrichedMeta.getInt("totalClimb"))
        val runExtra = JSONObject(enrichedMeta.getString("runExtra"))
        assertEquals(1, runExtra.getInt("supportTreadmillSlope"))
        assertEquals(40, runExtra.getInt("avgSlopeGradePct10"))
        assertEquals(50, runExtra.getInt("maxTreadmillSlopePct10"))
    }

    @Test
    fun stairClimber_usesMachineStepCountWhenProvided() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.STAIR_CLIMBER, t0)

        val snap = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = false,
                floorCount = 3,
                cadenceRpmOrSpm = 60,
                stepCount = 42,
                positiveElevationGainMeters = 9,
                elapsedTimeSec = 30,
            ),
            watchHrBpm = 132,
            nowMs = t0 + 1_000L,
        )

        assertEquals(42, snap.stepCount)
        assertEquals(36, snap.totalDistanceMeters)
        assertEquals(132, snap.heartRateBpm)
    }

    @Test
    fun powerOnlyIndoorBikeAndRower_synthesizesVirtualSpeedAndDistanceAbove200m() {
        val t0 = 1_700_000_000_000L
        val bikeAgg = FtmsSampleAggregator("11:22:33:44:55:66", FtmsMachineType.INDOOR_BIKE, t0)
        var bikeSnap: AggregatedRunSnapshot? = null
        for (sec in 0..60) {
            bikeSnap = bikeAgg.ingest(
                FtmsSample(
                    machineType = FtmsMachineType.INDOOR_BIKE,
                    moreData = true,
                    cadenceRpmOrSpm = 85,
                    instantPowerWatts = 150,
                    elapsedTimeSec = sec,
                ),
                nowMs = t0 + sec * 1_000L,
            )
        }
        assertTrue("bikeSpeed=${bikeSnap!!.speedKmhX100}", bikeSnap.speedKmhX100 in 2800..3300)
        assertTrue("bikeDist=${bikeSnap.totalDistanceMeters}", bikeSnap.totalDistanceMeters >= 200)

        val rowerAgg = FtmsSampleAggregator("11:22:33:44:55:77", FtmsMachineType.ROWER, t0)
        var rowerSnap: AggregatedRunSnapshot? = null
        for (sec in 0..60) {
            rowerSnap = rowerAgg.ingest(
                FtmsSample(
                    machineType = FtmsMachineType.ROWER,
                    moreData = true,
                    strokeRateSpm = 26,
                    instantPowerWatts = 180,
                    elapsedTimeSec = sec,
                ),
                nowMs = t0 + sec * 1_000L,
            )
        }
        assertTrue("rowerSpeed=${rowerSnap!!.speedKmhX100}", rowerSnap.speedKmhX100 in 1300..1600)
        assertTrue("rowerDist=${rowerSnap.totalDistanceMeters}", rowerSnap.totalDistanceMeters >= 200)
    }

    @Test
    fun treadmillSpeedDerivedPace_overridesStrictFtmsKmPerMinRawPace() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.TREADMILL, t0)
        agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 1000, // 10.0 km/h => 360 s/km
                instantPaceSecPerKm = 300, // strict FTMS 0.1 km/min raw unit (600 / 2)
                elapsedTimeSec = 10,
            ),
            nowMs = t0 + 1_000L,
        )
        val summary = agg.snapshotSummary()
        assertEquals(360, summary.paceSeries.first().value)
    }

    @Test
    fun stepClimber_tracksFloorsStepsDistanceAndBanner() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("22:33:44:55:66:77", FtmsMachineType.STEP_CLIMBER, t0)
        val snap = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STEP_CLIMBER,
                moreData = false,
                floorCount = 20,
                cadenceRpmOrSpm = 72,
                stepCount = 320,
                positiveElevationGainMeters = 45,
                elapsedTimeSec = 180,
            ),
            nowMs = t0 + 1_000L,
        )
        assertEquals(320, snap.stepCount)
        assertEquals(240, snap.totalDistanceMeters)
        val banner = agg.latestLiveBannerText()!!
        assertTrue(banner.contains("踏步机"))
        assertTrue(banner.contains("20 层"))
        assertTrue(banner.contains("踏频 72"))
    }

    @Test
    fun pauseAndStop_coastDownGraceGuard_cumulativeStepsDoNotUnpause_andOnReconnected() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.TREADMILL, t0)

        val active = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 800,
                totalDistanceMeters = 500,
                totalEnergyKcal = 40,
                stepCount = 120,
                elapsedTimeSec = 120,
            ),
            nowMs = t0 + 120_000L,
        )
        assertTrue(active.isActivelyMoving)

        agg.onStatusPaused(true, nowMs = t0 + 121_000L)
        // Residual coast-down speed within 5s grace must NOT unpause or report moving, even with cumulative steps
        val coast = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 350,
                stepCount = 120,
                elapsedTimeSec = 122,
            ),
            nowMs = t0 + 122_000L,
        )
        assertTrue(coast.isPaused)
        org.junit.Assert.assertFalse(coast.isActivelyMoving)
        assertEquals(0, coast.speedKmhX100)

        // Zero motion seen while paused, then fresh motion unpauses cleanly
        agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 0),
            nowMs = t0 + 123_000L,
        )
        val resumed = agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 600),
            nowMs = t0 + 124_000L,
        )
        org.junit.Assert.assertFalse(resumed.isPaused)
        assertTrue(resumed.isActivelyMoving)

        // Stopped stays stopped during coast-down
        agg.onStatusStopped(nowMs = t0 + 125_000L)
        val stoppedResidual = agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 200),
            nowMs = t0 + 126_000L,
        )
        assertTrue(stoppedResidual.isPaused)
        org.junit.Assert.assertFalse(stoppedResidual.isActivelyMoving)

        // Console reconnect with counter reset preserves cumulative distance/energy/elapsed
        agg.onStatusPaused(false, nowMs = t0 + 130_000L)
        agg.onReconnected()
        val postReconnect = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 700,
                totalDistanceMeters = 15,
                totalEnergyKcal = 3,
                elapsedTimeSec = 5,
            ),
            nowMs = t0 + 131_000L,
        )
        assertEquals(515, postReconnect.totalDistanceMeters)
        assertEquals(43, postReconnect.totalEnergyKcal)
        assertEquals(127, postReconnect.elapsedTimeSec)
    }

    @Test
    fun lazySeriesOriginMs_removesLongIdleWait_andWatchHrPriorityPrefersLiveWatchOverMachineOverPassive() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.TREADMILL, t0)

        // 180s idle wait after connect before belt moves
        agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 0, elapsedTimeSec = 0),
            nowMs = t0 + 180_000L,
        )
        val passiveOverridden = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 900,
                heartRateBpm = 148,
                elapsedTimeSec = 1,
            ),
            watchHrBpm = 105,
            nowMs = t0 + 181_000L,
            watchHrIsLive = false,
        )
        assertEquals(148, passiveOverridden.heartRateBpm)

        val liveOverridesMachine = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 900,
                heartRateBpm = 148,
                elapsedTimeSec = 2,
            ),
            watchHrBpm = 162,
            nowMs = t0 + 182_000L,
            watchHrIsLive = true,
        )
        assertEquals(162, liveOverridesMachine.heartRateBpm)

        val summary = agg.snapshotSummary()
        assertEquals(1000L, summary.heartRateSeries[0].offsetMs)
        assertEquals(2000L, summary.heartRateSeries[1].offsetMs)
    }

    @Test
    fun splitEnergyFrameDuringPauseDoesNotBypassCoastGrace_andJitterAndReconnectPreserveMonotonicTotals() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.STAIR_CLIMBER, t0)

        // Establish baselines: 500m, 50 kcal, 100 steps, 10 floors, 20m climb
        agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = false,
                cadenceRpmOrSpm = 70,
                totalDistanceMeters = 500,
                totalEnergyKcal = 50,
                stepCount = 100,
                floorCount = 10,
                positiveElevationGainMeters = 20,
                elapsedTimeSec = 100,
            ),
            nowMs = t0 + 100_000L,
        )

        // Pause, then receive split energy/elapsed frame (all motion fields null) -> must NOT arm seenZeroSincePause
        agg.onStatusPaused(true, t0 + 101_000L)
        agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = true,
                totalEnergyKcal = 50,
                elapsedTimeSec = 101,
            ),
            nowMs = t0 + 101_100L,
        )
        // Residual coast-down cadence at +1s after pause must stay paused!
        val coast = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = false,
                cadenceRpmOrSpm = 20,
            ),
            nowMs = t0 + 102_000L,
        )
        assertTrue(coast.isPaused)

        // Explicit zero motion then fresh motion resumes cleanly
        agg.ingest(
            FtmsSample(machineType = FtmsMachineType.STAIR_CLIMBER, moreData = false, cadenceRpmOrSpm = 0),
            nowMs = t0 + 102_500L,
        )
        val resumed = agg.ingest(
            FtmsSample(machineType = FtmsMachineType.STAIR_CLIMBER, moreData = false, cadenceRpmOrSpm = 70),
            nowMs = t0 + 103_000L,
        )
        org.junit.Assert.assertFalse(resumed.isPaused)

        // Non-reconnect 1-unit jitter backward dip must NOT double counters
        val jitterSnap = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = false,
                cadenceRpmOrSpm = 70,
                totalDistanceMeters = 499,
                totalEnergyKcal = 49,
                stepCount = 99,
                floorCount = 9,
                positiveElevationGainMeters = 19,
                elapsedTimeSec = 99,
            ),
            nowMs = t0 + 104_000L,
        )
        assertEquals(500, jitterSnap.totalDistanceMeters)
        assertEquals(50, jitterSnap.totalEnergyKcal)
        assertEquals(100, jitterSnap.stepCount)
        assertEquals(20, agg.snapshotSummary().totalClimbMeters)

        // Reconnect with transient zero packet BEFORE preserved counters -> 500 + 10 = 510 (not 1010!)
        agg.onReconnected()
        agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = false,
                cadenceRpmOrSpm = 70,
                totalDistanceMeters = 0,
                totalEnergyKcal = 0,
                stepCount = 0,
                floorCount = 0,
                positiveElevationGainMeters = 0,
                elapsedTimeSec = 0,
            ),
            nowMs = t0 + 105_000L,
        )
        val preservedAfterZero = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = false,
                cadenceRpmOrSpm = 70,
                totalDistanceMeters = 510,
                totalEnergyKcal = 52,
                stepCount = 105,
                floorCount = 11,
                positiveElevationGainMeters = 21,
                elapsedTimeSec = 105,
            ),
            nowMs = t0 + 106_000L,
        )
        assertEquals(510, preservedAfterZero.totalDistanceMeters)
        assertEquals(52, preservedAfterZero.totalEnergyKcal)
        assertEquals(105, preservedAfterZero.stepCount)
        assertEquals(21, agg.snapshotSummary().totalClimbMeters)

        // Second reconnect where console genuinely resets elevation/floors/distance to small positive values -> adds delta
        agg.onReconnected()
        val resetAfterReconnect = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.STAIR_CLIMBER,
                moreData = false,
                cadenceRpmOrSpm = 70,
                totalDistanceMeters = 15,
                totalEnergyKcal = 3,
                stepCount = 20,
                floorCount = 2,
                positiveElevationGainMeters = 3,
                elapsedTimeSec = 10,
            ),
            nowMs = t0 + 107_000L,
        )
        assertEquals(525, resetAfterReconnect.totalDistanceMeters)
        assertEquals(55, resetAfterReconnect.totalEnergyKcal)
        assertEquals(125, resetAfterReconnect.stepCount)
        assertEquals(24, agg.snapshotSummary().totalClimbMeters)
    }

    @Test
    fun midWorkoutAttachAnchorsSeriesToElapsedWhenDistancePositive_andAttachTimeWhenDistanceZero() {
        val baseMs = 1_700_000_000_000L
        // Case 1: Mid-workout attach with elapsed > 60s and initial distance == 0 (matches bm/e.java:197 skipping backfill)
        val zeroDistAgg = FtmsSampleAggregator("02:AA:BB:CC:00:11", FtmsMachineType.TREADMILL, baseMs)
        zeroDistAgg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 720,
                totalDistanceMeters = 0,
                elapsedTimeSec = 300,
            ),
            nowMs = baseMs + 1_000L,
        )
        val s2 = zeroDistAgg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 720,
                totalDistanceMeters = 0,
                elapsedTimeSec = 305,
            ),
            nowMs = baseMs + 6_000L,
        )
        // Initial zero distance must not lock out integrated speed distance (~2.0 m/s * 5s = 10m)
        assertEquals(10, s2.totalDistanceMeters)
        val zeroDistSummary = zeroDistAgg.snapshotSummary()
        // Anchored to attach time (seriesOriginMs = baseMs) so offsetMs starts near 1_000ms (not +300s past startTimestamp)
        assertEquals(1_000L, zeroDistSummary.paceSeries.first().offsetMs)
        assertEquals(6_000L, zeroDistSummary.paceSeries[1].offsetMs)

        // Case 2: Mid-workout attach with elapsed > 60s and positive distance (> 0) anchors series to elapsedTimeSec
        val posDistAgg = FtmsSampleAggregator("02:AA:BB:CC:00:12", FtmsMachineType.TREADMILL, baseMs)
        posDistAgg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 720,
                totalDistanceMeters = 1500,
                elapsedTimeSec = 300,
            ),
            nowMs = baseMs + 1_000L,
        )
        posDistAgg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 720,
                totalDistanceMeters = 1510,
                elapsedTimeSec = 305,
            ),
            nowMs = baseMs + 6_000L,
        )
        val posDistSummary = posDistAgg.snapshotSummary()
        assertEquals(300_000L, posDistSummary.paceSeries.first().offsetMs)
        assertEquals(305_000L, posDistSummary.paceSeries[1].offsetMs)

        // FtmsSessionRuntime.findSnapshot must NOT leak completed FTMS snapshot on null/blank ID
        val rt = io.github.homoland.ohealthconnect.hook.ftms.FtmsSessionRuntime
        rt.startSession("02:AA:BB:CC:00:99", FtmsMachineType.TREADMILL)
        rt.finishAndSnapshot("02:AA:BB:CC:00:99")
        assertNull(rt.findSnapshot(null))
        assertNull(rt.findSnapshot(""))
        assertNotNull(rt.findSnapshot("02:AA:BB:CC:00:99"))
        assertNull(rt.currentAggregator("02:AA:BB:CC:00:99"))
    }

    @Test
    fun pauseAndIdleGapsResetLastTickMs_andClimbWindowSumsArbitrarySportDataDetailBoundaries() {
        val t0 = 1_700_000_035_000L // 35s into a minute
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:22", FtmsMachineType.TREADMILL, t0)

        // Idle for 20s before belt starts moving -> must NOT integrate 5s phantom distance on first moving tick
        agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 0),
            nowMs = t0,
        )
        val firstMoving = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 1080, // 3.0 m/s
                positiveElevationGainMeters = 4,
            ),
            nowMs = t0 + 20_000L, // crosses into next minute (t0 + 20s = ...055s -> still same or next minute)
        )
        assertEquals(0, firstMoving.totalDistanceMeters)

        // Pause for 15s, resume via onStatusPaused(false) -> next moving tick must NOT integrate 5s phantom distance
        agg.onStatusPaused(true, nowMs = t0 + 21_000L)
        agg.onStatusPaused(false, nowMs = t0 + 36_000L)
        val resumedTick = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 1080,
                positiveElevationGainMeters = 9, // +5m delta at t0 + 37s
            ),
            nowMs = t0 + 37_000L,
        )
        assertEquals(0, resumedTick.totalDistanceMeters)

        // 1s later of continuous movement integrates 3m
        val nextTick = agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 1080),
            nowMs = t0 + 38_000L,
        )
        assertEquals(3, nextTick.totalDistanceMeters)

        // Verify timestamped elevation deltas sum cleanly over arbitrary SportDataDetail [start, end) windows
        val summary = agg.snapshotSummary()
        assertEquals(9, summary.totalClimbMeters)
        assertEquals(4, summary.climbMetersInWindow(t0 + 15_000L, t0 + 30_000L))
        assertEquals(5, summary.climbMetersInWindow(t0 + 30_000L, t0 + 45_000L))
        assertEquals(9, summary.climbMetersInWindow(t0, t0 + 60_000L))
    }

    @Test
    fun repeatedActiveStatusDoesNotStarveDtSec_midAttach6To60sAnchorsAttachTime_andResetAllowsSecondRun() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:33", FtmsMachineType.TREADMILL, t0)

        // Pre-start stale summary counters cleared via resetForNewRun()
        agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 0,
                totalDistanceMeters = 2500,
                elapsedTimeSec = 700,
            ),
            nowMs = t0 + 1_000L,
        )
        agg.resetForNewRun()

        // Mid-workout attach at elapsed = 45s (6..60s range -> host bm.e leaves startTimestamp at attach time)
        agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 1080, // 3.0 m/s
                elapsedTimeSec = 45,
            ),
            nowMs = t0 + 2_000L,
        )
        // Repeated onStatusPaused(false) while already running must NOT wipe lastTickMs
        agg.onStatusPaused(false, nowMs = t0 + 2_500L)
        val s2 = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 1080,
                elapsedTimeSec = 46,
            ),
            nowMs = t0 + 3_000L,
        )
        // 3.0 m/s * 1.0s = 3m integrated cleanly despite repeated onStatusPaused(false)
        assertEquals(3, s2.totalDistanceMeters)
        val summary = agg.snapshotSummary()
        // Anchored to attach time (t0), NOT shifted -45s into the past
        assertEquals(2_000L, summary.paceSeries.first().offsetMs)
        assertEquals(3_000L, summary.paceSeries[1].offsetMs)

        // Establish machine distance counter = 100m, then Stop/Reset during active connection allows a second run with smaller counters
        agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 1080,
                totalDistanceMeters = 100,
                elapsedTimeSec = 47,
            ),
            nowMs = t0 + 4_000L,
        )
        agg.onStatusReset(nowMs = t0 + 5_000L)
        agg.onStatusPaused(false, nowMs = t0 + 6_000L)
        val run2 = agg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.TREADMILL,
                moreData = false,
                speedKmhX100 = 720,
                totalDistanceMeters = 10,
                elapsedTimeSec = 5,
            ),
            nowMs = t0 + 7_000L,
        )
        assertEquals(110, run2.totalDistanceMeters)
        assertEquals(52, run2.elapsedTimeSec)
    }

    @Test
    fun qrScanFallbackHelpers_excludeFailedMacAndManagePendingQrTokens() {
        val rt = io.github.homoland.ohealthconnect.hook.ftms.FtmsSessionRuntime
        val failedMac = "02:AA:BB:CC:00:55"
        val realBleMac = "02:AA:BB:CC:00:66"
        rt.onDiscovered(
            FtmsAdvertInfo(
                mac = failedMac,
                rawName = "LF002AABBCC0055094",
                displayName = "Life Fitness 跑步机 (00:55)",
                machineType = FtmsMachineType.TREADMILL,
                vendor = FtmsVendor.LIFE_FITNESS,
                rssi = -50,
                available = true,
            ),
        )
        rt.onDiscovered(
            FtmsAdvertInfo(
                mac = realBleMac,
                rawName = "LF002AABBCC0055094",
                displayName = "Life Fitness 跑步机 (00:66)",
                machineType = FtmsMachineType.TREADMILL,
                vendor = FtmsVendor.LIFE_FITNESS,
                rssi = -60,
                available = true,
            ),
        )
        val target = FtmsQrResolver.resolve("https://halo.fitness/q?t=c&a=02AABBCC0055")!!
        // Excluding failedMac avoids retrying the exact same failing MAC
        val fallbackMatch = rt.findDiscoveredMatchForQr(target, excludeMac = failedMac)
        assertNotNull(fallbackMatch)
        assertEquals(realBleMac, fallbackMatch!!.mac)

        // Unresolved-MAC u= target registration, consumption, stale token detection, and resolved MAC handoff
        val uTarget = FtmsQrResolver.resolve("https://halo.fitness/q?t=c&u=CONSOLE5566")!!
        val pendingKey = rt.registerPendingQrTarget(uTarget)
        assertTrue(rt.isPendingQrToken(pendingKey))
        assertTrue(rt.hasPendingQrTarget(pendingKey))
        assertTrue(rt.isKnownOrActiveFtms(pendingKey))
        assertEquals(uTarget, rt.consumePendingQrTarget(pendingKey))
        org.junit.Assert.assertFalse(rt.hasPendingQrTarget(pendingKey))
        // Stale consumed QR_SCAN_* token still recognized so manager.b never passes it to getRemoteDevice
        assertTrue(rt.isPendingQrToken(pendingKey))
        // Resolved MAC overwrites QR_SCAN_* token and failed ?a= MAC for RunningActivity handoff
        assertEquals(realBleMac, rt.resolveEffectiveMac(pendingKey, realBleMac))
        assertEquals(realBleMac, rt.resolveEffectiveMac(failedMac, realBleMac))
        assertEquals(realBleMac, rt.resolveEffectiveMac(realBleMac, pendingKey))
    }

    @Test
    fun treadmillModeSelectionUpdatesSummaryBannerAndMetadata_andIgnoresNonTreadmill() {
        val t0 = 1_700_000_000_000L
        val treadmillAgg = FtmsSampleAggregator(
            mac = "02:AA:BB:CC:00:77",
            machineType = FtmsMachineType.TREADMILL,
            sessionStartMs = t0,
            initialTreadmillMode = FtmsTreadmillMode.INDOOR_WALK,
        )
        assertEquals(FtmsUuids.OPPO_INDOOR_WALK_SPORT_MODE, treadmillAgg.effectiveSportMode())
        assertEquals("室内健走", treadmillAgg.latestLiveBannerText())

        treadmillAgg.setTreadmillMode(FtmsTreadmillMode.TREADMILL_CLIMB)
        val climbSummary = treadmillAgg.snapshotSummary()
        assertEquals(FtmsUuids.OPPO_TREADMILL_CLIMB_SPORT_MODE, climbSummary.effectiveSportMode)
        val baseMeta = JSONObject().put("sportMode", 21).toString()
        val enrichedClimbMeta = JSONObject(FtmsSportPayloadBuilder.enrichTrackMetaDataJson(baseMeta, climbSummary)!!)
        assertEquals(234, enrichedClimbMeta.getInt("sportMode"))

        // Non-treadmill equipment ignores treadmill mode override
        val ellipticalAgg = FtmsSampleAggregator(
            mac = "02:AA:BB:CC:00:88",
            machineType = FtmsMachineType.CROSS_TRAINER,
            sessionStartMs = t0,
            initialTreadmillMode = FtmsTreadmillMode.INDOOR_WALK,
        )
        ellipticalAgg.setTreadmillMode(FtmsTreadmillMode.TREADMILL_CLIMB)
        assertEquals(32, ellipticalAgg.effectiveSportMode())
        assertEquals(32, ellipticalAgg.snapshotSummary().effectiveSportMode)
    }

    @Test
    fun treadmillMultiMinuteWithPause_overwritesLegacyFrequencyAndAlignsAllSeriesTimelines() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:44", FtmsMachineType.TREADMILL, t0)

        // First 90 seconds active running
        for (sec in 1..90) {
            agg.ingest(
                FtmsSample(
                    machineType = FtmsMachineType.TREADMILL,
                    moreData = false,
                    speedKmhX100 = 840, // 8.4 km/h
                    inclinePctX10 = 150, // 15.0%
                    positiveElevationGainMeters = sec / 2,
                    elapsedTimeSec = sec,
                ),
                watchHrBpm = 130 + (sec % 20),
                nowMs = t0 + sec * 1_000L,
            )
        }

        // 10 seconds paused (even with live watch HR, series stay frozen & aligned)
        agg.onStatusPaused(true, nowMs = t0 + 91_000L)
        for (sec in 91..100) {
            agg.ingest(
                FtmsSample(
                    machineType = FtmsMachineType.TREADMILL,
                    moreData = false,
                    speedKmhX100 = 0,
                    inclinePctX10 = 150,
                    positiveElevationGainMeters = 45,
                    elapsedTimeSec = sec,
                ),
                watchHrBpm = 115,
                nowMs = t0 + sec * 1_000L,
            )
        }

        // Resume for another 90 seconds (sec 101..190)
        agg.onStatusPaused(false, nowMs = t0 + 101_000L)
        for (sec in 101..190) {
            agg.ingest(
                FtmsSample(
                    machineType = FtmsMachineType.TREADMILL,
                    moreData = false,
                    speedKmhX100 = 900,
                    inclinePctX10 = 150,
                    positiveElevationGainMeters = 45 + (sec - 101) / 2,
                    elapsedTimeSec = sec,
                ),
                watchHrBpm = 145 + (sec % 15),
                nowMs = t0 + sec * 1_000L,
            )
        }

        val summary = agg.snapshotSummary()
        val expectedTimestamps = summary.paceSeries.map { it.offsetMs }
        assertEquals(180, expectedTimestamps.size)
        assertEquals(expectedTimestamps, summary.heartRateSeries.map { it.offsetMs })
        assertEquals(expectedTimestamps, summary.cadenceSeries.map { it.offsetMs })
        assertEquals(expectedTimestamps, summary.elevationMetersSeries.map { it.offsetMs })
        assertEquals(expectedTimestamps, summary.slopePct10Series.map { it.offsetMs })

        val legacyData = JSONObject()
            .put("frequency", "2,time,frequency,60000,120")
            .put("pace", "2,time,pace,60000,420")
            .toString()
        val enriched = JSONObject(FtmsSportPayloadBuilder.enrichOneTimeSportDataJson(legacyData, summary)!!)

        fun extractPairs(key: String): List<Pair<Long, Int>> {
            val tokens = enriched.getString(key).split(",")
            assertEquals("2", tokens[0])
            assertEquals("time", tokens[1])
            assertEquals(key, tokens[2])
            return (3 until tokens.size step 2).map { idx ->
                tokens[idx].toLong() to tokens[idx + 1].toInt()
            }
        }

        val pacePairs = extractPairs("pace")
        val hrPairs = extractPairs("heartRate")
        val freqPairs = extractPairs("frequency")
        val elevPairs = extractPairs("elevation")
        val slopePairs = extractPairs("treadmillSlope")

        assertEquals(180, freqPairs.size)
        assertEquals(pacePairs.map { it.first }, hrPairs.map { it.first })
        assertEquals(pacePairs.map { it.first }, freqPairs.map { it.first })
        assertEquals(pacePairs.map { it.first }, elevPairs.map { it.first })
        assertEquals(pacePairs.map { it.first }, slopePairs.map { it.first })
        assertTrue(freqPairs.last().first >= 190_000L)
    }

    @Test
    fun crossTrainerAndRower_populateRunExtraCadenceStats_andFreezeOnPause() {
        val t0 = 1_700_000_000_000L
        val elliptical = FtmsSampleAggregator("11:22:33:44:55:01", FtmsMachineType.CROSS_TRAINER, t0)
        elliptical.ingest(
            FtmsSample(machineType = FtmsMachineType.CROSS_TRAINER, moreData = false, cadenceRpmOrSpm = 120, elapsedTimeSec = 1),
            nowMs = t0 + 1_000L,
        )
        elliptical.onStatusPaused(true, nowMs = t0 + 1_500L)
        elliptical.ingest(
            FtmsSample(machineType = FtmsMachineType.CROSS_TRAINER, moreData = false, cadenceRpmOrSpm = 10, elapsedTimeSec = 2),
            nowMs = t0 + 2_000L,
        )
        elliptical.onStatusPaused(false, nowMs = t0 + 2_500L)
        elliptical.ingest(
            FtmsSample(machineType = FtmsMachineType.CROSS_TRAINER, moreData = false, cadenceRpmOrSpm = 140, elapsedTimeSec = 3),
            nowMs = t0 + 3_000L,
        )
        val ellSummary = elliptical.snapshotSummary()
        assertEquals(130, ellSummary.avgCadence)
        assertEquals(140, ellSummary.maxCadence)
        val ellMeta = JSONObject(
            FtmsSportPayloadBuilder.enrichTrackMetaDataJson(
                JSONObject().put("sportMode", 32).put("runExtra", "{\"dataSource\":1}").toString(),
                ellSummary,
            )!!,
        )
        val ellRunExtra = JSONObject(ellMeta.getString("runExtra"))
        assertEquals(130, ellRunExtra.getInt("avgEllipticalFreq"))
        assertEquals(140, ellRunExtra.getInt("maxEllipticalFreq"))

        val rower = FtmsSampleAggregator("11:22:33:44:55:02", FtmsMachineType.ROWER, t0)
        rower.ingest(
            FtmsSample(machineType = FtmsMachineType.ROWER, moreData = false, strokeRateSpm = 24, elapsedTimeSec = 1),
            nowMs = t0 + 1_000L,
        )
        rower.ingest(
            FtmsSample(machineType = FtmsMachineType.ROWER, moreData = false, strokeRateSpm = 30, elapsedTimeSec = 2),
            nowMs = t0 + 2_000L,
        )
        val rowSummary = rower.snapshotSummary()
        assertEquals(27, rowSummary.avgCadence)
        assertEquals(30, rowSummary.maxCadence)
        val rowMeta = JSONObject(
            FtmsSportPayloadBuilder.enrichTrackMetaDataJson(
                JSONObject().put("sportMode", 33).put("runExtra", "{\"dataSource\":1}").toString(),
                rowSummary,
            )!!,
        )
        val rowRunExtra = JSONObject(rowMeta.getString("runExtra"))
        assertEquals(27, rowRunExtra.getInt("avgRowingFreq"))
        assertEquals(30, rowRunExtra.getInt("maxRowingFreq"))
    }

    @Test
    fun stoppedPlusDisconnectReconnect_clearsInstantMotionAndResumesPastCoastGrace() {
        val t0 = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:55", FtmsMachineType.TREADMILL, t0)
        agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 800, elapsedTimeSec = 10),
            nowMs = t0 + 10_000L,
        )
        // Machine stops, then BLE drops before a zero-speed frame arrives
        agg.onStatusStopped(nowMs = t0 + 11_000L)
        agg.onReconnected()

        // Within 5s coast grace, residual movement stays paused
        val coast = agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 200, elapsedTimeSec = 12),
            nowMs = t0 + 12_000L,
        )
        assertTrue(coast.isPaused)
        assertEquals(0, coast.speedKmhX100)

        // Past 5s coast grace, restarted console movement without explicit STARTED_OR_RESUMED resumes cleanly
        val resumed = agg.ingest(
            FtmsSample(machineType = FtmsMachineType.TREADMILL, moreData = false, speedKmhX100 = 750, elapsedTimeSec = 2),
            nowMs = t0 + 17_000L,
        )
        org.junit.Assert.assertFalse(resumed.isPaused)
        assertEquals(750, resumed.speedKmhX100)
    }
}
