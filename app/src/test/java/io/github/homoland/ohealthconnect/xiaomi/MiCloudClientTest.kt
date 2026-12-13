package io.github.homoland.ohealthconnect.xiaomi

import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MiCloudClientTest {
    private val session = MiHomeSession("1", "", "fixture", "", "cn", 0)
    private fun devices(model: String = "yunmai.scales.ms104") = JSONObject("""{"device_info":[{"did":"blt.fixture","mac":"aa:bb:cc:dd:ee:ff","name":"测试秤","model":"$model"}]}""")
    @Test fun queriesOwnedAndSharedHomesDeduplicatesAndFiltersModels() {
        val calls = mutableListOf<String>()
        val client = MiCloudClient(session, transport = { path, data ->
            calls += path
            when (path) {
                "/v2/homeroom/gethome" -> JSONObject("""{"homelist":[{"id":123}]}""")
                "/v2/user/get_device_cnt" -> JSONObject("""{"share":{"share_family":[{"home_id":456,"home_owner":2}]}}""")
                "/v2/home/home_device_list" -> if (data.getLong("home_id") == 123L) devices() else devices("unknown.scales.x999")
                else -> error("Unexpected endpoint")
            }
        })
        val found = client.devices()
        assertEquals(1, found.size); assertEquals("AA:BB:CC:DD:EE:FF", found.single().mac); assertEquals(XiaomiModels.S400, found.single().model)
        assertEquals(2, calls.count { it == "/v2/home/home_device_list" })
    }
    @Test fun cancelledSyncDoesNotCallCloud() {
        val client = MiCloudClient(session, cancelled = { true }, transport = { _, _ -> error("Must not call") })
        try { client.devices(); fail() } catch (e: MiHomeFailure) { assertEquals("CANCELLED", e.code) }
    }
    @Test fun repeatedPaginationCursorTerminatesInsteadOfLooping() {
        var pages = 0
        val client = MiCloudClient(session, transport = { path, _ -> when (path) {
            "/v2/homeroom/gethome" -> JSONObject("""{"homelist":[{"id":123}]}""")
            "/v2/user/get_device_cnt" -> JSONObject()
            else -> { pages++; devices().put("has_more", true).put("next_start_did", "same") }
        } })
        try { client.devices(); fail() } catch (e: MiHomeFailure) { assertEquals("LIST_LIMIT", e.code); assertEquals(2, pages) }
    }
    @Test fun beaconKeyIsNotTheDeviceTokenAndRequiresExactLength() {
        val device = MiCloudDevice("blt.fixture", "AA:BB:CC:DD:EE:FF", "秤", XiaomiModels.S400)
        val valid = MiCloudClient(session, transport = { path, data ->
            assertEquals("/v2/device/blt_get_beaconkey", path); assertEquals(device.did, data.getString("did")); assertEquals(1, data.getInt("pdid"))
            JSONObject().put("beaconkey", "000102030405060708090a0b0c0d0e0f")
        }).beaconKey(device)
        assertArrayEquals(ByteArray(16) { it.toByte() }, valid)
        for (result in listOf(JSONObject().put("token", "000102030405060708090a0b0c0d0e0f"), JSONObject().put("beaconkey", "abcd"))) {
            try { MiCloudClient(session, transport = { _, _ -> result }).beaconKey(device); fail() } catch (e: MiHomeFailure) { assertEquals("KEY_UNAVAILABLE", e.code) }
        }
    }
    @Test fun ecoScaleHistoryParsesS800EightElectrodeJsonAndLarmTypo() {
        val payload = JSONObject()
            .put("weight", "63.15")
            .put("bmi", "20.8")
            .put("bfp", "16.5")
            .put("bfm", "10.4")
            .put("slm", "49.8")
            .put("slp", "78.9")
            .put("smm", "28.6")
            .put("smi", "7.2")
            .put("bwp", "61.8")
            .put("bwm", "39.0")
            .put("pp", "16.3")
            .put("bmc", "2.9")
            .put("bmcp", "4.6")
            .put("vfl", "4.0")
            .put("bmr", "1508")
            .put("ma", "35")
            .put("sbc", "79.0")
            .put("whr", "0.8")
            .put("ffm", "52.7")
            .put("bt", "4")
            .put("heartRate", "76")
            .put("lam", "2.6").put("lam_p", "80.0").put("larm", "1.1").put("lafm_p", "181.3")
            .put("ram", "2.7").put("ram_p", "83.1").put("rafm", "1.1").put("rafm_p", "181.3")
            .put("tm", "23.6").put("tm_p", "91.1").put("tfm", "8.8").put("tfm_p", "206.3")
            .put("llm", "8.7").put("llm_p", "96.3").put("llfm", "2.7").put("llfm_p", "155.3")
            .put("rlm", "8.7").put("rlm_p", "96.3").put("rlfm", "2.7").put("rlfm_p", "155.3")
            .toString()
        val weightOnly = JSONObject().put("weight", "62.0").put("bmi", "0").put("bfp", "0").toString()
        val client = MiCloudClient(session, transport = { path, data ->
            assertEquals("/eco/scale/getData", path)
            assertEquals("xiaomi.scales.ms116", data.getString("model"))
            JSONObject().put("list", org.json.JSONArray()
                .put(JSONObject().put("createTime", 1700000000123L).put("data", payload))
                .put(JSONObject().put("createTime", 1700000100L).put("data", weightOnly)))
        })
        val records = client.ecoScaleHistory(XiaomiModels.S800, 0L, 20)
        assertEquals(2, records.size)
        val full = records[0]
        assertEquals(1700000000L, full.timestampEpochSeconds)
        assertEquals(63.15, full.weightKg, 0.001)
        assertEquals(76, full.heartRateBpm)
        val e = full.eightElectrode!!
        assertEquals(16.5, e.bodyFatPercent!!, 0.01)
        assertEquals(28.6, e.skeletalMuscleMassKg!!, 0.01)
        assertEquals(1.1, e.leftArm.fatMassKg!!, 0.01)
        assertEquals(23.6, e.trunk.muscleMassKg!!, 0.01)
        assertEquals(62.0, records[1].weightKg, 0.001)
        assertNull(records[1].eightElectrode)
    }

    @Test fun ecoScaleHistoryParsesMs3001RecordListAndDerivesRates() {
        val item = JSONObject()
            .put("createTime", 1700000200L)
            .put("weight", 64.0)
            .put("heartRate", 72)
            .put("bmi", 21.0)
            .put("bodyFatRate", 18.0)
            .put("fatMass", 11.52)
            .put("muscleMass", 49.0)
            .put("boneMass", 3.2)
            .put("moistureRate", 60.0)
            .put("bodyMoistureMass", 38.4)
            .put("proteinMass", 10.24)
            .put("limbsSkeletalMuscleIndex", 7.3)
            .put("visceralFat", 5)
            .put("basalMetabolism", 1520.0)
            .put("bodyAge", 30)
            .put("bodyScore", 84)
            .put("whr", 0.81)
            .put("somatotype", 3)
            .put("leftUpperLimbMuscleMass", 2.5)
            .put("leftUpperLimbFatMass", 0.9)
            .put("rightUpperLimbMuscleMass", 2.6)
            .put("rightUpperLimbFatMass", 0.9)
            .put("trunkMuscleMass", 23.0)
            .put("trunkFatMass", 6.2)
            .put("leftLowerLimbMuscleMass", 8.5)
            .put("leftLowerLimbFatMass", 2.1)
            .put("rightLowerLimbMuscleMass", 8.6)
            .put("rightLowerLimbFatMass", 2.1)
        val client = MiCloudClient(session, transport = { path, data ->
            assertEquals("/eco/scale/record/list", path)
            assertEquals("1", data.getString("accountId"))
            JSONObject().put("list", org.json.JSONArray().put(item))
        })
        val records = client.ecoScaleHistory(XiaomiModels.MS3001, 0L, 10)
        assertEquals(1, records.size)
        val r = records.single()
        assertEquals(1700000200L, r.timestampEpochSeconds)
        assertEquals(64.0, r.weightKg, 0.001)
        assertEquals(72, r.heartRateBpm)
        val e = r.eightElectrode!!
        assertEquals(18.0, e.bodyFatPercent!!, 0.01)
        assertEquals(16.0, e.proteinPercent!!, 0.01)
        assertEquals(49.0 / 64.0 * 100.0, e.muscleRate!!, 0.01)
        assertEquals(3.2 / 64.0 * 100.0, e.boneRate!!, 0.01)
        assertEquals(52.48, e.fatFreeMassKg!!, 0.01)
        assertEquals(2.5, e.leftArm.muscleMassKg!!, 0.01)
        assertEquals(6.2, e.trunk.fatMassKg!!, 0.01)
    }

    @Test fun ecoScaleHistoryFallsBackToMs3001LatestReportWhenListIsEmpty() {
        val report = JSONObject()
            .put("base", JSONObject().put("data", "65.5").put("createTime", 1700000500000L))
            .put("bodyScore", org.json.JSONArray().put(JSONObject().put("data", "86")))
            .put("bodyComposition", org.json.JSONArray()
                .put(JSONObject().put("index", "bmi").put("data", "21.4"))
                .put(JSONObject().put("index", "bodyFatRate").put("data", "17.5"))
                .put(JSONObject().put("index", "fatMass").put("data", "11.46"))
                .put(JSONObject().put("index", "muscleMass").put("data", "50.5"))
                .put(JSONObject().put("index", "moistureRate").put("data", "61.0"))
                .put(JSONObject().put("index", "boneMass").put("data", "3.1"))
                .put(JSONObject().put("index", "proteinMass").put("data", "10.5"))
                .put(JSONObject().put("index", "visceralFat").put("data", "4"))
                .put(JSONObject().put("index", "basalMetabolism").put("data", "1560"))
                .put(JSONObject().put("index", "bpm").put("data", "70")))
            .put("fatAnalysis", org.json.JSONArray()
                .put(JSONObject().put("index", "leftUpperLimbFatMass").put("data", "0.8").put("grade", -1))
                .put(JSONObject().put("index", "trunkFatMass").put("data", "5.8").put("grade", "HIGH")))
            .put("muscleAnalysis", org.json.JSONArray()
                .put(JSONObject().put("index", "leftUpperLimbMuscleMass").put("data", "2.7").put("grade", 0))
                .put(JSONObject().put("index", "trunkMuscleMass").put("data", "24.1").put("level", "优秀")))
        val calls = mutableListOf<String>()
        val client = MiCloudClient(session, transport = { path, _ ->
            calls += path
            when (path) {
                "/eco/scale/record/list" -> JSONObject().put("list", org.json.JSONArray())
                "/eco/scale/getData" -> JSONObject().put("list", org.json.JSONArray())
                "/eco/scale/record/lastestReport" -> report
                else -> error("Unexpected endpoint: $path")
            }
        })
        val records = client.ecoScaleHistory(XiaomiModels.MS3001, 0L, 10)
        assertEquals(listOf("/eco/scale/record/list", "/eco/scale/getData", "/eco/scale/record/lastestReport"), calls)
        assertEquals(1, records.size)
        val r = records.single()
        assertEquals(65.5, r.weightKg, 0.001)
        assertEquals(70, r.heartRateBpm)
        assertEquals(86.0, r.eightElectrode!!.bodyScore!!, 0.01)
        assertEquals(2.7, r.eightElectrode!!.leftArm.muscleMassKg!!, 0.01)
        assertEquals(100.0, r.eightElectrode!!.leftArm.muscleRate!!, 0.01)
        assertEquals(70.0, r.eightElectrode!!.leftArm.fatRate!!, 0.01)
        assertEquals(5.8, r.eightElectrode!!.trunk.fatMassKg!!, 0.01)
        assertEquals(125.0, r.eightElectrode!!.trunk.muscleRate!!, 0.01)
        assertEquals(170.0, r.eightElectrode!!.trunk.fatRate!!, 0.01)
    }

    @Test fun ecoScaleRecordMapsSignedSegmentLevelsWhenRateMissingOrWeightShare() {
        val item = JSONObject()
            .put("createTime", 1700000600L)
            .put("weight", 64.0)
            .put("lam", 2.5).put("lam_p", 3.9).put("lam_s", -1)
            .put("lafm", 0.9).put("lafm_s", 1)
            .put("tm", 23.0).put("tm_s", 0)
        val parsed = MiCloudClient.parseEcoScaleRecord(item)!!
        val e = parsed.eightElectrode!!
        assertEquals(70.0, e.leftArm.muscleRate!!, 0.01)
        assertEquals(170.0, e.leftArm.fatRate!!, 0.01)
        assertEquals(100.0, e.trunk.muscleRate!!, 0.01)
    }

    @Test fun ms3001PropagatesSessionExpiredWithoutSwallowing() {
        val client = MiCloudClient(session, transport = { _, _ ->
            throw MiHomeFailure("SESSION_EXPIRED", "会话过期")
        })
        try {
            client.ecoScaleHistory(XiaomiModels.MS3001, 0L, 10)
            fail("Expected SESSION_EXPIRED")
        } catch (e: MiHomeFailure) {
            assertEquals("SESSION_EXPIRED", e.code)
        }
    }

    @Test fun ms3001ReturnsEmptyListWhenPrimaryQuerySucceedsEmptyAndFallbacksError() {
        val client = MiCloudClient(session, transport = { path, _ ->
            when (path) {
                "/eco/scale/record/list" -> JSONObject().put("list", org.json.JSONArray())
                else -> throw MiHomeFailure("API_ERROR", "临时错误")
            }
        })
        assertTrue(client.ecoScaleHistory(XiaomiModels.MS3001, 0L, 10).isEmpty())
    }
}
