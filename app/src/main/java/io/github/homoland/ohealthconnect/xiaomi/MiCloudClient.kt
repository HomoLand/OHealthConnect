package io.github.homoland.ohealthconnect.xiaomi

import io.github.homoland.ohealthconnect.BridgeConstants

import io.github.homoland.ohealthconnect.device.EightElectrodeMetrics
import io.github.homoland.ohealthconnect.device.MeasurementRecord
import io.github.homoland.ohealthconnect.device.SegmentMetrics
import io.github.homoland.ohealthconnect.device.xiaomi.SegmentLevelMapper
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal data class MiCloudDevice(val did: String, val mac: String, val name: String, val model: String)

internal object MiCloudCrypto {
    fun nonce(millis: Long, random: ByteArray): String {
        require(random.size == 8)
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(12).put(random).putInt((millis / 60000).toInt()).array())
    }
    fun signedNonce(security: String, nonce: String): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(Base64.getDecoder().decode(security) + Base64.getDecoder().decode(nonce))
    fun rc4(key: ByteArray, input: ByteArray): ByteArray {
        require(key.isNotEmpty())
        val s = IntArray(256) { it }; var j = 0
        for (i in s.indices) { j = (j + s[i] + (key[i % key.size].toInt() and 255)) and 255; val t = s[i]; s[i] = s[j]; s[j] = t }
        var i = 0; j = 0
        fun next(): Int { i = (i + 1) and 255; j = (j + s[i]) and 255; val t = s[i]; s[i] = s[j]; s[j] = t; return s[(s[i] + s[j]) and 255] }
        repeat(1024) { next() }
        return ByteArray(input.size) { (input[it].toInt() xor next()).toByte() }
    }
    fun signature(path: String, nonceKey: ByteArray, params: Map<String, String>): String {
        val text = (listOf("POST", path) + params.map { "${it.key}=${it.value}" } + Base64.getEncoder().encodeToString(nonceKey)).joinToString("&")
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(text.toByteArray()))
    }
    fun fields(path: String, data: String, security: String, nonce: String): Map<String, String> {
        val key = signedNonce(security, nonce)
        try {
            val plain = linkedMapOf("data" to data)
            plain["rc4_hash__"] = signature(path, key, plain)
            val encrypted = plain.mapValuesTo(linkedMapOf()) { Base64.getEncoder().encodeToString(rc4(key, it.value.toByteArray())) }
            encrypted["signature"] = signature(path, key, encrypted)
            encrypted["ssecurity"] = security; encrypted["_nonce"] = nonce
            return encrypted
        } finally { key.fill(0) }
    }
}

