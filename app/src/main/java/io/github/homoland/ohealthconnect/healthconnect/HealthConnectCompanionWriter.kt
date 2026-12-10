package io.github.homoland.ohealthconnect.healthconnect

import android.content.Context
import android.os.Build
import io.github.homoland.ohealthconnect.BridgeLog
import java.util.concurrent.Executors

internal data class CompanionWriteSummary(
    val insertedCount: Int,
    val queuedCount: Int,
    val scaleInsertedCount: Int = 0,
    val skinTempInsertedCount: Int = 0,
)

internal object HealthConnectCompanionWriter {
    private val lock = Any()
    private val asyncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OHB-HC-Companion").apply { isDaemon = true }
    }

    fun ingest(context: Context, rawPayload: String): CompanionWriteSummary {
        val appContext = context.applicationContext
        val incoming = HealthConnectPayloadCodec.decode(rawPayload)
        if (incoming.isEmpty) {
            return CompanionWriteSummary(
                insertedCount = 0,
                queuedCount = HealthConnectCompanionStore.pendingCount(appContext),
            )
        }
        return synchronized(lock) {
            val existing = HealthConnectCompanionStore.load(appContext)
            val merged = HealthConnectCompanionStore.merge(existing, incoming)
            flushLocked(appContext, merged)
        }
    }

    fun flushAsync(context: Context, onComplete: ((CompanionWriteSummary) -> Unit)? = null) {
        val appContext = context.applicationContext
        asyncExecutor.execute {
            val summary = synchronized(lock) {
                val pending = HealthConnectCompanionStore.load(appContext)
                if (pending.isEmpty) {
                    CompanionWriteSummary(0, 0)
                } else {
                    flushLocked(appContext, pending)
                }
            }
            onComplete?.invoke(summary)
        }
    }

    private fun flushLocked(context: Context, pending: CompanionSyncPayload): CompanionWriteSummary {
        if (Build.VERSION.SDK_INT < 34) {
            HealthConnectCompanionStore.save(context, CompanionSyncPayload())
            return CompanionWriteSummary(0, 0)
        }

        val allowLbm = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_LEAN_BODY_MASS)
        val allowBone = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BONE_MASS)
        val allowWater = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BODY_WATER_MASS)
        val allowBmr = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BMR)
        val allowSkinTemp = Build.VERSION.SDK_INT >= 35 &&
            PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_SKIN_TEMP)

        val scaleRecords = mutableListOf<android.health.connect.datatypes.Record>()

        val lbmSynced = if (allowLbm) {
            val items = pending.scaleSamples.filter { it.leanBodyMassKg != null }
            items.forEach { scaleRecords += PlatformHealthConnectApi34.leanBodyMassRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }
        val boneSynced = if (allowBone) {
            val items = pending.scaleSamples.filter { it.boneMassKg != null }
            items.forEach { scaleRecords += PlatformHealthConnectApi34.boneMassRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }
        val waterSynced = if (allowWater) {
            val items = pending.scaleSamples.filter { it.bodyWaterMassKg != null }
            items.forEach { scaleRecords += PlatformHealthConnectApi34.bodyWaterMassRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }
        val bmrSynced = if (allowBmr) {
            val items = pending.scaleSamples.filter { it.bmrKcalPerDay != null }
            items.forEach { scaleRecords += PlatformHealthConnectApi34.basalMetabolicRateRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }

        var scaleInserted = 0
        var scaleInsertSucceeded = true
        if (scaleRecords.isNotEmpty()) {
            val scaleRes = PlatformHealthConnectApi34.insertRecordsDetailed(context, scaleRecords)
            scaleInserted = scaleRes.insertedCount
            scaleInsertSucceeded = scaleRes.allSucceeded
        }

        var skinTempInserted = 0
        var skinTempInsertSucceeded = true
        val skinSynced = if (allowSkinTemp && pending.wristTempSessions.isNotEmpty()) {
            runCatching {
                val skinTempRecords = pending.wristTempSessions.map { PlatformSkinTempApi35.skinTemperatureRecord(it) }
                val skinRes = PlatformHealthConnectApi34.insertRecordsDetailed(context, skinTempRecords)
                skinTempInserted = skinRes.insertedCount
                skinTempInsertSucceeded = skinRes.allSucceeded
            }.onFailure { error ->
                skinTempInsertSucceeded = false
                BridgeLog.e("HC companion skinTemp write failed: ${error.javaClass.simpleName}", error)
            }
            true
        } else {
            false
        }

        val totalInserted = scaleInserted + skinTempInserted
        if (totalInserted > 0) {
            HealthConnectCompanionStore.recordSuccess(context, totalInserted, System.currentTimeMillis())
        }

        val remainingScales = pending.scaleSamples.mapNotNull { sample ->
            val updated = if (scaleInsertSucceeded) {
                sample.copy(
                    leanBodyMassKg = if (lbmSynced) null else sample.leanBodyMassKg,
                    boneMassKg = if (boneSynced) null else sample.boneMassKg,
                    bodyWaterMassKg = if (waterSynced) null else sample.bodyWaterMassKg,
                    bmrKcalPerDay = if (bmrSynced) null else sample.bmrKcalPerDay,
                )
            } else {
                sample
            }
            val hasAnyDetail = updated.leanBodyMassKg != null ||
                updated.boneMassKg != null ||
                updated.bodyWaterMassKg != null ||
                updated.bmrKcalPerDay != null
            if (hasAnyDetail) updated else null
        }

        val remainingTemps = when {
            Build.VERSION.SDK_INT < 35 -> emptyList()
            skinSynced && skinTempInsertSucceeded -> emptyList()
            else -> pending.wristTempSessions
        }

        val nextPending = CompanionSyncPayload(scaleSamples = remainingScales, wristTempSessions = remainingTemps)
        HealthConnectCompanionStore.save(context, nextPending)
        val queuedCount = remainingScales.size + remainingTemps.size
        if (scaleRecords.isNotEmpty() || skinSynced) {
            BridgeLog.i(
                "HC companion inserted records count=$totalInserted scale=$scaleInserted " +
                    "skinTemp=$skinTempInserted queued=$queuedCount",
            )
        }
        return CompanionWriteSummary(
            insertedCount = totalInserted,
            queuedCount = queuedCount,
            scaleInsertedCount = scaleInserted,
            skinTempInsertedCount = skinTempInserted,
        )
    }
}
