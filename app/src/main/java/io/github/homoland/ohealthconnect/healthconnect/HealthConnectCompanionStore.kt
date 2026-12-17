package io.github.homoland.ohealthconnect.healthconnect

import android.content.Context
import android.content.SharedPreferences
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.ui.ModuleUpdateChecker

internal object HealthConnectCompanionStore {
    private const val PREFS = "ohealthconnect_hc_companion"
    private const val KEY_PAYLOAD = "pending_payload_v1"
    private const val KEY_PENDING_COUNT = "pending_count_v1"
    private const val KEY_LAST_SYNC_MS = "last_sync_ms"
    private const val KEY_LAST_INSERTED = "last_inserted_count"
    private const val KEY_BG_IPC_BLOCKED_MS = "bg_ipc_blocked_ms"
    private const val KEY_EXCLUDE_FROM_RECENTS = "exclude_from_recents"
    private const val KEY_BLE_HRS_BROADCAST_ENABLED = "ble_hrs_broadcast_enabled"
    private const val KEY_LAST_LOOKBACK_DAYS = "last_lookback_days"
    private const val KEY_UPDATE_LAST_CHECK_MS = "update_last_check_ms"
    private const val KEY_UPDATE_LAST_ATTEMPT_MS = "update_last_attempt_ms"
    private const val KEY_UPDATE_CACHED_TAG = "update_cached_tag"
    private const val KEY_UPDATE_CACHED_VERSION = "update_cached_version"
    private const val KEY_UPDATE_CACHED_TITLE = "update_cached_title"
    private const val KEY_UPDATE_CACHED_NOTES = "update_cached_notes"
    private const val KEY_UPDATE_CACHED_HTML_URL = "update_cached_html_url"
    private const val KEY_UPDATE_CACHED_APK_URL = "update_cached_apk_url"
    private const val KEY_UPDATE_CACHED_PUBLISHED_AT = "update_cached_published_at"
    private const val KEY_UPDATE_CACHED_FOR_APP_CODE = "update_cached_for_app_code"
    private const val KEY_UPDATE_CACHED_FOR_APP_NAME = "update_cached_for_app_name"

