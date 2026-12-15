package io.github.homoland.ohealthconnect.healthconnect

import org.json.JSONArray
import org.json.JSONObject

internal data class ActiveCalorieEntry(
    val startMs: Long,
    val endMs: Long,
    val zoneOffsetSeconds: Int,
    val caloriesCal: Long,
    val clientRecordId: String,
    val version: Long,
)

internal data class CompanionSyncPayload(
    val scaleSamples: List<ExtractedScaleSample> = emptyList(),
    val wristTempSessions: List<WristTempSession> = emptyList(),
    val supersededSkinTempClientIds: List<String> = emptyList(),
    val activeCalories: List<ActiveCalorieEntry> = emptyList(),
    val obsoleteActiveCalIds: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = scaleSamples.isEmpty() &&
            wristTempSessions.isEmpty() &&
            supersededSkinTempClientIds.isEmpty() &&
            activeCalories.isEmpty() &&
            obsoleteActiveCalIds.isEmpty()
}

internal object HealthConnectPayloadCodec {
    const val MAX_SCALE_SAMPLES = 200
    const val MAX_TEMP_SESSIONS = 100
    const val MAX_SUPERSEDED_TEMP_IDS = 100
    const val MAX_ACTIVE_CAL_ENTRIES = 4000
    const val MAX_OBSOLETE_ACAL_IDS = 1000
    private const val MAX_CALORIES_SMALL_CAL = 1_000_000_000L
    const val MAX_PAYLOAD_BYTES = 512 * 1024
    const val MAX_IPC_PAYLOAD_CHARS = 180_000

    private const val BASE_WRAPPER_JSON = """{"v":1,"scales":[],"temps":[]}"""
    private const val HEADER_SUPERSEDED = ""","supersededTempIds":[]"""
    private const val HEADER_ACALS = ""","acals":[]"""
    private const val HEADER_OBS_ACALS = ""","obsoleteAcalIds":[]"""

    private class SerializedSection<T>(
        val items: List<T>,
        val serialized: List<String>,
        val byteLengths: IntArray,
        val optionalHeaderLen: Int,
    ) {
        var startIdx: Int = 0
        var totalChars: Int
        var totalBytes: Int

        init {
            val count = serialized.size
            if (count == 0) {
                totalChars = 0
                totalBytes = 0
            } else {
                var chars = optionalHeaderLen + (count - 1)
                var bytes = optionalHeaderLen + (count - 1)
                for (i in 0 until count) {
                    chars += serialized[i].length
                    bytes += byteLengths[i]
                }
                totalChars = chars
                totalBytes = bytes
            }
        }

        val isNotEmpty: Boolean get() = startIdx < items.size

        fun dropOldest() {
            val remaining = items.size - startIdx
            if (remaining <= 0) return
            val itemChars = serialized[startIdx].length
            val itemBytes = byteLengths[startIdx]
            if (remaining == 1) {
                totalChars -= optionalHeaderLen + itemChars
                totalBytes -= optionalHeaderLen + itemBytes
            } else {
                totalChars -= itemChars + 1
                totalBytes -= itemBytes + 1
            }
            startIdx++
        }

        fun remainingItems(): List<T> =
            if (startIdx == 0) items else items.subList(startIdx, items.size)

        fun remainingSerialized(): List<String> =
            if (startIdx == 0) serialized else serialized.subList(startIdx, serialized.size)
    }

    private fun <T> buildSection(
        items: List<T>,
        optionalHeaderLen: Int,
        serialize: (T) -> String,
    ): SerializedSection<T> {
        val serialized = items.map(serialize)
        val byteLengths = IntArray(serialized.size) { idx ->
            serialized[idx].toByteArray(Charsets.UTF_8).size
        }
        return SerializedSection(items, serialized, byteLengths, optionalHeaderLen)
    }

    private fun appendJoined(sb: StringBuilder, items: List<String>) {
        for (i in items.indices) {
            if (i > 0) sb.append(',')
            sb.append(items[i])
        }
    }

