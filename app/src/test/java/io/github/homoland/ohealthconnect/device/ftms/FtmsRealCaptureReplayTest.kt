package io.github.homoland.ohealthconnect.device.ftms

import io.github.homoland.ohealthconnect.device.ftms.vendor.LifeFitnessUserDataCodec
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end deterministic replay using synthetic gym BLE captures:
 * - FTMS BLE advertisements (0x1826 Service Data 0x010100)
 * - Non-FTMS BLE neighbor devices filtered out during scanning
 * - Console QR URI (`https://halo.fitness/q?...&a=02AABBCC0008`)
 * - 300-second 1 Hz treadmill telemetry replay (Bit 0 split packets, incline, elevation, Watch HR, persistence)
 * - Multi-machine FTMS + 0x1818/0x1816 Cycling Power & CSC fallback replay
 */
class FtmsRealCaptureReplayTest {
    private data class CapturedAdv(
        val mac: String,
        val name: String?,
        val uuids: List<java.util.UUID>,
        val serviceData: ByteArray?,
        val rssi: Int,
    )

    @Test
    fun replayGymBleScanAndConsoleQr_filtersAndSortsByRssi() {
        val gymScan = listOf(
            CapturedAdv("02:AA:BB:CC:00:01", "LF002AABBCC0001128", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -80),
            CapturedAdv("02:DD:EE:FF:00:01", "BLE-Sensor-01", emptyList(), null, -96),
            CapturedAdv("02:AA:BB:CC:00:02", "LF002AABBCC0002128", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -59),
            CapturedAdv("02:DD:EE:FF:00:02", "Ambient-Beacon-A", emptyList(), null, -97),
            CapturedAdv("02:AA:BB:CC:00:03", "LF002AABBCC0003094", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -66),
            CapturedAdv("02:DD:EE:FF:00:03", "Ambient-Beacon-B", emptyList(), null, -73),
            CapturedAdv("02:DD:EE:FF:00:04", "Headset-Test", emptyList(), null, -87),
            CapturedAdv("02:AA:BB:CC:00:04", "LF002AABBCC0004094", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -70),
            CapturedAdv("02:DD:EE:FF:00:05", null, emptyList(), null, -64),
            CapturedAdv("02:AA:BB:CC:00:05", "LF002AABBCC0005128", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -63),
            CapturedAdv("02:AA:BB:CC:00:06", "LF002AABBCC0006094", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -53),
            CapturedAdv("02:AA:BB:CC:00:07", "LF002AABBCC0007128", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -67),
            CapturedAdv("02:AA:BB:CC:00:08", "LF002AABBCC0008094", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -61),
            CapturedAdv("02:AA:BB:CC:00:09", "LF002AABBCC0009128", listOf(FtmsUuids.FTMS_SERVICE), byteArrayOf(0x01, 0x01, 0x00), -68),
        )

        val discovered = gymScan.mapNotNull {
            FtmsAdvertParser.parse(it.mac, it.name, it.uuids, it.serviceData, it.rssi)
        }.sortedByDescending { it.rssi }

        assertEquals(9, discovered.size)
        assertEquals("02:AA:BB:CC:00:06", discovered[0].mac)
        assertEquals("Life Fitness 跑步机 (00:06)", discovered[0].displayName)
        assertEquals("02:AA:BB:CC:00:02", discovered[1].mac)

        val qrTarget = FtmsQrResolver.resolve(
            "https://halo.fitness/q?t=c&l=00000000-0000-4000-8000-000000000001&x=100&c=0&a=02AABBCC0008",
        )!!
        assertEquals("02:AA:BB:CC:00:08", qrTarget.mac)
        assertEquals(FtmsVendor.LIFE_FITNESS, qrTarget.vendor)
        val matched = discovered.first { it.mac == qrTarget.mac }
        assertEquals("Life Fitness 跑步机 (00:08)", matched.displayName)

        // Verify User Data payload encodings written to fb694b91
        assertArrayEquals(byteArrayOf(28, 0x00), LifeFitnessUserDataCodec.encodeAge(28))
        assertArrayEquals(byteArrayOf(0x00), LifeFitnessUserDataCodec.encodeGender(true))
        assertArrayEquals(byteArrayOf(0xE0.toByte(), 0x2E), LifeFitnessUserDataCodec.encodeWeight(60.0)) // 12000 = 0x2EE0
        assertArrayEquals(byteArrayOf(0xAF.toByte(), 0x00), LifeFitnessUserDataCodec.encodeHeight(175.0)) // 175 = 0x00AF
    }

