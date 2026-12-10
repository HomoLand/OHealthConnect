package io.github.homoland.ohealthconnect.healthconnect

import android.content.Context

internal object HealthConnectCompanionStore {
    private const val PREFS = "ohealthconnect_hc_companion"
    private const val KEY_PAYLOAD = "pending_payload_v1"
    private const val KEY_LAST_SYNC_MS = "last_sync_ms"
    private const val KEY_LAST_INSERTED = "last_inserted_count"

    fun load(context: Context): CompanionSyncPayload {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PAYLOAD, null)
            ?.takeIf { it.isNotBlank() }
            ?: return CompanionSyncPayload()
        return HealthConnectPayloadCodec.decode(raw)
    }

    fun save(context: Context, payload: CompanionSyncPayload) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (payload.isEmpty) {
            editor.remove(KEY_PAYLOAD)
        } else {
            editor.putString(KEY_PAYLOAD, HealthConnectPayloadCodec.encode(payload))
        }
        editor.apply()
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

        return CompanionSyncPayload(scaleSamples = mergedScales, wristTempSessions = mergedTemps)
    }

    fun pendingCount(context: Context): Int {
        val pending = load(context)
        return pending.scaleSamples.size + pending.wristTempSessions.size
    }

    fun recordSuccess(context: Context, insertedCount: Int, timestampMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SYNC_MS, timestampMs)
            .putInt(KEY_LAST_INSERTED, insertedCount)
            .apply()
    }

    fun lastSyncTimeMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_SYNC_MS, 0L)

    fun lastInsertedCount(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_LAST_INSERTED, 0)
}