    private fun assembleJson(
        scales: List<String>,
        temps: List<String>,
        superseded: List<String>,
        acals: List<String>,
        obsAcals: List<String>,
    ): String {
        fun extraLen(headerLen: Int, list: List<String>): Int {
            if (list.isEmpty()) return 0
            var total = headerLen + (list.size - 1)
            for (s in list) total += s.length
            return total
        }
        val sb = StringBuilder(
            BASE_WRAPPER_JSON.length +
                extraLen(0, scales) +
                extraLen(0, temps) +
                extraLen(HEADER_SUPERSEDED.length, superseded) +
                extraLen(HEADER_ACALS.length, acals) +
                extraLen(HEADER_OBS_ACALS.length, obsAcals),
        )
        sb.append("""{"v":1,"scales":[""")
        appendJoined(sb, scales)
        sb.append("""],"temps":[""")
        appendJoined(sb, temps)
        sb.append(']')
        if (superseded.isNotEmpty()) {
            sb.append(""","supersededTempIds":[""")
            appendJoined(sb, superseded)
            sb.append(']')
        }
        if (acals.isNotEmpty()) {
            sb.append(""","acals":[""")
            appendJoined(sb, acals)
            sb.append(']')
        }
        if (obsAcals.isNotEmpty()) {
            sb.append(""","obsoleteAcalIds":[""")
            appendJoined(sb, obsAcals)
            sb.append(']')
        }
        sb.append('}')
        return sb.toString()
    }

    fun encode(payload: CompanionSyncPayload): String =
        encodeJson(
            payload.scaleSamples.takeLast(MAX_SCALE_SAMPLES),
            payload.wristTempSessions.takeLast(MAX_TEMP_SESSIONS),
            payload.supersededSkinTempClientIds.distinct().takeLast(MAX_SUPERSEDED_TEMP_IDS),
            payload.activeCalories.takeLast(MAX_ACTIVE_CAL_ENTRIES),
            payload.obsoleteActiveCalIds.distinct().takeLast(MAX_OBSOLETE_ACAL_IDS),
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
        val scaleSec = buildSection(payload.scaleSamples.takeLast(MAX_SCALE_SAMPLES), 0) { scaleToJson(it).toString() }
        val tempSec = buildSection(payload.wristTempSessions.takeLast(MAX_TEMP_SESSIONS), 0) { tempToJson(it).toString() }
        val supSec = buildSection(
            payload.supersededSkinTempClientIds.distinct().takeLast(MAX_SUPERSEDED_TEMP_IDS),
            HEADER_SUPERSEDED.length,
        ) { JSONObject.quote(it) }
        val acalSec = buildSection(payload.activeCalories.takeLast(MAX_ACTIVE_CAL_ENTRIES), HEADER_ACALS.length) {
            activeCalToJson(it).toString()
        }
        val obsAcalSec = buildSection(
            payload.obsoleteActiveCalIds.distinct().takeLast(MAX_OBSOLETE_ACAL_IDS),
            HEADER_OBS_ACALS.length,
        ) { JSONObject.quote(it) }

        fun totalChars(): Int =
            BASE_WRAPPER_JSON.length +
                scaleSec.totalChars + tempSec.totalChars + supSec.totalChars + acalSec.totalChars + obsAcalSec.totalChars

        fun totalBytes(): Int =
            BASE_WRAPPER_JSON.length +
                scaleSec.totalBytes + tempSec.totalBytes + supSec.totalBytes + acalSec.totalBytes + obsAcalSec.totalBytes

        while ((totalChars() > limit || totalBytes() > limit) &&
            (acalSec.isNotEmpty || obsAcalSec.isNotEmpty || supSec.isNotEmpty || tempSec.isNotEmpty || scaleSec.isNotEmpty)
        ) {
            when {
                acalSec.isNotEmpty -> acalSec.dropOldest()
                obsAcalSec.isNotEmpty -> obsAcalSec.dropOldest()
                supSec.isNotEmpty -> supSec.dropOldest()
                tempSec.isNotEmpty -> tempSec.dropOldest()
                else -> scaleSec.dropOldest()
            }
        }
        val bounded = CompanionSyncPayload(
            scaleSamples = scaleSec.remainingItems().toList(),
            wristTempSessions = tempSec.remainingItems().toList(),
            supersededSkinTempClientIds = supSec.remainingItems().toList(),
            activeCalories = acalSec.remainingItems().toList(),
            obsoleteActiveCalIds = obsAcalSec.remainingItems().toList(),
        )
        val encoded = assembleJson(
            scales = scaleSec.remainingSerialized(),
            temps = tempSec.remainingSerialized(),
            superseded = supSec.remainingSerialized(),
            acals = acalSec.remainingSerialized(),
            obsAcals = obsAcalSec.remainingSerialized(),
        )
        return bounded to encoded
    }

