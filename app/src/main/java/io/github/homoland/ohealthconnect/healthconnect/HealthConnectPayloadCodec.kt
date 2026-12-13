package io.github.homoland.ohealthconnect.healthconnect

import org.json.JSONArray
import org.json.JSONObject

internal data class CompanionSyncPayload(
    val scaleSamples: List<ExtractedScaleSample> = emptyList(),
    val wristTempSessions: List<WristTempSession> = emptyList(),
    val supersededSkinTempClientIds: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = scaleSamples.isEmpty() && wristTempSessions.isEmpty() && supersededSkinTempClientIds.isEmpty()
}

internal object HealthConnectPayloadCodec {
    const val MAX_SCALE_SAMPLES = 200
    const val MAX_TEMP_SESSIONS = 100
    const val MAX_SUPERSEDED_TEMP_IDS = 100
    const val MAX_PAYLOAD_BYTES = 512 * 1024
    const val MAX_IPC_PAYLOAD_CHARS = 180_000

    fun encode(payload: CompanionSyncPayload): String =
        encodeJson(
            payload.scaleSamples.takeLast(MAX_SCALE_SAMPLES),
            payload.wristTempSessions.takeLast(MAX_TEMP_SESSIONS),
            payload.supersededSkinTempClientIds.distinct().takeLast(MAX_SUPERSEDED_TEMP_IDS),
        )

    /**
     * Trims oldest records until the serialized JSON fits within [maxBytes] UTF-8 bytes
     * (and [maxBytes] UTF-16 chars for IPC/store `decode` bounds).
     */
    fun encodeBounded(
        payload: CompanionSyncPayload,
        maxBytes: Int = MAX_PAYLOAD_BYTES,
    ): Pair<CompanionSyncPayload, String> {
        val limit = maxBytes.coerceAtLeast(128)
        var scales = payload.scaleSamples.takeLast(MAX_SCALE_SAMPLES)
        var temps = payload.wristTempSessions.takeLast(MAX_TEMP_SESSIONS)
        var superseded = payload.supersededSkinTempClientIds.distinct().takeLast(MAX_SUPERSEDED_TEMP_IDS)
        var bounded = CompanionSyncPayload(
            scaleSamples = scales,
            wristTempSessions = temps,
            supersededSkinTempClientIds = superseded,
        )
        var encoded = encode(bounded)
        while ((encoded.length > limit || encoded.toByteArray(Charsets.UTF_8).size > limit) &&
            (superseded.isNotEmpty() || temps.isNotEmpty() || scales.isNotEmpty())
        ) {
            if (superseded.isNotEmpty()) {
                superseded = superseded.drop(1)
            } else if (temps.isNotEmpty()) {
                temps = temps.drop(1)
            } else {
                scales = scales.drop(1)
            }
            bounded = CompanionSyncPayload(
                scaleSamples = scales,
                wristTempSessions = temps,
                supersededSkinTempClientIds = superseded,
            )
            encoded = encode(bounded)
        }
        return bounded to encoded
    }

    fun encodeChunks(
        payload: CompanionSyncPayload,
        maxChars: Int = MAX_IPC_PAYLOAD_CHARS,
    ): List<String> {
        if (payload.isEmpty) return emptyList()
        val limit = maxChars.coerceAtLeast(1024)
        val scaleArr = payload.scaleSamples.map(::scaleToJson)
        val tempArr = payload.wristTempSessions.map(::tempToJson)
        val supersededIds = payload.supersededSkinTempClientIds.distinct().takeLast(MAX_SUPERSEDED_TEMP_IDS)
        val out = mutableListOf<String>()

        var curScales = JSONArray()
        var curTemps = JSONArray()
        var curSuperseded = JSONArray()

        fun flushCurrent() {
            if (curScales.length() > 0 || curTemps.length() > 0 || curSuperseded.length() > 0) {
                out += wrapArrays(curScales, curTemps, curSuperseded)
                curScales = JSONArray()
                curTemps = JSONArray()
                curSuperseded = JSONArray()
            }
        }

        for (item in scaleArr) {
            curScales.put(item)
            if ((curScales.length() > 1 || curTemps.length() > 0) &&
                (wrapArrays(curScales, curTemps, curSuperseded).length > limit || curScales.length() > MAX_SCALE_SAMPLES)
            ) {
                curScales.remove(curScales.length() - 1)
                flushCurrent()
                curScales.put(item)
            }
        }
        for (item in tempArr) {
            curTemps.put(item)
            if ((curScales.length() > 0 || curTemps.length() > 1) &&
                (wrapArrays(curScales, curTemps, curSuperseded).length > limit || curTemps.length() > MAX_TEMP_SESSIONS)
            ) {
                curTemps.remove(curTemps.length() - 1)
                flushCurrent()
                curTemps.put(item)
            }
        }
        for (id in supersededIds) {
            curSuperseded.put(id)
            if ((curScales.length() > 0 || curTemps.length() > 0 || curSuperseded.length() > 1) &&
                (wrapArrays(curScales, curTemps, curSuperseded).length > limit || curSuperseded.length() > MAX_SUPERSEDED_TEMP_IDS)
            ) {
                curSuperseded.remove(curSuperseded.length() - 1)
                flushCurrent()
                curSuperseded.put(id)
            }
        }
        flushCurrent()
        return out
    }

