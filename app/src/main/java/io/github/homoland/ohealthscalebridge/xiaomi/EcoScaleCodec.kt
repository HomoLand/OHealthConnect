package io.github.homoland.ohealthscalebridge.xiaomi

import io.github.homoland.ohealthscalebridge.device.EightElectrodeMetrics
import io.github.homoland.ohealthscalebridge.device.MeasurementRecord
import io.github.homoland.ohealthscalebridge.device.SegmentMetrics
import org.json.JSONArray
import org.json.JSONObject

internal object EcoScaleCodec {
    fun encodeRecords(records: List<MeasurementRecord>): String {
        val arr = JSONArray()
        for (record in records) {
            val obj = JSONObject()
                .put("ts", record.timestampEpochSeconds)
                .put("w", record.weightKg)
            record.heartRateBpm?.let { obj.put("hr", it) }
            record.eightElectrode?.let { eight ->
                obj.put("e", JSONObject().apply {
                    eight.bmi?.let { put("bmi", it) }
                    eight.bodyFatPercent?.let { put("bfp", it) }
                    eight.fatMassKg?.let { put("bfm", it) }
                    eight.muscleMassKg?.let { put("slm", it) }
                    eight.muscleRate?.let { put("slp", it) }
                    eight.skeletalMuscleMassKg?.let { put("smm", it) }
                    eight.smi?.let { put("smi", it) }
                    eight.waterPercent?.let { put("bwp", it) }
                    eight.waterMassKg?.let { put("bwm", it) }
                    eight.proteinPercent?.let { put("pp", it) }
                    eight.boneMassKg?.let { put("bmc", it) }
                    eight.boneRate?.let { put("bmcp", it) }
                    eight.visceralFat?.let { put("vfl", it) }
                    eight.bmr?.let { put("bmr", it) }
                    eight.metabolicAge?.let { put("ma", it) }
                    eight.bodyScore?.let { put("sbc", it) }
                    eight.waistHipRatio?.let { put("whr", it) }
                    eight.fatFreeMassKg?.let { put("ffm", it) }
                    eight.bodyType?.let { put("bt", it) }
                    putSegment(this, "la", eight.leftArm)
                    putSegment(this, "ra", eight.rightArm)
                    putSegment(this, "tr", eight.trunk)
                    putSegment(this, "ll", eight.leftLeg)
                    putSegment(this, "rl", eight.rightLeg)
                })
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    fun decodeRecords(jsonText: String): List<MeasurementRecord> {
        val arr = JSONArray(jsonText)
        val out = ArrayList<MeasurementRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val ts = obj.optLong("ts", 0L)
            val weight = obj.optDouble("w", 0.0)
            if (ts <= 0L || !weight.isFinite() || weight <= 0.0) continue
            val hr = if (obj.has("hr") && !obj.isNull("hr")) obj.optInt("hr").takeIf { it > 0 } else null
            val eight = obj.optJSONObject("e")?.let { e ->
                EightElectrodeMetrics(
                    bmi = optPos(e, "bmi"),
                    bodyFatPercent = optPos(e, "bfp"),
                    fatMassKg = optPos(e, "bfm"),
                    muscleMassKg = optPos(e, "slm"),
                    muscleRate = optPos(e, "slp"),
                    skeletalMuscleMassKg = optPos(e, "smm"),
                    smi = optPos(e, "smi"),
                    waterPercent = optPos(e, "bwp"),
                    waterMassKg = optPos(e, "bwm"),
                    proteinPercent = optPos(e, "pp"),
                    boneMassKg = optPos(e, "bmc"),
                    boneRate = optPos(e, "bmcp"),
                    visceralFat = optPos(e, "vfl"),
                    bmr = optPosInt(e, "bmr"),
                    metabolicAge = optPosInt(e, "ma"),
                    bodyScore = optPos(e, "sbc"),
                    waistHipRatio = optPos(e, "whr"),
                    fatFreeMassKg = optPos(e, "ffm"),
                    bodyType = optPosInt(e, "bt"),
                    leftArm = readSegment(e.optJSONObject("la")),
                    rightArm = readSegment(e.optJSONObject("ra")),
                    trunk = readSegment(e.optJSONObject("tr")),
                    leftLeg = readSegment(e.optJSONObject("ll")),
                    rightLeg = readSegment(e.optJSONObject("rl")),
                )
            }
            out += MeasurementRecord(ts, weight, null, heartRateBpm = hr, eightElectrode = eight)
        }
        return out
    }

    private fun putSegment(parent: JSONObject, key: String, seg: SegmentMetrics) {
        if (!seg.hasAny()) return
        parent.put(key, JSONObject().apply {
            seg.muscleMassKg?.let { put("m", it) }
            seg.muscleRate?.let { put("mr", it) }
            seg.fatMassKg?.let { put("f", it) }
            seg.fatRate?.let { put("fr", it) }
        })
    }

    private fun readSegment(obj: JSONObject?): SegmentMetrics = if (obj == null) {
        SegmentMetrics()
    } else {
        SegmentMetrics(
            muscleMassKg = optPos(obj, "m"),
            muscleRate = optPos(obj, "mr"),
            fatMassKg = optPos(obj, "f"),
            fatRate = optPos(obj, "fr"),
        )
    }

    private fun optPos(obj: JSONObject, key: String): Double? =
        if (obj.has(key) && !obj.isNull(key)) obj.optDouble(key).takeIf { it.isFinite() && it > 0.0 } else null

    private fun optPosInt(obj: JSONObject, key: String): Int? =
        if (obj.has(key) && !obj.isNull(key)) obj.optInt(key).takeIf { it > 0 } else null
}