    fun encodeChunks(
        payload: CompanionSyncPayload,
        maxChars: Int = MAX_IPC_PAYLOAD_CHARS,
    ): List<String> {
        if (payload.isEmpty) return emptyList()
        val limit = maxChars.coerceAtLeast(1024)
        val supersededStrs = payload.supersededSkinTempClientIds.distinct().map { JSONObject.quote(it) }
        val obsoleteAcalStrs = payload.obsoleteActiveCalIds.distinct().map { JSONObject.quote(it) }
        val acalStrs = payload.activeCalories.map { activeCalToJson(it).toString() }
        val tempStrs = payload.wristTempSessions.map { tempToJson(it).toString() }
        val scaleStrs = payload.scaleSamples.map { scaleToJson(it).toString() }
        val out = mutableListOf<String>()

        val curScales = mutableListOf<String>()
        val curTemps = mutableListOf<String>()
        val curSuperseded = mutableListOf<String>()
        val curAcals = mutableListOf<String>()
        val curObsAcals = mutableListOf<String>()
        var curLen = BASE_WRAPPER_JSON.length
        var curItems = 0

        fun flushCurrent() {
            if (curItems > 0) {
                out += assembleJson(curScales, curTemps, curSuperseded, curAcals, curObsAcals)
                curScales.clear()
                curTemps.clear()
                curSuperseded.clear()
                curAcals.clear()
                curObsAcals.clear()
                curLen = BASE_WRAPPER_JSON.length
                curItems = 0
            }
        }

        fun appendChunked(
            items: List<String>,
            target: MutableList<String>,
            optionalHeaderLen: Int,
            maxPerChunk: Int,
        ) {
            for (item in items) {
                var addedLen = (if (target.isEmpty()) optionalHeaderLen else 1) + item.length
                if (curItems > 0 && (curLen + addedLen > limit || target.size >= maxPerChunk)) {
                    flushCurrent()
                    addedLen = optionalHeaderLen + item.length
                }
                target.add(item)
                curLen += addedLen
                curItems++
            }
        }

        // Emit deletes before inserts so partial multi-chunk failures never leave stale daily entries alongside inserts.
        appendChunked(supersededStrs, curSuperseded, HEADER_SUPERSEDED.length, MAX_SUPERSEDED_TEMP_IDS)
        appendChunked(obsoleteAcalStrs, curObsAcals, HEADER_OBS_ACALS.length, MAX_OBSOLETE_ACAL_IDS)
        appendChunked(acalStrs, curAcals, HEADER_ACALS.length, MAX_ACTIVE_CAL_ENTRIES)
        appendChunked(tempStrs, curTemps, 0, MAX_TEMP_SESSIONS)
        appendChunked(scaleStrs, curScales, 0, MAX_SCALE_SAMPLES)
        flushCurrent()
        return out
    }

