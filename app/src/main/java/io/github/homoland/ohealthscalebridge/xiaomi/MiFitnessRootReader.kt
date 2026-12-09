package io.github.homoland.ohealthscalebridge.xiaomi

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import android.os.UserManager
import android.util.Log
import com.topjohnwu.superuser.Shell
import io.github.homoland.ohealthscalebridge.BridgeConstants
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiModels
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Locale

/** Deliberately not a data class so generated toString()/copy() cannot leak secrets or PII. */
internal class EcoBleCredential(
    val did: String,
    val mac: String,
    val name: String,
    val model: String,
    val userId: String,
    val isOwner: Boolean,
    val token: ByteArray,
    val fallbackToken: ByteArray? = null,
) {
    fun wipe() {
        token.fill(0)
        fallbackToken?.fill(0)
    }
}

/** Deliberately not a data class so generated toString()/copy() cannot leak secrets or PII. */
internal class EcoBeaconDevice(
    val did: String,
    val mac: String,
    val name: String,
    val model: String,
    val beaconKey: ByteArray,
) {
    fun wipe() {
        beaconKey.fill(0)
    }
}

internal object MiFitnessRootReader {
    private const val TAG = BridgeConstants.LOG_TAG
    private const val MI_FITNESS_PACKAGE = "com.mi.health"
    private const val MAX_DB_SNAPSHOT_BYTES = 2 * 1024 * 1024
    private const val MAX_PREFS_SNAPSHOT_BYTES = 512 * 1024
    private val HEX_TOKEN_REGEX = Regex("[0-9a-fA-F]{32}")
    private val MAC_REGEX = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

