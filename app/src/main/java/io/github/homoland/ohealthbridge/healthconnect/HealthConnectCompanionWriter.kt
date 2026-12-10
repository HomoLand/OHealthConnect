package io.github.homoland.ohealthbridge.healthconnect

import android.content.Context
import android.os.Build
import io.github.homoland.ohealthbridge.BridgeLog
import java.util.concurrent.Executors

internal data class CompanionWriteSummary(
    val insertedCount: Int,
    val queuedCount: Int,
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

        var totalInserted = 0
        val records = mutableListOf<android.health.connect.datatypes.Record>()

        val lbmSynced = if (allowLbm) {
            val items = pending.scaleSamples.filter { it.leanBodyMassKg != null }
            items.forEach { records += PlatformHealthConnectApi34.leanBodyMassRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }
        val boneSynced = if (allowBone) {
            val items = pending.scaleSamples.filter { it.boneMassKg != null }
            items.forEach { records += PlatformHealthConnectApi34.boneMassRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }
        val waterSynced = if (allowWater) {
            val items = pending.scaleSamples.filter { it.bodyWaterMassKg != null }
            items.forEach { records += PlatformHealthConnectApi34.bodyWaterMassRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }
        val bmrSynced = if (allowBmr) {
            val items = pending.scaleSamples.filter { it.bmrKcalPerDay != null }
            items.forEach { records += PlatformHealthConnectApi34.basalMetabolicRateRecord(it) }
            items.isNotEmpty()
        } else {
            false
        }

        val skinSynced = if (allowSkinTemp && pending.wristTempSessions.isNotEmpty()) {
            pending.wristTempSessions.forEach { records += PlatformSkinTempApi35.skinTemperatureRecord(it) }
            true
        } else {
            false
        }

        val insertSucceeded = if (records.isNotEmpty()) {
            PlatformHealthConnectApi34.insertRecords(context, records).also { ok ->
                if (ok) {
                    totalInserted = records.size
                    HealthConnectCompanionStore.recordSuccess(context, totalInserted, System.currentTimeMillis())
                    BridgeLog.i("HC companion inserted records count=${records.size}")
                }
            }
        } else {
            true
        }

        val remainingScales = pending.scaleSamples.mapNotNull { sample ->
            val updated = if (insertSucceeded) {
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
            insertSucceeded && skinSynced -> emptyList()
            else -> pending.wristTempSessions
        }

        val nextPending = CompanionSyncPayload(scaleSamples = remainingScales, wristTempSessions = remainingTemps)
        HealthConnectCompanionStore.save(context, nextPending)
        return CompanionWriteSummary(
            insertedCount = totalInserted,
            queuedCount = remainingScales.size + remainingTemps.size,
        )
    }
}