    @Test
    fun replay300sLifeFitnessWorkout_producesConsistentRuntimeAndOneTimeSportOutputs() {
        val baseMs = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.TREADMILL, baseMs)

        var latestSnap: AggregatedRunSnapshot? = null
        for (sec in 1..300) {
            val nowMs = baseMs + sec * 1000L
            // Simulate pause during sec 121..130 via 0x2ADA pause/resume
            if (sec == 121) agg.onStatusPaused(true, nowMs)
            if (sec == 131) agg.onStatusPaused(false, nowMs)

            val paused = sec in 121..130
            val speedKmhX100 = if (paused) 0 else 900 // 9.00 km/h (2.5 m/s)
            val slopePct10 = when {
                sec <= 100 -> 10 // 1.0%
                sec <= 200 -> 50 // 5.0%
                else -> 20 // 2.0%
            }
            val elevMeters = when {
                sec <= 100 -> sec / 20
                sec <= 200 -> 5 + (sec - 100) / 8
                else -> 17 + (sec - 200) / 10
            }
            // Watch live HR ramping 111 -> 158 bpm
            val watchHr = (111 + (sec * 47) / 300).coerceIn(111, 158)

            // Alternate between Bit 0 = 0 speed/incline packet & Bit 0 = 1 split energy/elapsed packet (no distance -> integrator active!)
            val primaryFrame = buildTreadmillFrame(
                speedKmhX100 = speedKmhX100,
                inclinePct10 = slopePct10,
                posElev01m = elevMeters * 10,
                elapsedSec = sec,
            )
            val splitFrame = buildTreadmillSplitEnergyFrame(
                energyKcal = sec / 2,
                elapsedSec = sec,
            )

            val decodedPrimary = FtmsPayloadDecoder.decodeTreadmillData(primaryFrame)!!
            assertFalse(decodedPrimary.moreData)
            agg.ingest(decodedPrimary, watchHr, nowMs)

            val decodedSplit = FtmsPayloadDecoder.decodeTreadmillData(splitFrame)!!
            assertTrue(decodedSplit.moreData)
            assertNull(decodedSplit.speedKmhX100)
            latestSnap = agg.ingest(decodedSplit, watchHr, nowMs + 100L)
        }

        assertNotNull(latestSnap)
        // ~290 active seconds * 2.5 m/s = 725 m integrated distance
        assertTrue("distance=${latestSnap!!.totalDistanceMeters}", latestSnap.totalDistanceMeters in 710..740)
        assertEquals(300, latestSnap.elapsedTimeSec)
        assertEquals(158, latestSnap.heartRateBpm)
        assertEquals(150, latestSnap.totalEnergyKcal)

        val liveBanner = agg.latestLiveBannerText()!!
        assertTrue(liveBanner.contains("坡度 2.0%"))
        assertTrue(liveBanner.contains("爬升 27 m"))

        val summary = agg.snapshotSummary()
        assertEquals(158, summary.maxHeartRate)
        assertEquals(111, summary.minHeartRate)
        assertTrue(summary.avgHeartRate in 130..140)
        assertEquals(27, summary.totalClimbMeters)
        assertEquals(50, summary.maxSlopePct10)
        assertTrue((summary.avgSlopePct10 ?: 0) in 20..35)

        val sportData = JSONObject(FtmsSportPayloadBuilder.enrichOneTimeSportDataJson("{\"frequency\":\"2,time,frequency,1000,150\"}", summary)!!)
        assertTrue(sportData.has("frequency"))
        assertTrue(sportData.getString("heartRate").startsWith("2,time,heartRate,"))
        assertTrue(sportData.getString("treadmillSlope").startsWith("2,time,treadmillSlope,"))
        assertTrue(sportData.getString("elevation").startsWith("2,time,elevation,"))
        assertTrue(sportData.getString("pace").startsWith("2,time,pace,"))