    init {
        try {
            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER))
        } catch (_: IllegalStateException) {
            // Global shell already initialized.
        }
    }

    fun chipseaLibraryPath(context: Context): String? = runCatching {
        val dir = context.packageManager.getApplicationInfo(MI_FITNESS_PACKAGE, 0).nativeLibraryDir ?: return null
        val file = File(dir, "libchipsea_bias_v432.so")
        file.takeIf { it.isFile }?.absolutePath
    }.getOrNull()

    fun readCredential(context: Context, mac: String, cloudModel: String): EcoBleCredential {
        val targetMac = normalizeMac(mac)
            ?: throw MiHomeFailure("ECO_CREDENTIAL_UNAVAILABLE", "体脂秤 MAC 地址无效")
        val devices = readDevices(context, cloudModel)
        val match = devices.firstOrNull { it.mac.equals(targetMac, ignoreCase = true) }
        for (other in devices) {
            if (other !== match) other.wipe()
        }
        return match ?: throw MiHomeFailure(
            "ECO_CREDENTIAL_UNAVAILABLE",
            "未在小米运动健康中找到已绑定的体脂秤凭证",
        )
    }

    fun readBeaconKey(context: Context, mac: String, cloudModels: Set<String>): EcoBeaconDevice {
        val targetMac = normalizeMac(mac)
            ?: throw MiHomeFailure("ECO_CREDENTIAL_UNAVAILABLE", "体脂秤 MAC 地址无效")
        val devices = readBeaconDevices(context, cloudModels)
        val match = devices.firstOrNull { it.mac.equals(targetMac, ignoreCase = true) }
        for (other in devices) {
            if (other !== match) other.wipe()
        }
        return match ?: throw MiHomeFailure(
            "KEY_UNAVAILABLE",
            "未在小米运动健康中找到该设备的 BeaconKey，请先在小米运动健康中连接一次",
        )
    }

    fun readBeaconDevices(context: Context, cloudModels: Set<String>): List<EcoBeaconDevice> {
        if (cloudModels.isEmpty()) return emptyList()
        val orderedModels = cloudModels.toTypedArray()
        val placeholders = Array(orderedModels.size) { "?" }.joinToString(",")
        return withEcoDatabase(context, loadPrefs = false) { db, _, _ ->
            val result = mutableListOf<EcoBeaconDevice>()
            var rowCount = 0
            db.rawQuery(
                "SELECT did, model, name, identifier, detail, extraValues FROM eco_device WHERE model IN ($placeholders)",
                orderedModels,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    rowCount++
                    val row = parseBeaconDeviceRow(
                        did = cursor.getString(0),
                        model = cursor.getString(1),
                        name = cursor.getString(2),
                        identifier = cursor.getString(3),
                        detailJson = cursor.getString(4),
                        extraValuesJson = cursor.getString(5),
                    )
                    if (row != null) result += row
                }
            }
            Log.i(TAG, "MiFitnessRootReader loaded ${result.size} beacon device(s) (rows=$rowCount)")
            result
        }
    }

    fun readDevices(context: Context, cloudModel: String): List<EcoBleCredential> =
        withEcoDatabase(context, loadPrefs = true) { db, prefsMap, prefsMmkv ->
            val result = mutableListOf<EcoBleCredential>()
            var rowCount = 0
            db.rawQuery(
                "SELECT did, model, name, identifier, isOwner, userId, detail, extraValues FROM eco_device WHERE model = ?",
                arrayOf(cloudModel),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    rowCount++
                    val row = parseEcoDeviceRow(
                        did = cursor.getString(0),
                        model = cursor.getString(1),
                        name = cursor.getString(2),
                        identifier = cursor.getString(3),
                        isOwner = cursor.getInt(4) != 0,
                        userId = cursor.getString(5),
                        detailJson = cursor.getString(6),
                        extraValuesJson = cursor.getString(7),
                        scalePrefsMap = prefsMap,
                        scalePrefsMmkv = prefsMmkv,
                    )
                    if (row != null) result += row
                }
            }
            Log.i(TAG, "MiFitnessRootReader loaded ${result.size} device(s) for $cloudModel (rows=$rowCount)")
            result
        }

    @Synchronized
    private fun <T> withEcoDatabase(
        context: Context,
        loadPrefs: Boolean,
        block: (db: SQLiteDatabase, prefsMap: Map<String, String>, prefsMmkv: ByteArray?) -> T,
    ): T {
        check(Looper.myLooper() != Looper.getMainLooper())
        try {
            context.packageManager.getApplicationInfo(MI_FITNESS_PACKAGE, 0)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            throw MiHomeFailure("MI_FITNESS_NOT_INSTALLED", "请先安装小米运动健康并绑定体脂秤")
        }
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            throw MiHomeFailure("USER_LOCKED", "请先解锁手机")
        }
        val shell = Shell.getShell()
        if (!shell.isRoot) {
            shell.close()
            throw MiHomeFailure("ROOT_DENIED", "模块未获得 root 权限，请在 root 管理器中授权桥接模块后重试")
        }

        val user = context.applicationInfo.uid / 100000
        require(user >= 0)
        val baseDir = "/data/user/$user/$MI_FITNESS_PACKAGE"
        val dbPath = "$baseDir/databases/eco_device_db"
        val walPath = "$baseDir/databases/eco_device_db-wal"

        val dbBytes = readFixedFileViaShell(shell, dbPath, MAX_DB_SNAPSHOT_BYTES)
            ?: throw MiHomeFailure("ECO_CREDENTIAL_UNAVAILABLE", "小米运动健康设备数据库不存在，请先在小米运动健康中连接一次体脂秤")
        val walBytes = readFixedFileViaShell(shell, walPath, MAX_DB_SNAPSHOT_BYTES)
        val prefsXml = if (loadPrefs) readFixedFileViaShell(shell, "$baseDir/shared_prefs/ScaleConnectPreference.xml", MAX_PREFS_SNAPSHOT_BYTES) else null
        val prefsMmkv = if (loadPrefs) readFixedFileViaShell(shell, "$baseDir/files/mmkv/ScaleConnectPreference", MAX_PREFS_SNAPSHOT_BYTES) else null
        val prefsMap = prefsXml?.let { runCatching { MiHomeSessionCodec.preferences(it) }.getOrNull() }.orEmpty()

        val tempDir = Files.createTempDirectory(context.cacheDir.toPath(), "eco_db_").toFile()
        var db: SQLiteDatabase? = null
        val materialized = materializeWalDatabase(dbBytes, walBytes)
        Log.i(TAG, "MiFitnessRootReader snapshot db=${dbBytes.size} wal=${walBytes?.size ?: 0} materialized=${materialized.size}")
        return try {
            val tempDb = File(tempDir, "eco_device_db").apply { writeBytes(materialized) }
            db = SQLiteDatabase.openDatabase(
                tempDb.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
            block(db, prefsMap, prefsMmkv)
        } catch (error: MiHomeFailure) {
            Log.e(TAG, "MiFitnessRootReader failure: code=${error.code}")
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "MiFitnessRootReader error: ${error.javaClass.simpleName}")
            throw MiHomeFailure("ECO_DB_ERROR", "读取小米运动健康设备数据库失败（${error.javaClass.simpleName}），请确认已完成绑定")
        } finally {
            runCatching { db?.close() }
            materialized.fill(0)
            dbBytes.fill(0)
            walBytes?.fill(0)
            prefsXml?.fill(0)
            prefsMmkv?.fill(0)
            runCatching { tempDir.deleteRecursively() }
        }
    }

    private fun readFixedFileViaShell(shell: Shell, path: String, maxBytes: Int): ByteArray? {
        val cmd = "if [ ! -e '$path' ]; then printf 'MISSING\\n'; " +
            "elif [ -L '$path' ] || [ ! -f '$path' ]; then (exit 2); " +
            "elif [ \"\$(wc -c < '$path')\" -gt $maxBytes ]; then (exit 3); " +
            "else base64 '$path'; fi"
        val out = ArrayList<String>()
        val result = shell.newJob().add(cmd).to(out).exec()
        if (result.code == 2 || result.code == 3) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", "无法读取小米运动健康缓存，请检查 root 权限和版本")
        }
        if (result.code != 0) {
            throw MiHomeFailure("ROOT_UNAVAILABLE", "root 读取小米运动健康缓存失败，请检查模块授权后重试")
        }
        val text = result.out.joinToString("\n").trim()
        if (text == "MISSING") return null
        val decoded = try {
            Base64.getMimeDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", "无法解码小米运动健康缓存")
        }
        if (decoded.size > maxBytes) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", "小米运动健康缓存超出读取上限")
        }
        return decoded
    }

    internal fun parseEcoDeviceRow(
        did: String?,
        model: String?,
        name: String?,
        identifier: String?,
        isOwner: Boolean,
        userId: String?,
        detailJson: String?,
        extraValuesJson: String?,
        scalePrefsMap: Map<String, String> = emptyMap(),
        scalePrefsMmkv: ByteArray? = null,
    ): EcoBleCredential? {
        val cleanDid = did?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanModel = model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val detail = detailJson?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val extra = extraValuesJson?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }

        val resolvedMac = sequenceOf(
            identifier,
            detail?.optString("random_mac"),
            detail?.optString("mac"),
            detail?.optString("mac_address"),
        ).mapNotNull(::normalizeMac).firstOrNull() ?: run {
            Log.w(TAG, "MiFitnessRootReader skipped row: missing mac")
            return null
        }

        val scaleAuthEntry = extractScalePrefsAuthEntry(scalePrefsMap, scalePrefsMmkv, cleanDid)
        val cleanUserId = userId?.trim()?.takeIf { it.isNotEmpty() }
            ?: extra?.optString("userId")?.trim()?.takeIf { it.isNotEmpty() }
            ?: scaleAuthEntry?.first
            ?: extractAnyScalePrefsUserId(scalePrefsMap, scalePrefsMmkv)
            ?: run {
                Log.w(TAG, "MiFitnessRootReader skipped row: missing userId")
                return null
            }

        val authPrefKey = "scale_auth_key__${cleanDid}_$cleanUserId"
        val candidates = sequenceOf(
            detail?.optString("token"),
            detail?.optString("encrypt_key"),
            detail?.optString("app_token"),
            detail?.optString("auth_key"),
            extra?.optString("token"),
            extra?.optString("encrypt_key"),
            scalePrefsMap[authPrefKey],
            scalePrefsMmkv?.let { extractMmkvHexToken(it, authPrefKey) },
            scaleAuthEntry?.second,
        ).mapNotNull { candidate ->
            candidate?.trim()?.takeIf { HEX_TOKEN_REGEX.matches(it) }?.lowercase(Locale.ROOT)
        }.distinct().toList()

        val primaryHex = candidates.firstOrNull() ?: run {
            Log.w(TAG, "MiFitnessRootReader skipped row: missing token")
            return null
        }
        val tokenBytes = MiHomeSessionCodec.hex(primaryHex)
        if (tokenBytes.size != 16) return null
        val fallbackBytes = candidates.drop(1).firstOrNull()?.let { hex ->
            MiHomeSessionCodec.hex(hex).takeIf { it.size == 16 }
        }
        val resolvedName = name?.trim()?.takeIf { it.isNotEmpty() } ?: "小米八电极体脂秤"
        return EcoBleCredential(
            did = cleanDid,
            mac = resolvedMac,
            name = resolvedName,
            model = cleanModel,
            userId = cleanUserId,
            isOwner = isOwner,
            token = tokenBytes,
            fallbackToken = fallbackBytes,
        )
    }

    internal fun parseBeaconDeviceRow(
        did: String?,
        model: String?,
        name: String?,
        identifier: String?,
        detailJson: String?,
        extraValuesJson: String?,
    ): EcoBeaconDevice? {
        val cleanDid = did?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanCloudModel = model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val bridgedModel = XiaomiModels.cloudModel(cleanCloudModel) ?: return null
        val detail = detailJson?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val extra = extraValuesJson?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }

        val resolvedMac = sequenceOf(
            identifier,
            detail?.optString("random_mac"),
            detail?.optString("mac"),
            detail?.optString("mac_address"),
        ).mapNotNull(::normalizeMac).firstOrNull() ?: run {
            Log.w(TAG, "MiFitnessRootReader skipped beacon row: missing mac")
            return null
        }

        val beaconHex = sequenceOf(
            detail?.optString("beaconkey"),
            detail?.optString("beacon_key"),
            detail?.optString("beaconKey"),
            extra?.optString("beaconkey"),
            extra?.optString("beacon_key"),
            extra?.optString("beaconKey"),
        ).mapNotNull { candidate ->
            candidate?.trim()?.takeIf { HEX_TOKEN_REGEX.matches(it) }?.lowercase(Locale.ROOT)
        }.firstOrNull() ?: run {
            Log.w(TAG, "MiFitnessRootReader skipped beacon row: missing beaconkey")
            return null
        }

        val keyBytes = MiHomeSessionCodec.hex(beaconHex)
        if (keyBytes.size != 16) {
            keyBytes.fill(0)
            return null
        }
        val resolvedName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: XiaomiModels.names[bridgedModel]
            ?: bridgedModel
        return EcoBeaconDevice(
            did = cleanDid,
            mac = resolvedMac,
            name = resolvedName,
            model = bridgedModel,
            beaconKey = keyBytes,
        )
    }

    private fun mmkvPayloadEnd(mmkv: ByteArray): Int {
        if (mmkv.isEmpty() || mmkv.size > MAX_PREFS_SNAPSHOT_BYTES) return 0
        if (mmkv.size < 8) return mmkv.size
        val payloadLen = (mmkv[0].toInt() and 0xFF) or
            ((mmkv[1].toInt() and 0xFF) shl 8) or
            ((mmkv[2].toInt() and 0xFF) shl 16) or
            ((mmkv[3].toInt() and 0xFF) shl 24)
        return if (payloadLen > 0 && 4L + payloadLen <= mmkv.size) 4 + payloadLen else mmkv.size
    }

    private fun readMmkvHexTokenAt(mmkv: ByteArray, offset: Int, end: Int): String? {
        if (offset < 0 || offset >= end) return null
        val valPair = readVarint(mmkv, offset, end) ?: return null
        val strPair = readVarint(mmkv, valPair.second, end) ?: return null
        val valLen = valPair.first
        val strLen = strPair.first
        val strStart = strPair.second
        if (strLen != 32 || valLen < strLen || strStart + strLen > end) return null
        val candidate = String(mmkv, strStart, strLen, Charsets.US_ASCII)
        return candidate.takeIf { HEX_TOKEN_REGEX.matches(it) }
    }

    private fun isUserIdByte(byte: Byte): Boolean {
        val code = byte.toInt() and 0xFF
        return code in '0'.code..'9'.code ||
            code in 'a'.code..'z'.code ||
            code in 'A'.code..'Z'.code ||
            code == '-'.code
    }

    internal fun extractScalePrefsAuthEntry(
        scalePrefsMap: Map<String, String>,
        scalePrefsMmkv: ByteArray?,
        did: String,
    ): Pair<String, String>? {
        val prefix = "scale_auth_key__${did}_"
        for ((k, v) in scalePrefsMap) {
            if (!k.startsWith(prefix)) continue
            val uid = k.removePrefix(prefix).trim()
            val tok = v.trim()
            if (uid.isNotEmpty() && HEX_TOKEN_REGEX.matches(tok)) return uid to tok
        }
        val mmkv = scalePrefsMmkv ?: return null
        val end = mmkvPayloadEnd(mmkv)
        if (end == 0) return null
        val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
        var lastValid: Pair<String, String>? = null
        var i = 0
        while (i + prefixBytes.size < end) {
            var matched = true
            for (k in prefixBytes.indices) {
                if (mmkv[i + k] != prefixBytes[k]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                val uidStart = i + prefixBytes.size
                var uidEnd = uidStart
                while (uidEnd < end && uidEnd - uidStart < 64 && isUserIdByte(mmkv[uidEnd])) {
                    uidEnd++
                }
                if (uidEnd > uidStart && uidEnd < end) {
                    val tok = readMmkvHexTokenAt(mmkv, uidEnd, end)
                    if (tok != null) {
                        val uid = String(mmkv, uidStart, uidEnd - uidStart, Charsets.US_ASCII)
                        lastValid = uid to tok
                    }
                }
                i = uidEnd.coerceAtLeast(i + 1)
            } else {
                i++
            }
        }
        return lastValid
    }

    internal fun extractAnyScalePrefsUserId(
        scalePrefsMap: Map<String, String>,
        scalePrefsMmkv: ByteArray?,
    ): String? {
        val keyPrefix = "scale_auth_key__"
        for ((k, v) in scalePrefsMap) {
            if (!k.startsWith(keyPrefix)) continue
            val rest = k.removePrefix(keyPrefix)
            val sep = rest.indexOf('_')
            if (sep > 0 && sep + 1 < rest.length && HEX_TOKEN_REGEX.matches(v.trim())) {
                return rest.substring(sep + 1).trim().takeIf { it.isNotEmpty() }
            }
        }
        val mmkv = scalePrefsMmkv ?: return null
        val end = mmkvPayloadEnd(mmkv)
        if (end == 0) return null
        val prefixBytes = keyPrefix.toByteArray(Charsets.UTF_8)
        var lastUid: String? = null
        var i = 0
        while (i + prefixBytes.size < end) {
            var matched = true
            for (k in prefixBytes.indices) {
                if (mmkv[i + k] != prefixBytes[k]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                var pos = i + prefixBytes.size
                val didStart = pos
                while (pos < end && pos - didStart < 64 && isUserIdByte(mmkv[pos])) pos++
                if (pos > didStart && pos < end && mmkv[pos] == '_'.code.toByte()) {
                    pos++
                    val uidStart = pos
                    while (pos < end && pos - uidStart < 64 && isUserIdByte(mmkv[pos])) pos++
                    if (pos > uidStart && pos < end && readMmkvHexTokenAt(mmkv, pos, end) != null) {
                        lastUid = String(mmkv, uidStart, pos - uidStart, Charsets.US_ASCII)
                    }
                }
                i = pos.coerceAtLeast(i + 1)
            } else {
                i++
            }
        }
        return lastUid
    }

    internal fun extractMmkvHexToken(mmkv: ByteArray, key: String): String? {
        val end = mmkvPayloadEnd(mmkv)
        if (end == 0) return null
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        var lastValid: String? = null
        var i = 0
        while (i + keyBytes.size < end) {
            var matched = true
            for (k in keyBytes.indices) {
                if (mmkv[i + k] != keyBytes[k]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                val afterKey = i + keyBytes.size
                readMmkvHexTokenAt(mmkv, afterKey, end)?.let { lastValid = it }
                i = afterKey
            } else {
                i++
            }
        }
        return lastValid
    }

    private fun readVarint(bytes: ByteArray, start: Int, end: Int): Pair<Int, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < end && shift <= 28) {
            val b = bytes[pos].toInt() and 0xFF
            pos++
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result.toInt() to pos
            shift += 7
        }
        return null
    }

    internal fun materializeWalDatabase(dbBytes: ByteArray, walBytes: ByteArray?): ByteArray {
        val magicHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        if (dbBytes.size < 100 || !dbBytes.copyOfRange(0, magicHeader.size).contentEquals(magicHeader)) {
            return dbBytes.copyOf()
        }
        if (walBytes == null || walBytes.size < 32) return dbBytes.copyOf()

        val bigEndianChecksum = when (readBeInt(walBytes, 0)) {
            0x377f0682 -> false
            0x377f0683 -> true
            else -> return dbBytes.copyOf()
        }
        val pageSize = readBeInt(walBytes, 8)
        if (pageSize < 512 || pageSize > 65536 || (pageSize and (pageSize - 1)) != 0) {
            return dbBytes.copyOf()
        }
        val salt1 = readBeInt(walBytes, 16)
        val salt2 = readBeInt(walBytes, 20)
        val hdrCk1 = readBeInt(walBytes, 24)
        val hdrCk2 = readBeInt(walBytes, 28)
        var (s0, s1) = walChecksum(walBytes, 0, 24, 0, 0, bigEndianChecksum)
        if (s0 != hdrCk1 || s1 != hdrCk2) return dbBytes.copyOf()

        val committed = HashMap<Int, ByteArray>()
        val pending = HashMap<Int, ByteArray>()
        var finalDbPages = 0
        val frameStride = 24 + pageSize
        var offset = 32
        while (offset + frameStride <= walBytes.size) {
            val pageNo = readBeInt(walBytes, offset)
            if (pageNo <= 0) break
            val dbSize = readBeInt(walBytes, offset + 4)
            val fSalt1 = readBeInt(walBytes, offset + 8)
            val fSalt2 = readBeInt(walBytes, offset + 12)
            if (fSalt1 != salt1 || fSalt2 != salt2) break
            val fCk1 = readBeInt(walBytes, offset + 16)
            val fCk2 = readBeInt(walBytes, offset + 20)

            val step1 = walChecksum(walBytes, offset, 8, s0, s1, bigEndianChecksum)
            val step2 = walChecksum(walBytes, offset + 24, pageSize, step1.first, step1.second, bigEndianChecksum)
            if (step2.first != fCk1 || step2.second != fCk2) break
            s0 = step2.first
            s1 = step2.second

            pending[pageNo] = walBytes.copyOfRange(offset + 24, offset + 24 + pageSize)
            if (dbSize > 0) {
                for ((p, pageBytes) in pending) {
                    committed[p]?.fill(0)
                    committed[p] = pageBytes
                }
                pending.clear()
                finalDbPages = dbSize
                committed.keys.removeAll { it > finalDbPages }
            }
            offset += frameStride
        }
        for (unused in pending.values) unused.fill(0)
        pending.clear()

        if (finalDbPages <= 0) {
            for (unused in committed.values) unused.fill(0)
            return dbBytes.copyOf()
        }
        val totalBytes = finalDbPages.toLong() * pageSize.toLong()
        if (totalBytes <= 0L || totalBytes > MAX_DB_SNAPSHOT_BYTES * 2L) {
            for (unused in committed.values) unused.fill(0)
            return dbBytes.copyOf()
        }

        val out = ByteArray(totalBytes.toInt())
        System.arraycopy(dbBytes, 0, out, 0, minOf(dbBytes.size, out.size))
        for ((pageNo, pageBytes) in committed) {
            val dst = (pageNo - 1) * pageSize
            if (dst >= 0 && dst + pageSize <= out.size) {
                System.arraycopy(pageBytes, 0, out, dst, pageSize)
            }
            pageBytes.fill(0)
        }
        if (out.size >= 32) {
            out[18] = 1
            out[19] = 1
            writeBeInt(out, 28, finalDbPages)
        }
        return out
    }

    internal fun walChecksum(
        buf: ByteArray,
        offset: Int,
        length: Int,
        initS0: Int,
        initS1: Int,
        bigEndian: Boolean,
    ): Pair<Int, Int> {
        var s0 = initS0
        var s1 = initS1
        var i = 0
        while (i + 8 <= length) {
            val x0 = if (bigEndian) readBeInt(buf, offset + i) else readLeInt(buf, offset + i)
            val x1 = if (bigEndian) readBeInt(buf, offset + i + 4) else readLeInt(buf, offset + i + 4)
            s0 += x0 + s1
            s1 += x1 + s0
            i += 8
        }
        return s0 to s1
    }

    private fun readBeInt(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun readLeInt(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeBeInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    internal fun normalizeMac(raw: String?): String? {
        val trimmed = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
        if (MAC_REGEX.matches(trimmed)) return trimmed
        val hexOnly = trimmed.replace(":", "").replace("-", "")
        if (hexOnly.length == 12 && hexOnly.all { it in '0'..'9' || it in 'A'..'F' }) {
            return hexOnly.chunked(2).joinToString(":")
        }
        return null
    }
}
