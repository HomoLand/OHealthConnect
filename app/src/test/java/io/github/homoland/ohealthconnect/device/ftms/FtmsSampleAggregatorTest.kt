package io.github.homoland.ohealthconnect.device.ftms

import org.json.JSONObject
import org.junit.Assert.assertEquals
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
                instantPaceSecPerKm = 12, // strict FTMS 0.1 km/min raw unit (2 * 6)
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
}