    private fun encodeJson(
        scales: List<ExtractedScaleSample>,
        temps: List<WristTempSession>,
        supersededTempIds: List<String> = emptyList(),
    ): String {
        val scalesArr = JSONArray()
        scales.forEach { scalesArr.put(scaleToJson(it)) }
        val tempArr = JSONArray()
        temps.forEach { tempArr.put(tempToJson(it)) }
        val supArr = JSONArray()
        supersededTempIds.forEach { supArr.put(it) }
        return wrapArrays(scalesArr, tempArr, supArr)
    }

    private fun wrapArrays(
        scalesArr: JSONArray,
        tempArr: JSONArray,
        supersededArr: JSONArray = JSONArray(),
    ): String =
        JSONObject().apply {
            put("v", 1)
            put("scales", scalesArr)
            put("temps", tempArr)
            if (supersededArr.length() > 0) {
                put("supersededTempIds", supersededArr)
            }
        }.toString()

    private fun scaleToJson(s: ExtractedScaleSample): JSONObject = JSONObject().apply {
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
    }

    private fun tempToJson(session: WristTempSession): JSONObject {
        val deltasArr = JSONArray()
        session.deltas.forEach { d ->
            deltasArr.put(JSONObject().apply {
                put("t", d.timestampMs)
                put("d", d.deltaCelsius)
            })
        }
        return JSONObject().apply {
            put("s", session.startTimeMs)
            put("e", session.endTimeMs)
            put("z", session.zoneOffsetSeconds)
            put("b", session.baselineCelsius)
            session.deviceModel?.let { put("m", it) }
            put("ds", deltasArr)
        }
    }

    fun decode(raw: String): CompanionSyncPayload = decodeOrNull(raw) ?: CompanionSyncPayload()

    /**
     * Decodes [raw] JSON payload, distinguishing valid empty payloads (`CompanionSyncPayload()`)
     * from malformed, unsupported-version, or oversized payloads (`null`).
     */
    fun decodeOrNull(raw: String): CompanionSyncPayload? {
        if (raw.isBlank()) return CompanionSyncPayload()
        if (raw.length > MAX_PAYLOAD_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            return null
        }
        return runCatching {
            val root = JSONObject(raw)
            if (root.has("v") && root.optInt("v", 1) != 1) return null
            val scalesArr = root.optJSONArray("scales") ?: JSONArray()
            val scales = buildList {
                val limit = minOf(scalesArr.length(), MAX_SCALE_SAMPLES)
                for (i in 0 until limit) {
                    val o = scalesArr.optJSONObject(i) ?: continue
                    val ts = o.optLong("t", -1L)
                    val weightKg = o.optDouble("w", Double.NaN)
                    if (ts <= 0L || !weightKg.isFinite() || weightKg <= 0.0 || weightKg > 500.0) continue
                    val zoneOffset = o.optInt("z", 0).coerceIn(-64_800, 64_800)
                    add(
                        ExtractedScaleSample(
                            timestampMs = ts,
                            zoneOffsetSeconds = zoneOffset,
                            weightKg = weightKg,
                            bodyFatPct = o.optDoubleOrNull("f")?.takeIf { it > 0.0 && it < 100.0 },
                            heartRateBpm = if (o.has("h")) o.optInt("h").takeIf { it in 30..240 } else null,
                            leanBodyMassKg = o.optDoubleOrNull("l")?.takeIf { it > 0.0 && it <= 500.0 },
                            boneMassKg = o.optDoubleOrNull("b")?.takeIf { it > 0.0 && it <= 500.0 },
                            bodyWaterMassKg = o.optDoubleOrNull("wa")?.takeIf { it > 0.0 && it <= 500.0 },
                            bmrKcalPerDay = o.optDoubleOrNull("r")?.takeIf { it in 200.0..10000.0 },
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
                            if (dt in startMs until endMs && dv.isFinite()) {
                                add(WristTempDelta(dt, dv))
                            }
                        }
                    }
                    if (deltas.isNotEmpty()) {
                        add(
                            WristTempSession(
                                startTimeMs = startMs,
                                endTimeMs = endMs,
                                zoneOffsetSeconds = o.optInt("z", 0).coerceIn(-64_800, 64_800),
                                baselineCelsius = base,
                                deltas = deltas,
                                deviceModel = o.optString("m", "").trim().takeIf { it.isNotEmpty() },
                            ),
                        )
                    }
                }
            }
            val supArr = root.optJSONArray("supersededTempIds")
            val superseded = if (supArr != null) {
                buildList {
                    val limit = minOf(supArr.length(), MAX_SUPERSEDED_TEMP_IDS)
                    for (i in 0 until limit) {
                        val id = supArr.optString(i, "").trim()
                        if (id.startsWith("ohealthconnect-skintemp-")) add(id)
                    }
                }.distinct()
            } else {
                emptyList()
            }
            CompanionSyncPayload(
                scaleSamples = scales,
                wristTempSessions = temps,
                supersededSkinTempClientIds = superseded,
            )
        }.getOrNull()
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return v.takeIf { it.isFinite() }
    }
}