    fun load(context: Context): CompanionSyncPayload {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PAYLOAD, null)
            ?.takeIf { it.isNotBlank() }
            ?: return CompanionSyncPayload()
        val decoded = HealthConnectPayloadCodec.decodeOrNull(raw)
        if (decoded == null) {
            prefs.edit().remove(KEY_PAYLOAD).putInt(KEY_PENDING_COUNT, 0).commit()
            return CompanionSyncPayload()
        }
        return decoded
    }

    fun save(context: Context, payload: CompanionSyncPayload) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (payload.isEmpty) {
            prefs.edit().putInt(KEY_PENDING_COUNT, 0).remove(KEY_PAYLOAD).commit()
            return
        }
        val (bounded, encoded) = HealthConnectPayloadCodec.encodeBounded(payload)
        val count = bounded.scaleSamples.size + bounded.wristTempSessions.size + bounded.activeCalories.size
        val editor = prefs.edit().putInt(KEY_PENDING_COUNT, count)
        if (bounded.isEmpty) {
            editor.remove(KEY_PAYLOAD)
        } else {
            editor.putString(KEY_PAYLOAD, encoded)
        }
        editor.commit()
    }

    fun merge(existing: CompanionSyncPayload, incoming: CompanionSyncPayload): CompanionSyncPayload {
        val scaleMap = LinkedHashMap<Long, ExtractedScaleSample>()
        existing.scaleSamples.forEach { scaleMap[it.timestampMs] = it }
        incoming.scaleSamples.forEach { newItem ->
            val old = scaleMap[newItem.timestampMs]
            scaleMap[newItem.timestampMs] = if (old == null) {
                newItem
            } else {
                newItem.copy(
                    leanBodyMassKg = newItem.leanBodyMassKg ?: old.leanBodyMassKg,
                    boneMassKg = newItem.boneMassKg ?: old.boneMassKg,
                    bodyWaterMassKg = newItem.bodyWaterMassKg ?: old.bodyWaterMassKg,
                    bmrKcalPerDay = newItem.bmrKcalPerDay ?: old.bmrKcalPerDay,
                    deviceModel = newItem.deviceModel ?: old.deviceModel,
                )
            }
        }
        val mergedScales = scaleMap.values
            .sortedByDescending { it.timestampMs }
            .take(HealthConnectPayloadCodec.MAX_SCALE_SAMPLES)
            .sortedBy { it.timestampMs }

        val tempMap = LinkedHashMap<Long, WristTempSession>()
        existing.wristTempSessions.forEach { tempMap[it.startTimeMs] = it }
        incoming.wristTempSessions.forEach { tempMap[it.startTimeMs] = it }
        val mergedTemps = tempMap.values
            .sortedByDescending { it.startTimeMs }
            .take(HealthConnectPayloadCodec.MAX_TEMP_SESSIONS)
            .sortedBy { it.startTimeMs }

        val mergedSuperseded = (existing.supersededSkinTempClientIds + incoming.supersededSkinTempClientIds)
            .distinct()
            .takeLast(HealthConnectPayloadCodec.MAX_SUPERSEDED_TEMP_IDS)

        val incomingObsSet = incoming.obsoleteActiveCalIds.toHashSet()
        val incomingAcalIds = incoming.activeCalories.mapTo(HashSet()) { it.clientRecordId }

        val acalMap = LinkedHashMap<String, ActiveCalorieEntry>()
        existing.activeCalories.forEach { entry ->
            if (entry.clientRecordId !in incomingObsSet) {
                acalMap[entry.clientRecordId] = entry
            }
        }
        incoming.activeCalories.forEach { newItem ->
            val old = acalMap[newItem.clientRecordId]
            if (old == null || newItem.version >= old.version) {
                acalMap[newItem.clientRecordId] = newItem
            }
        }
        val mergedAcals = acalMap.values
            .sortedByDescending { it.startMs }
            .take(HealthConnectPayloadCodec.MAX_ACTIVE_CAL_ENTRIES)
            .sortedBy { it.startMs }

        val mergedObsoleteAcals = (existing.obsoleteActiveCalIds + incoming.obsoleteActiveCalIds)
            .asSequence()
            .filter { it !in incomingAcalIds }
            .distinct()
            .toList()
            .takeLast(HealthConnectPayloadCodec.MAX_OBSOLETE_ACAL_IDS)

        return CompanionSyncPayload(
            scaleSamples = mergedScales,
            wristTempSessions = mergedTemps,
            supersededSkinTempClientIds = mergedSuperseded,
            activeCalories = mergedAcals,
            obsoleteActiveCalIds = mergedObsoleteAcals,
        )
    }

    fun pendingCount(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getInt(KEY_PENDING_COUNT, -1)
        if (cached >= 0) return cached
        val pending = load(context)
        val computed = pending.scaleSamples.size + pending.wristTempSessions.size + pending.activeCalories.size
        prefs.edit().putInt(KEY_PENDING_COUNT, computed).commit()
        return computed
    }

    fun recordSuccess(context: Context, insertedCount: Int, timestampMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SYNC_MS, timestampMs)
            .putInt(KEY_LAST_INSERTED, insertedCount)
            .commit()
    }

    fun lastSyncTimeMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_SYNC_MS, 0L)

    fun lastInsertedCount(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_LAST_INSERTED, 0)

    fun lastBackgroundIpcBlockedMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_BG_IPC_BLOCKED_MS, 0L)

    fun recordBackgroundIpcBlocked(context: Context, timestampMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_BG_IPC_BLOCKED_MS, timestampMs)
            .commit()
    }

    fun clearBackgroundIpcBlocked(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_BG_IPC_BLOCKED_MS)
            .commit()
    }

    fun isExcludeFromRecents(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_EXCLUDE_FROM_RECENTS, false)

    fun setExcludeFromRecents(context: Context, exclude: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EXCLUDE_FROM_RECENTS, exclude)
            .commit()
    }

    fun isBleHrsBroadcastEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BLE_HRS_BROADCAST_ENABLED, false)

    fun setBleHrsBroadcastEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BLE_HRS_BROADCAST_ENABLED, enabled)
            .commit()
    }

    fun lastLookbackDays(context: Context): Int =
        HealthConnectSyncPolicy.clampLookbackDays(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_LAST_LOOKBACK_DAYS, HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS),
        )

    fun setLastLookbackDays(context: Context, days: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LAST_LOOKBACK_DAYS, HealthConnectSyncPolicy.clampLookbackDays(days))
            .commit()
    }

    fun saveCachedRelease(
        context: Context,
        release: ModuleUpdateChecker.ReleaseInfo,
        checkedAtMs: Long,
        appVersionName: String = BuildConfig.VERSION_NAME,
        appVersionCode: Int = BuildConfig.VERSION_CODE,
    ) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_UPDATE_LAST_CHECK_MS, checkedAtMs)
            .putLong(KEY_UPDATE_LAST_ATTEMPT_MS, checkedAtMs)
            .putInt(KEY_UPDATE_CACHED_FOR_APP_CODE, appVersionCode)
            .putString(KEY_UPDATE_CACHED_FOR_APP_NAME, appVersionName)
            .putString(KEY_UPDATE_CACHED_TAG, release.tagName)
            .putString(KEY_UPDATE_CACHED_VERSION, release.versionName)
            .putString(KEY_UPDATE_CACHED_TITLE, release.title)
            .putString(KEY_UPDATE_CACHED_NOTES, release.notes)
            .putString(KEY_UPDATE_CACHED_HTML_URL, release.htmlUrl)
        if (release.apkDownloadUrl != null) {
            editor.putString(KEY_UPDATE_CACHED_APK_URL, release.apkDownloadUrl)
        } else {
            editor.remove(KEY_UPDATE_CACHED_APK_URL)
        }
        if (release.publishedAt != null) {
            editor.putString(KEY_UPDATE_CACHED_PUBLISHED_AT, release.publishedAt)
        } else {
            editor.remove(KEY_UPDATE_CACHED_PUBLISHED_AT)
        }
        editor.commit()
    }

    fun recordUpdateAttempt(context: Context, attemptedAtMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_UPDATE_LAST_ATTEMPT_MS, attemptedAtMs)
            .commit()
    }

    fun loadCachedRelease(
        context: Context,
        expectedAppVersionName: String = BuildConfig.VERSION_NAME,
        expectedAppVersionCode: Int = BuildConfig.VERSION_CODE,
    ): ModuleUpdateChecker.ReleaseInfo? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cachedAppCode = prefs.getInt(KEY_UPDATE_CACHED_FOR_APP_CODE, Int.MIN_VALUE)
        val cachedAppName = prefs.getString(KEY_UPDATE_CACHED_FOR_APP_NAME, null)
        if (cachedAppCode != expectedAppVersionCode || cachedAppName != expectedAppVersionName) {
            return null
        }
        val tagName = prefs.getString(KEY_UPDATE_CACHED_TAG, null)?.takeIf { it.isNotBlank() } ?: return null
        val versionName = prefs.getString(KEY_UPDATE_CACHED_VERSION, null)?.takeIf { it.isNotBlank() } ?: return null
        val htmlUrl = prefs.getString(KEY_UPDATE_CACHED_HTML_URL, null)?.takeIf { it.isNotBlank() } ?: return null
        val title = prefs.getString(KEY_UPDATE_CACHED_TITLE, null).orEmpty().ifBlank { tagName }
        val notes = prefs.getString(KEY_UPDATE_CACHED_NOTES, null).orEmpty()
        val apkUrl = prefs.getString(KEY_UPDATE_CACHED_APK_URL, null)?.takeIf { it.isNotBlank() }
        val publishedAt = prefs.getString(KEY_UPDATE_CACHED_PUBLISHED_AT, null)?.takeIf { it.isNotBlank() }
        return ModuleUpdateChecker.ReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            title = title,
            notes = notes,
            htmlUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            publishedAt = publishedAt,
        )
    }

    fun lastUpdateCheckMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_UPDATE_LAST_CHECK_MS, 0L)

    fun lastUpdateAttemptMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_UPDATE_LAST_ATTEMPT_MS, 0L)

    fun isStatusPrefKey(key: String?): Boolean =
        key == KEY_BG_IPC_BLOCKED_MS || key == KEY_LAST_SYNC_MS || key == KEY_PENDING_COUNT

    fun registerPrefsListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterPrefsListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(listener)
    }
}
