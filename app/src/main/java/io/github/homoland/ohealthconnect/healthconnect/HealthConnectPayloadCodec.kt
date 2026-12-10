package io.github.homoland.ohealthconnect.healthconnect

import org.json.JSONArray
import org.json.JSONObject

internal data class CompanionSyncPayload(
    val scaleSamples: List<ExtractedScaleSample> = emptyList(),
    val wristTempSessions: List<WristTempSession> = emptyList(),
) {
    val isEmpty: Boolean get() = scaleSamples.isEmpty() && wristTempSessions.isEmpty()
}

internal object HealthConnectPayloadCodec {
    const val MAX_SCALE_SAMPLES = 200
    const val MAX_TEMP_SESSIONS = 100
    const val MAX_PAYLOAD_BYTES = 512 * 1024

    fun encode(payload: CompanionSyncPayload): String {
        val scalesArr = JSONArray()
        payload.scaleSamples.take(MAX_SCALE_SAMPLES).forEach { s ->
            scalesArr.put(JSONObject().apply {
                put("t", s.timestampMs)
                put("z", s.zoneOffsetSeconds)
                put("w", s.weightKg)
                s.bodyFatPct?.let { put("f", it) }
                s.heartRateBpm?.let { put("h", it) }
                s.leanBodyMassKg?.let { put("l", it) }
                s.boneMassKg?.let { put("b", it) }
                s.bodyWaterMassKg?.let { put("wa", it) }
                s.bmrKcalPerDay?.let { put("r", it) }
                s.deviceModel?.let { put("m", it) }
            })
        }
        val tempArr = JSONArray()
        payload.wristTempSessions.take(MAX_TEMP_SESSIONS).forEach { session ->
            val deltasArr = JSONArray()
            session.deltas.forEach { d ->
                deltasArr.put(JSONObject().apply {
                    put("t", d.timestampMs)
                    put("d", d.deltaCelsius)
                })
            }
            tempArr.put(JSONObject().apply {
                put("s", session.startTimeMs)
                put("e", session.endTimeMs)
                put("z", session.zoneOffsetSeconds)
                put("b", session.baselineCelsius)
                session.deviceModel?.let { put("m", it) }
                put("ds", deltasArr)
            })
        }
        return JSONObject().apply {
            put("v", 1)
            put("scales", scalesArr)
            put("temps", tempArr)
        }.toString()
    }

    fun decode(raw: String): CompanionSyncPayload {
        if (raw.isBlank() || raw.length > MAX_PAYLOAD_BYTES) return CompanionSyncPayload()
        return runCatching {
            val root = JSONObject(raw)
            val scalesArr = root.optJSONArray("scales") ?: JSONArray()
            val scales = buildList {
                val limit = minOf(scalesArr.length(), MAX_SCALE_SAMPLES)
                for (i in 0 until limit) {
                    val o = scalesArr.optJSONObject(i) ?: continue
                    val ts = o.optLong("t", -1L)
                    val weightKg = o.optDouble("w", Double.NaN)
                    if (ts <= 0L || !weightKg.isFinite() || weightKg <= 0.0 || weightKg > 500.0) continue
                    add(
                        ExtractedScaleSample(
                            timestampMs = ts,
                            zoneOffsetSeconds = o.optInt("z", 0),
                            weightKg = weightKg,
                            bodyFatPct = o.optDoubleOrNull("f"),
                            heartRateBpm = if (o.has("h")) o.optInt("h").takeIf { it in 30..240 } else null,
                            leanBodyMassKg = o.optDoubleOrNull("l"),
                            boneMassKg = o.optDoubleOrNull("b"),
                            bodyWaterMassKg = o.optDoubleOrNull("wa"),
                            bmrKcalPerDay = o.optDoubleOrNull("r"),
                            deviceModel = o.optString("m", "").trim().takeIf { it.isNotEmpty() },
                        ),
                    )
                }
            }

            val tempArr = root.optJSONArray("temps") ?: JSONArray()
            val temps = buildList {
                val limit = minOf(tempArr.length(), MAX_TEMP_SESSIONS)
                for (i in 0 until limit) {
                    val o = tempArr.optJSONObject(i) ?: continue
                    val startMs = o.optLong("s", -1L)
                    val endMs = o.optLong("e", -1L)
                    val base = o.optDouble("b", Double.NaN)
                    if (startMs <= 0L || endMs <= startMs || !base.isFinite()) continue
                    val deltasArr = o.optJSONArray("ds") ?: continue
                    val deltas = buildList {
                        for (j in 0 until deltasArr.length()) {
                            val d = deltasArr.optJSONObject(j) ?: continue
                            val dt = d.optLong("t", -1L)
                            val dv = d.optDouble("d", Double.NaN)
                            if (dt in startMs..endMs && dv.isFinite()) {
                                add(WristTempDelta(dt, dv))
                            }
                        }
                    }
                    if (deltas.isNotEmpty()) {
                        add(
                            WristTempSession(
                                startTimeMs = startMs,
                                endTimeMs = endMs,
                                zoneOffsetSeconds = o.optInt("z", 0),
                                baselineCelsius = base,
                                deltas = deltas,
                                deviceModel = o.optString("m", "").trim().takeIf { it.isNotEmpty() },
                            ),
                        )
                    }
                }
            }
            CompanionSyncPayload(scaleSamples = scales, wristTempSessions = temps)
        }.getOrDefault(CompanionSyncPayload())
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return v.takeIf { it.isFinite() }
    }
}