    private fun encodeJson(
        scales: List<ExtractedScaleSample>,
        temps: List<WristTempSession>,
        supersededTempIds: List<String> = emptyList(),
        activeCalories: List<ActiveCalorieEntry> = emptyList(),
        obsoleteActiveCalIds: List<String> = emptyList(),
    ): String {
        val scalesArr = JSONArray()
        scales.forEach { scalesArr.put(scaleToJson(it)) }
        val tempArr = JSONArray()
        temps.forEach { tempArr.put(tempToJson(it)) }
        val supArr = JSONArray()
        supersededTempIds.forEach { supArr.put(it) }
        val acalArr = JSONArray()
        activeCalories.forEach { acalArr.put(activeCalToJson(it)) }
        val obsAcalArr = JSONArray()
        obsoleteActiveCalIds.forEach { obsAcalArr.put(it) }
        return wrapArrays(scalesArr, tempArr, supArr, acalArr, obsAcalArr)
    }

    private fun wrapArrays(
        scalesArr: JSONArray,
        tempArr: JSONArray,
        supersededArr: JSONArray = JSONArray(),
        acalArr: JSONArray = JSONArray(),
        obsAcalArr: JSONArray = JSONArray(),
    ): String =
        JSONObject().apply {
            put("v", 1)
            put("scales", scalesArr)
            put("temps", tempArr)
            if (supersededArr.length() > 0) {
                put("supersededTempIds", supersededArr)
            }
            if (acalArr.length() > 0) {
                put("acals", acalArr)
            }
            if (obsAcalArr.length() > 0) {
                put("obsoleteAcalIds", obsAcalArr)
            }
        }.toString()

    private fun activeCalToJson(entry: ActiveCalorieEntry): JSONObject = JSONObject().apply {
        put("s", entry.startMs)
        put("e", entry.endMs)
        put("z", entry.zoneOffsetSeconds)
        put("c", entry.caloriesCal)
        put("id", entry.clientRecordId)
        put("v", entry.version)
    }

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
            val acalsArr = root.optJSONArray("acals")
            val activeCalories = if (acalsArr != null) {
                buildList {
                    val limit = minOf(acalsArr.length(), MAX_ACTIVE_CAL_ENTRIES)
                    for (i in 0 until limit) {
                        val o = acalsArr.optJSONObject(i) ?: continue
                        val startMs = o.optLong("s", -1L)
                        val endMs = o.optLong("e", -1L)
                        val cal = o.optLong("c", -1L)
                        val clientId = o.optString("id", "").trim()
                        if (startMs <= 0L || endMs <= startMs || cal !in 1L..MAX_CALORIES_SMALL_CAL || clientId.isEmpty()) {
                            continue
                        }
                        val zoneOffset = o.optInt("z", 0).coerceIn(-64_800, 64_800)
                        val version = o.optLong("v", endMs).coerceAtLeast(1L)
                        add(
                            ActiveCalorieEntry(
                                startMs = startMs,
                                endMs = endMs,
                                zoneOffsetSeconds = zoneOffset,
                                caloriesCal = cal,
                                clientRecordId = clientId,
                                version = version,
                            ),
                        )
                    }
                }
            } else {
                emptyList()
            }
            val obsAcalArr = root.optJSONArray("obsoleteAcalIds")
            val obsoleteAcals = if (obsAcalArr != null) {
                buildList {
                    val limit = minOf(obsAcalArr.length(), MAX_OBSOLETE_ACAL_IDS)
                    for (i in 0 until limit) {
                        val id = obsAcalArr.optString(i, "").trim()
                        if (id.startsWith("ohealthconnect-acal-")) add(id)
                    }
                }.distinct()
            } else {
                emptyList()
            }
            CompanionSyncPayload(
                scaleSamples = scales,
                wristTempSessions = temps,
                supersededSkinTempClientIds = superseded,
                activeCalories = activeCalories,
                obsoleteActiveCalIds = obsoleteAcals,
            )
        }.getOrNull()
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return v.takeIf { it.isFinite() }
    }
}