internal class MiCloudClient(
    private val session: MiHomeSession,
    private val cancelled: () -> Boolean = { false },
    private val transport: ((String, JSONObject) -> JSONObject)? = null,
) {
    private val deadline = System.nanoTime() + 60_000_000_000L
    private fun checkActive() {
        if (cancelled() || Thread.currentThread().isInterrupted) throw MiHomeFailure("CANCELLED", "已取消读取")
        if (System.nanoTime() >= deadline) throw MiHomeFailure("TIMEOUT", "读取米家超时，请重试")
    }
    fun devices(): List<MiCloudDevice> {
        val homes = request("/v2/homeroom/gethome", JSONObject().put("fg", true).put("fetch_share", true).put("fetch_share_dev", true).put("limit", 300).put("app_ver", 7))
        val own = homes.optJSONArray("homelist") ?: JSONArray()
        if (own.length() >= 300 || homes.optBoolean("has_more")) throw MiHomeFailure("LIST_LIMIT", "米家家庭数量超出读取上限")
        val all = linkedSetOf<Pair<String, String>>()
        for (i in 0 until own.length()) all += own.getJSONObject(i).get("id").toString() to session.userId
        val shared = request("/v2/user/get_device_cnt", JSONObject().put("fetch_own", true).put("fetch_share", true))
            .optJSONObject("share")?.optJSONArray("share_family") ?: JSONArray()
        for (i in 0 until shared.length()) shared.getJSONObject(i).let { all += it.get("home_id").toString() to it.get("home_owner").toString() }
        if (all.size > 300) throw MiHomeFailure("LIST_LIMIT", "米家家庭数量超出读取上限")
        val found = linkedMapOf<String, MiCloudDevice>(); var total = 0
        for ((home, owner) in all) {
            var cursor = ""; val cursors = mutableSetOf<String>()
            for (page in 0 until 10) {
                val data = JSONObject().put("home_id", home.toLong()).put("home_owner", owner.toLong()).put("limit", 200).put("get_split_device", true).put("support_smart_home", true)
                if (cursor.isNotEmpty()) data.put("start_did", cursor)
                val result = request("/v2/home/home_device_list", data)
                val devices = result.optJSONArray("device_info") ?: JSONArray()
                total += devices.length()
                if (total > 2000) throw MiHomeFailure("LIST_LIMIT", "米家设备数量超出读取上限")
                for (i in 0 until devices.length()) {
                    val d = devices.getJSONObject(i)
                    val model = XiaomiModels.cloudModel(d.optString("model")) ?: continue
                    val mac = d.optString("mac").uppercase(java.util.Locale.ROOT)
                    if (!mac.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}"))) continue
                    val did = d.getString("did")
                    found[did] = MiCloudDevice(did, mac, d.optString("name").ifEmpty { XiaomiModels.names.getValue(model) }.take(100), model)
                }
                if (!result.optBoolean("has_more") && devices.length() < 200) break
                cursor = result.optString("next_start_did")
                if (page == 9 || cursor.isEmpty() || !cursors.add(cursor)) throw MiHomeFailure("LIST_LIMIT", "米家设备列表未完整返回，请稍后重试")
            }
        }
        return found.values.toList()
    }
    fun beaconKey(device: MiCloudDevice): ByteArray {
        val result = request("/v2/device/blt_get_beaconkey", JSONObject().put("did", device.did).put("pdid", 1))
        val key = result.optString("beaconkey")
        if (!key.matches(Regex("[0-9a-fA-F]{32}"))) throw MiHomeFailure("KEY_UNAVAILABLE", "该设备未返回 BLE Key，请确认米家绑定和设备访问权限")
        return MiHomeSessionCodec.hex(key)
    }
    fun ecoScaleHistory(model: String, beginTimeMs: Long = 0L, limit: Int = 20, did: String? = null): List<MeasurementRecord> {
        val cloudModel = XiaomiModels.ecoCloudModel(model) ?: error("Unsupported eco scale model: $model")
        val uid = session.userId.toLongOrNull() ?: throw MiHomeFailure("SESSION_EXPIRED", "米家账号 ID 无效")
        val target = limit.coerceIn(1, 50)
        if (model == XiaomiModels.MS3001) {
            return ms3001ScaleHistory(uid, beginTimeMs, target, did)
        }
        return queryEcoGetData(cloudModel, uid, beginTimeMs, target)
    }

    private fun queryEcoGetData(cloudModel: String, uid: Long, beginTimeMs: Long, target: Int): List<MeasurementRecord> {
        val collected = mutableListOf<MeasurementRecord>()
        var cursorMs = beginTimeMs.coerceAtLeast(0L)
        val seenCursors = mutableSetOf<Long>()
        for (page in 0 until 3) {
            val payload = JSONObject()
                .put("param", JSONObject().put("endTime", 1).put("beginTime", cursorMs))
                .put("model", cloudModel)
                .put("uid", uid)
                .put("did", 0)
            val result = request("/eco/scale/getData", payload)
            val list = extractRecordList(result)
            if (list.length() == 0) break
            var lastCreateTimeMs = 0L
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val rawTime = readTimestampMs(item)
                if (rawTime > 0L) lastCreateTimeMs = rawTime
                parseEcoScaleRecord(item)?.let { collected += it }
                if (collected.size >= target) return collected
            }
            if (list.length() < 20 || lastCreateTimeMs <= 0L || !seenCursors.add(lastCreateTimeMs)) break
            cursorMs = lastCreateTimeMs
        }
        return collected
    }

    private fun ms3001ScaleHistory(uid: Long, beginTimeMs: Long, target: Int, did: String?): List<MeasurementRecord> {
        var firstError: Exception? = null
        var anySucceeded = false
        val sinceSec = if (beginTimeMs > 0L) beginTimeMs / 1000L else 0L

        fun tryQuery(block: () -> List<MeasurementRecord>): List<MeasurementRecord>? = try {
            val all = block()
            anySucceeded = true
            all.filter { sinceSec <= 0L || it.timestampEpochSeconds >= sinceSec }
                .take(target)
                .takeIf { it.isNotEmpty() }
        } catch (error: MiHomeFailure) {
            if (error.code == "SESSION_EXPIRED" || error.code == "CANCELLED" || error.code == "TIMEOUT") throw error
            if (firstError == null) firstError = error
            null
        } catch (error: Exception) {
            if (firstError == null) firstError = error
            null
        }

        tryQuery {
            val result = request(
                "/eco/scale/record/list",
                JSONObject()
                    .put("accountId", session.userId)
                    .put("page", 1)
                    .put("pageSize", target),
            )
            parseRecordArray(extractRecordList(result))
        }?.let { return it }

        if (!did.isNullOrBlank()) {
            tryQuery {
                val payload = JSONObject()
                    .put("uid", uid)
                    .put("did", did)
                    .put("pageSize", target)
                    .put("createTime", beginTimeMs.coerceAtLeast(0L))
                val result = request("/eco/scale/record/pull", payload)
                parseRecordArray(extractRecordList(result))
            }?.let { return it }
        }

        tryQuery {
            queryEcoGetData("yunmai.scales.ms3001", uid, beginTimeMs, target)
        }?.let { return it }

        tryQuery {
            val result = request(
                "/eco/scale/record/lastestReport",
                JSONObject()
                    .put("accountId", session.userId)
                    .put("language", "zh_CN"),
            )
            listOfNotNull(parseLatestReportRecord(result))
        }?.let { return it }

        if (!anySucceeded) {
            firstError?.let { throw it }
        }
        return emptyList()
    }

    private fun parseRecordArray(list: JSONArray): List<MeasurementRecord> {
        val records = mutableListOf<MeasurementRecord>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            parseEcoScaleRecord(item)?.let(records::add)
        }
        return records
    }

    private fun extractRecordList(result: JSONObject): JSONArray =
        result.optJSONArray("list")
            ?: result.optJSONArray("records")
            ?: result.optJSONArray("data")
            ?: result.optJSONObject("data")?.optJSONArray("list")
            ?: result.optJSONObject("data")?.optJSONArray("records")
            ?: JSONArray()
    private fun request(path: String, data: JSONObject): JSONObject {
        checkActive()
        val result = transport?.invoke(path, data) ?: networkRequest(path, data)
        checkActive()
        return result
    }
    private fun networkRequest(path: String, data: JSONObject): JSONObject {
        checkActive()
        val nonce = MiCloudCrypto.nonce(System.currentTimeMillis() + session.timeDiff, ByteArray(8).also(SecureRandom()::nextBytes))
        val fields = MiCloudCrypto.fields(path, data.toString(), session.security, nonce)
        val connection = URL(session.api + path).openConnection() as HttpURLConnection
        try {
            val remaining = ((deadline - System.nanoTime()) / 1_000_000L).coerceIn(1, 10_000).toInt()
            connection.apply {
                requestMethod = "POST"; connectTimeout = remaining; readTimeout = remaining
                instanceFollowRedirects = false; doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "Android APP/com.xiaomi.mihome APPV/11.7.709")
                setRequestProperty("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
                setRequestProperty("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
                val cuser = session.cUserId.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }?.let { "; cUserId=$it" }.orEmpty()
                require(!session.serviceToken.contains(Regex("[\\r\\n;]")))
                setRequestProperty("Cookie", "userId=${session.userId}; serviceToken=${session.serviceToken}; yetAnotherServiceToken=${session.serviceToken}$cuser; channel=MI_APP_STORE")
            }
            val body = fields.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }.toByteArray()
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status == 401 || status == 403) {
                android.util.Log.e(BridgeConstants.LOG_TAG, "MiCloud HTTP auth error: path=$path status=$status")
                throw MiHomeFailure("SESSION_EXPIRED", "米家会话已失效或无访问权限，请打开米家刷新后重试")
            }
            if (status != 200) {
                android.util.Log.e(BridgeConstants.LOG_TAG, "MiCloud HTTP error: path=$path status=$status")
                throw MiHomeFailure("NETWORK", "米家云请求失败（HTTP $status）")
            }
            val response = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while (true) { checkActive(); val n = input.read(buffer); if (n < 0) break; if (out.size() + n > 1024 * 1024) throw MiHomeFailure("LIST_LIMIT", "米家响应超出大小上限"); out.write(buffer, 0, n) }
                out.toByteArray()
            }
            checkActive()
            val key = MiCloudCrypto.signedNonce(session.security, nonce)
            val json = try {
                // Errors may be returned as plaintext JSON by the gateway.
                val text = String(response, Charsets.UTF_8)
                JSONObject(if (text.trimStart().startsWith("{")) text else String(MiCloudCrypto.rc4(key, Base64.getMimeDecoder().decode(response)), Charsets.UTF_8))
            } finally { key.fill(0) }
            val code = json.optInt("code", -1)
            if (code in setOf(-3, -6, -10001, 401)) {
                android.util.Log.e(BridgeConstants.LOG_TAG, "MiCloud session expired: path=$path code=$code")
                throw MiHomeFailure("SESSION_EXPIRED", "米家会话已过期，请打开米家刷新登录后重试")
            }
            if (code != 0) {
                android.util.Log.e(BridgeConstants.LOG_TAG, "MiCloud rejected: path=$path code=$code")
                throw MiHomeFailure("CLOUD_REJECTED", "米家拒绝请求（错误码 $code），请确认设备访问权限")
            }
            return when (val raw = json.opt("result")) {
                is JSONObject -> raw
                is JSONArray -> JSONObject().put("list", raw)
                else -> {
                    android.util.Log.e(BridgeConstants.LOG_TAG, "MiCloud unexpected result type: path=$path")
                    throw MiHomeFailure("CLOUD_REJECTED", "米家返回数据格式异常")
                }
            }
        } catch (error: MiHomeFailure) { throw error }
        catch (error: Exception) {
            android.util.Log.e(BridgeConstants.LOG_TAG, "MiCloud request exception: path=$path type=${error.javaClass.simpleName}")
            throw MiHomeFailure("NETWORK", "无法完成米家云请求，请检查网络、米家登录状态或更新模块")
        }
        finally { connection.disconnect() }
    }

    companion object {
        private fun readTimestampMs(obj: JSONObject): Long {
            val raw = obj.opt("createTime")?.toString()?.trim()?.toLongOrNull()
                ?: obj.opt("time")?.toString()?.trim()?.toLongOrNull()
                ?: return 0L
            if (raw <= 0L) return 0L
            return if (raw >= 10_000_000_000L) raw else raw * 1000L
        }

        internal fun parseEcoScaleRecord(item: JSONObject): MeasurementRecord? {
            val payload = when (val d = item.opt("data")) {
                is JSONObject -> d
                is String -> runCatching { JSONObject(d) }.getOrNull()
                else -> null
            } ?: item
            val tsMs = readTimestampMs(item).takeIf { it > 0L } ?: readTimestampMs(payload)
            if (tsMs <= 0L) return null
            val tsSeconds = tsMs / 1000L
            val weight = posDouble(payload, "weight") ?: posDouble(item, "weight") ?: return null
            val heartRate = posInt(payload, "heartRate", "bpm") ?: posInt(item, "heartRate", "bpm")
            val bmi = posDouble(payload, "bmi")
            val bfp = posDouble(payload, "bfp", "bodyFatRate")
            val muscleMass = posDouble(payload, "slm", "muscleMass")
            val boneMass = posDouble(payload, "bmc", "boneMass")
            val waterMass = posDouble(payload, "bwm", "bodyMoistureMass")
            val waterPercent = posDouble(payload, "bwp", "moistureRate")
            val proteinMass = posDouble(payload, "pm", "proteinMass")
            val fatMass = posDouble(payload, "bfm", "fatMass")
            val smi = posDouble(payload, "smi", "limbsSkeletalMuscleIndex")
            val visceralFat = posDouble(payload, "vfl", "visceralFat", "vfr")
            val bmr = posInt(payload, "bmr", "basalMetabolism")
            val metabolicAge = posInt(payload, "ma", "bodyAge")
            val bodyScore = posDouble(payload, "sbc", "bodyScore")
            val whr = posDouble(payload, "whr")
            val bodyType = posInt(payload, "bt", "somatotype")

            val leftArm = segment(
                payload,
                muscleKeys = arrayOf("lam", "leftUpperLimbMuscleMass"),
                muscleRateKeys = arrayOf("lam_p"),
                muscleLevelKeys = arrayOf("lam_s", "leftUpperLimbMuscleLevel"),
                fatKeys = arrayOf("larm", "lafm", "leftUpperLimbFatMass"),
                fatRateKeys = arrayOf("lafm_p"),
                fatLevelKeys = arrayOf("lafm_s", "leftUpperLimbFatLevel"),
            )
            val rightArm = segment(
                payload,
                muscleKeys = arrayOf("ram", "rightUpperLimbMuscleMass"),
                muscleRateKeys = arrayOf("ram_p"),
                muscleLevelKeys = arrayOf("ram_s", "rightUpperLimbMuscleLevel"),
                fatKeys = arrayOf("rafm", "rightUpperLimbFatMass"),
                fatRateKeys = arrayOf("rafm_p"),
                fatLevelKeys = arrayOf("rafm_s", "rightUpperLimbFatLevel"),
            )
            val trunk = segment(
                payload,
                muscleKeys = arrayOf("tm", "trunkMuscleMass"),
                muscleRateKeys = arrayOf("tm_p"),
                muscleLevelKeys = arrayOf("tm_s", "trunkMuscleLevel"),
                fatKeys = arrayOf("tfm", "trunkFatMass"),
                fatRateKeys = arrayOf("tfm_p"),
                fatLevelKeys = arrayOf("tfm_s", "trunkFatLevel"),
            )
            val leftLeg = segment(
                payload,
                muscleKeys = arrayOf("llm", "leftLowerLimbMuscleMass"),
                muscleRateKeys = arrayOf("llm_p"),
                muscleLevelKeys = arrayOf("llm_s", "leftLowerLimbMuscleLevel"),
                fatKeys = arrayOf("llfm", "leftLowerLimbFatMass"),
                fatRateKeys = arrayOf("llfm_p"),
                fatLevelKeys = arrayOf("llfm_s", "leftLowerLimbFatLevel"),
            )
            val rightLeg = segment(
                payload,
                muscleKeys = arrayOf("rlm", "rightLowerLimbMuscleMass"),
                muscleRateKeys = arrayOf("rlm_p"),
                muscleLevelKeys = arrayOf("rlm_s", "rightLowerLimbMuscleLevel"),
                fatKeys = arrayOf("rlfm", "rightLowerLimbFatMass"),
                fatRateKeys = arrayOf("rlfm_p"),
                fatLevelKeys = arrayOf("rlfm_s", "rightLowerLimbFatLevel"),
            )
            val hasComposition = bfp != null || bmi != null || muscleMass != null || fatMass != null ||
                leftArm.hasAny() || rightArm.hasAny() || trunk.hasAny() || leftLeg.hasAny() || rightLeg.hasAny()
            val eight = if (!hasComposition) null else EightElectrodeMetrics(
                bmi = bmi,
                bodyFatPercent = bfp,
                fatMassKg = fatMass,
                muscleMassKg = muscleMass,
                muscleRate = posDouble(payload, "slp") ?: muscleMass?.let { (it / weight) * 100.0 },
                skeletalMuscleMassKg = posDouble(payload, "smm"),
                smi = smi,
                waterPercent = waterPercent,
                waterMassKg = waterMass,
                proteinPercent = posDouble(payload, "pp") ?: proteinMass?.let { (it / weight) * 100.0 },
                boneMassKg = boneMass,
                boneRate = posDouble(payload, "bmcp") ?: boneMass?.let { (it / weight) * 100.0 },
                visceralFat = visceralFat,
                bmr = bmr,
                metabolicAge = metabolicAge,
                bodyScore = bodyScore,
                waistHipRatio = whr,
                fatFreeMassKg = posDouble(payload, "ffm") ?: fatMass?.let { (weight - it).takeIf { ffm -> ffm > 0.0 } },
                bodyType = bodyType,
                leftArm = leftArm,
                rightArm = rightArm,
                trunk = trunk,
                leftLeg = leftLeg,
                rightLeg = rightLeg,
            )
            return MeasurementRecord(
                timestampEpochSeconds = tsSeconds,
                weightKg = weight,
                resistanceOhm = null,
                heartRateBpm = heartRate,
                eightElectrode = eight,
            )
        }

        internal fun parseLatestReportRecord(result: JSONObject): MeasurementRecord? {
            val base = result.optJSONObject("base") ?: return null
            val tsMs = readTimestampMs(base).takeIf { it > 0L } ?: readTimestampMs(result)
            if (tsMs <= 0L) return null
            val weight = posDouble(base, "data", "weight") ?: return null

            val comp = mutableMapOf<String, Double>()
            val levels = mutableMapOf<String, Int>()
            fun collect(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val idx = item.optString("index").takeIf { it.isNotEmpty() } ?: continue
                    posDouble(item, "data")?.let { comp[idx] = it }
                    for (key in arrayOf("grade", "level", "state", "evaluation", "status")) {
                        if (!item.has(key) || item.isNull(key)) continue
                        val parsed = SegmentLevelMapper.parseTextOrIntLevel(item.opt(key))
                        if (parsed != null) {
                            levels[idx] = parsed
                            break
                        }
                    }
                }
            }
            collect(result.optJSONArray("bodyComposition"))
            collect(result.optJSONArray("fatAnalysis"))
            collect(result.optJSONArray("muscleAnalysis"))

            var score: Double? = null
            result.optJSONArray("bodyScore")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val v = posDouble(item, "data")
                    if (v != null && score == null) score = v
                }
            }

            fun reportSeg(muscleKey: String, fatKey: String): SegmentMetrics {
                val muscleMass = comp[muscleKey]
                val fatMass = comp[fatKey]
                return SegmentMetrics(
                    muscleMassKg = muscleMass,
                    muscleRate = muscleMass?.let { levels[muscleKey]?.let(SegmentLevelMapper::muscleRateFromLevel) },
                    fatMassKg = fatMass,
                    fatRate = fatMass?.let { levels[fatKey]?.let(SegmentLevelMapper::fatRateFromLevel) },
                )
            }
            val leftArm = reportSeg("leftUpperLimbMuscleMass", "leftUpperLimbFatMass")
            val rightArm = reportSeg("rightUpperLimbMuscleMass", "rightUpperLimbFatMass")
            val trunk = reportSeg("trunkMuscleMass", "trunkFatMass")
            val leftLeg = reportSeg("leftLowerLimbMuscleMass", "leftLowerLimbFatMass")
            val rightLeg = reportSeg("rightLowerLimbMuscleMass", "rightLowerLimbFatMass")

            val bfp = comp["bodyFatRate"]
            val bmi = comp["bmi"]
            val muscleMass = comp["muscleMass"]
            val fatMass = comp["fatMass"]
            val boneMass = comp["boneMass"]
            val proteinMass = comp["proteinMass"]
            val waterPercent = comp["moistureRate"]
            val hasComposition = bfp != null || bmi != null || muscleMass != null || fatMass != null ||
                leftArm.hasAny() || rightArm.hasAny() || trunk.hasAny() || leftLeg.hasAny() || rightLeg.hasAny()

            val eight = if (!hasComposition) null else EightElectrodeMetrics(
                bmi = bmi,
                bodyFatPercent = bfp,
                fatMassKg = fatMass,
                muscleMassKg = muscleMass,
                muscleRate = muscleMass?.let { (it / weight) * 100.0 },
                smi = comp["limbsSkeletalMuscleIndex"],
                waterPercent = waterPercent,
                waterMassKg = waterPercent?.let { (weight * it) / 100.0 },
                proteinPercent = proteinMass?.let { (it / weight) * 100.0 },
                boneMassKg = boneMass,
                boneRate = boneMass?.let { (it / weight) * 100.0 },
                visceralFat = comp["visceralFat"],
                bmr = comp["basalMetabolism"]?.toInt(),
                metabolicAge = comp["bodyAge"]?.toInt(),
                bodyScore = score,
                waistHipRatio = comp["whr"],
                fatFreeMassKg = fatMass?.let { (weight - it).takeIf { ffm -> ffm > 0.0 } },
                leftArm = leftArm,
                rightArm = rightArm,
                trunk = trunk,
                leftLeg = leftLeg,
                rightLeg = rightLeg,
            )
            return MeasurementRecord(
                timestampEpochSeconds = tsMs / 1000L,
                weightKg = weight,
                resistanceOhm = null,
                heartRateBpm = comp["bpm"]?.toInt(),
                eightElectrode = eight,
            )
        }

        private fun segment(
            obj: JSONObject,
            muscleKeys: Array<String>,
            muscleRateKeys: Array<String>,
            muscleLevelKeys: Array<String>,
            fatKeys: Array<String>,
            fatRateKeys: Array<String>,
            fatLevelKeys: Array<String>,
        ): SegmentMetrics {
            val muscleMass = posDouble(obj, *muscleKeys)
            val fatMass = posDouble(obj, *fatKeys)
            val muscleRate = SegmentLevelMapper.normalizeStandardRate(posDouble(obj, *muscleRateKeys))
                ?: muscleMass?.let { signedInt(obj, *muscleLevelKeys)?.let(SegmentLevelMapper::muscleRateFromLevel) }
            val fatRate = SegmentLevelMapper.normalizeStandardRate(posDouble(obj, *fatRateKeys))
                ?: fatMass?.let { signedInt(obj, *fatLevelKeys)?.let(SegmentLevelMapper::fatRateFromLevel) }
            return SegmentMetrics(
                muscleMassKg = muscleMass,
                muscleRate = muscleRate,
                fatMassKg = fatMass,
                fatRate = fatRate,
            )
        }

        private fun signedInt(obj: JSONObject, vararg keys: String): Int? {
            for (key in keys) {
                if (!obj.has(key) || obj.isNull(key)) continue
                val parsed = SegmentLevelMapper.parseTextOrIntLevel(obj.opt(key))
                if (parsed != null) return parsed
            }
            return null
        }

        private fun posDouble(obj: JSONObject, vararg keys: String): Double? {
            for (key in keys) {
                if (!obj.has(key) || obj.isNull(key)) continue
                val parsed = obj.opt(key)?.toString()?.trim()?.toDoubleOrNull() ?: continue
                if (parsed.isFinite() && parsed > 0.0) return parsed
            }
            return null
        }

        private fun posInt(obj: JSONObject, vararg keys: String): Int? = posDouble(obj, *keys)?.toInt()?.takeIf { it > 0 }
    }
}