        val metaJson = JSONObject(
            FtmsSportPayloadBuilder.enrichTrackMetaDataJson(
                JSONObject().put("sportMode", 21).put("runExtra", "{\"dataSource\":1}").toString(),
                summary,
            )!!,
        )
        assertEquals(27, metaJson.getInt("totalClimb"))
        assertEquals(158, metaJson.getInt("maxHeartRate"))
        val runExtra = JSONObject(metaJson.getString("runExtra"))
        assertEquals(1, runExtra.getInt("supportTreadmillSlope"))
        assertEquals(50, runExtra.getInt("maxTreadmillSlopePct10"))
    }

    @Test
    fun replayOtherCardioCategoriesAndCyclingPowerCscFallback() {
        // Cross trainer session -> sportMode 32 + ellipticalFreq
        val crossAgg = FtmsSampleAggregator("11:22:33:44:55:66", FtmsMachineType.CROSS_TRAINER, 1_700_000_000_000L)
        crossAgg.ingest(
            FtmsSample(
                machineType = FtmsMachineType.CROSS_TRAINER,
                moreData = false,
                speedKmhX100 = 650,
                totalDistanceMeters = 450,
                cadenceRpmOrSpm = 128,
                instantPowerWatts = 185,
                resistanceLevel = 8,
                elapsedTimeSec = 180,
            ),
            watchHrBpm = 144,
            nowMs = 1_700_000_002_000L,
        )
        val crossBanner = crossAgg.latestLiveBannerText()!!
        assertTrue(crossBanner.contains("椭圆机"))
        assertTrue(crossBanner.contains("185 W"))
        assertTrue(crossBanner.contains("阻力 8"))

        val crossData = JSONObject(FtmsSportPayloadBuilder.enrichOneTimeSportDataJson(null, crossAgg.snapshotSummary())!!)
        assertTrue(crossData.getString("ellipticalFreq").contains("128"))

        // Indoor bike using 0x1818 Cycling Power + 0x1816 CSC fallback
        val cpSample = FtmsPayloadDecoder.decodeCyclingPowerMeasurement(
            byteArrayOf(0x00, 0x00, 0xDC.toByte(), 0x00), // 220 W
        )!!
        assertEquals(FtmsMachineType.INDOOR_BIKE, cpSample.machineType)
        assertEquals(220, cpSample.instantPowerWatts)

        val csc1 = FtmsPayloadDecoder.decodeCscMeasurement(
            byteArrayOf(0x03, 10, 0, 0, 0, 0x00, 0x04, 5, 0, 0x00, 0x04),
            prevState = null,
        )!!
        val csc2 = FtmsPayloadDecoder.decodeCscMeasurement(
            byteArrayOf(0x03, 14, 0, 0, 0, 0x00, 0x08, 7, 0, 0x00, 0x08),
            prevState = csc1.state,
        )!!
        // 4 wheel revs * 2.105m / 1.0s = 8.42 m/s = 30.31 km/h => ~3031; 2 crank revs / (1/60 min) = 120 rpm
        assertTrue((csc2.sample.speedKmhX100 ?: 0) in 2950..3100)
        assertEquals(120, csc2.sample.cadenceRpmOrSpm)
    }

    private fun buildTreadmillFrame(
        speedKmhX100: Int,
        inclinePct10: Int,
        posElev01m: Int,
        elapsedSec: Int,
    ): ByteArray {
        // flags = 0x0418 = bit 3 (incline) | bit 4 (elev) | bit 10 (elapsed); bit 0 clear => speed present
        return byteArrayOf(
            0x18, 0x04,
            (speedKmhX100 and 0xFF).toByte(), ((speedKmhX100 ushr 8) and 0xFF).toByte(),
            (inclinePct10 and 0xFF).toByte(), ((inclinePct10 ushr 8) and 0xFF).toByte(),
            0x00, 0x00, // ramp angle
            (posElev01m and 0xFF).toByte(), ((posElev01m ushr 8) and 0xFF).toByte(),
            0x00, 0x00, // neg elev
            (elapsedSec and 0xFF).toByte(), ((elapsedSec ushr 8) and 0xFF).toByte(),
        )
    }

    private fun buildTreadmillSplitEnergyFrame(
        energyKcal: Int,
        elapsedSec: Int,
    ): ByteArray {
        // flags = 0x0481 = bit 0 (More Data, no speed) | bit 7 (energy) | bit 10 (elapsed)
        return byteArrayOf(
            0x81.toByte(), 0x04,
            (energyKcal and 0xFF).toByte(), ((energyKcal ushr 8) and 0xFF).toByte(),
            0x90.toByte(), 0x01, 0x05,
            (elapsedSec and 0xFF).toByte(), ((elapsedSec ushr 8) and 0xFF).toByte(),
        )
    }

    @Test
    fun replayLifeFitnessCapturedGattHandshake_matchesExactTenCharOrderAndAggregatorPauseReconnect() {
        val capturedWriteOrder = mutableListOf<java.util.UUID>()
        var completed = 0
        val tenUserDataChars = listOf(
            FtmsUuids.USER_FIRST_NAME,
            FtmsUuids.USER_LAST_NAME,
            FtmsUuids.USER_EMAIL,
            FtmsUuids.USER_AGE,
            FtmsUuids.USER_GENDER,
            FtmsUuids.USER_LANGUAGE,
            FtmsUuids.USER_HMAC,
            FtmsUuids.USER_MEASUREMENT_UNIT,
            FtmsUuids.USER_WEIGHT,
            FtmsUuids.USER_HEIGHT,
        )
        val presentChars = tenUserDataChars.toSet() + FtmsUuids.LF_PRESET_SUMMARY + FtmsUuids.LF_CLIENT_MESSAGE
        val capturedNotifyCccds = mutableListOf<java.util.UUID>()
        val transport = object : io.github.homoland.ohealthconnect.device.ftms.vendor.LifeFitnessGattTransport {
            override fun hasControlService(): Boolean = true
            override fun findControlNotifyUuids(): List<java.util.UUID> = listOf(
                FtmsUuids.LF_CONSOLE_NOTIFICATION,
                FtmsUuids.LF_CURRENT_STATE,
            )
            override fun enableNotificationCccd(serviceUuid: java.util.UUID, charUuid: java.util.UUID): Int {
                capturedNotifyCccds += charUuid
                return 0
            }
            override fun requestMtu(mtu: Int): Boolean = mtu == 512
            override fun hasCharacteristic(serviceUuid: java.util.UUID, charUuid: java.util.UUID): Boolean = charUuid in presentChars
            override fun writeCharacteristic(serviceUuid: java.util.UUID, charUuid: java.util.UUID, payload: ByteArray, writeType: Int): Int {
                capturedWriteOrder += charUuid
                return 0
            }
            override fun scheduleTimeout(delayMs: Long, action: () -> Unit): Any = Any()
            override fun cancelTimeout(token: Any) {}
            override fun log(message: String) {}
            override fun notifyComplete() { completed++ }
        }
        val machine = io.github.homoland.ohealthconnect.device.ftms.vendor.LifeFitnessLoginStateMachine(
            transport = transport,
            profile = io.github.homoland.ohealthconnect.device.UserProfile(age = 28, male = true, targetKg = 70.0, heightCm = 175.0),
            locale = java.util.Locale.US,
        )
        machine.start()
        machine.onMtuChanged(512, 0)
        assertEquals(listOf(FtmsUuids.LF_CONSOLE_NOTIFICATION), capturedNotifyCccds)
        machine.onDescriptorWrite(FtmsUuids.LF_CONSOLE_NOTIFICATION, 0)
        assertEquals(listOf(FtmsUuids.LF_CONSOLE_NOTIFICATION, FtmsUuids.LF_CURRENT_STATE), capturedNotifyCccds)
        machine.onDescriptorWrite(FtmsUuids.LF_CURRENT_STATE, 0)
        assertEquals(listOf(FtmsUuids.LF_CLIENT_MESSAGE), capturedWriteOrder)
        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        machine.onCharacteristicChanged(FtmsUuids.LF_CURRENT_STATE, byteArrayOf(0x07))
        repeat(11) {
            machine.onCharacteristicWrite(capturedWriteOrder.last(), 0)
        }
        assertEquals(
            listOf(FtmsUuids.LF_CLIENT_MESSAGE) + tenUserDataChars + FtmsUuids.LF_PRESET_SUMMARY + FtmsUuids.LF_CLIENT_MESSAGE,
            capturedWriteOrder,
        )
        machine.onCharacteristicWrite(FtmsUuids.LF_CLIENT_MESSAGE, 0)
        machine.onCharacteristicChanged(FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x04, 0x01))
        assertEquals(1, completed)
        assertTrue(machine.gotComplete)

        // Aggregator: Watch HR priority > Machine HR, strict pause freezes motion/pace/series, reconnect elevation accumulates
        val baseMs = 1_700_000_000_000L
        val agg = FtmsSampleAggregator("02:AA:BB:CC:00:08", FtmsMachineType.TREADMILL, baseMs)
        var lastSnap: AggregatedRunSnapshot? = null
        for (sec in 1..20) {
            val frame = buildTreadmillFrame(speedKmhX100 = 900, inclinePct10 = 50, posElev01m = sec * 2, elapsedSec = sec)
            agg.onMachineHr(145, baseMs + sec * 1000L)
            lastSnap = agg.ingest(FtmsPayloadDecoder.decodeTreadmillData(frame)!!, watchHrBpm = 152, nowMs = baseMs + sec * 1000L)
        }
        assertEquals(152, lastSnap!!.heartRateBpm)
        val prePauseDist = lastSnap.totalDistanceMeters
        val prePauseSteps = lastSnap.stepCount
        val prePauseClimb = agg.snapshotSummary().totalClimbMeters
        assertTrue(prePauseClimb >= 4)

        agg.onStatusPaused(true, baseMs + 20_500L)
        val pausePacePointsBefore = agg.snapshotSummary().paceSeries.size
        for (sec in 21..30) {
            val pausedFrame = buildTreadmillFrame(speedKmhX100 = 0, inclinePct10 = 50, posElev01m = 40, elapsedSec = sec)
            val pausedSplit = buildTreadmillSplitEnergyFrame(energyKcal = 10, elapsedSec = sec)
            agg.ingest(FtmsPayloadDecoder.decodeTreadmillData(pausedFrame)!!, watchHrBpm = 140, nowMs = baseMs + sec * 1000L)
            lastSnap = agg.ingest(FtmsPayloadDecoder.decodeTreadmillData(pausedSplit)!!, watchHrBpm = 140, nowMs = baseMs + sec * 1000L + 100L)
            assertTrue(lastSnap.isPaused)
            assertEquals(0, lastSnap.speedKmhX100)
        }
        assertEquals(prePauseDist, lastSnap!!.totalDistanceMeters)
        assertEquals(prePauseSteps, lastSnap.stepCount)
        assertEquals(pausePacePointsBefore, agg.snapshotSummary().paceSeries.size)

        // Reconnect: machine elevation counter resets to 0 then climbs +3.0m while moving again
        agg.onStatusPaused(false, baseMs + 30_500L)
        agg.onReconnected()
        for (sec in 31..41) {
            val reconnectFrame = buildTreadmillFrame(speedKmhX100 = 900, inclinePct10 = 50, posElev01m = (sec - 31) * 3, elapsedSec = sec)
            lastSnap = agg.ingest(FtmsPayloadDecoder.decodeTreadmillData(reconnectFrame)!!, watchHrBpm = 156, nowMs = baseMs + sec * 1000L)
        }
        assertFalse(lastSnap!!.isPaused)
        assertTrue(lastSnap.totalDistanceMeters > prePauseDist)
        assertEquals(prePauseClimb + 3, agg.snapshotSummary().totalClimbMeters)
    }
}
