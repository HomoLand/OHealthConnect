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
    val allSucceeded: Boolean = true,
    val scaleQueuedCount: Int = 0,
    val skinTempQueuedCount: Int = 0,
    val scaleSucceeded: Boolean = true,
    val skinTempSucceeded: Boolean = true,
)

internal object HealthConnectCompanionWriter {
    private const val SKIN_TEMP_BATCH_SIZE = 25
    private val lock = Any()
    private val asyncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OHB-HC-Companion").apply { isDaemon = true }
    }

    fun ingest(context: Context, rawPayload: String): CompanionWriteSummary {
        val appContext = context.applicationContext
        val incoming = HealthConnectPayloadCodec.decodeOrNull(rawPayload) ?: run {
            BridgeLog.e("HC companion rejected malformed or oversized payload (len=${rawPayload.length})")
            return CompanionWriteSummary(
                insertedCount = 0,
                queuedCount = HealthConnectCompanionStore.pendingCount(appContext),
                allSucceeded = false,
                scaleSucceeded = false,
                skinTempSucceeded = false,
            )
        }
        return synchronized(lock) {
            val existing = HealthConnectCompanionStore.load(appContext)
            if (incoming.isEmpty) {
                return@synchronized CompanionWriteSummary(
                    insertedCount = 0,
                    queuedCount = existing.scaleSamples.size + existing.wristTempSessions.size,
                    allSucceeded = true,
                    scaleQueuedCount = existing.scaleSamples.size,
                    skinTempQueuedCount = existing.wristTempSessions.size,
                )
            }
            val merged = HealthConnectCompanionStore.merge(existing, incoming)
            flushLocked(appContext, merged)
        }
    }

    fun flushAsync(context: Context, onComplete: ((CompanionWriteSummary) -> Unit)? = null) {
        val appContext = context.applicationContext
        asyncExecutor.execute {
            val summary = runCatching {
                synchronized(lock) {
                    val pending = HealthConnectCompanionStore.load(appContext)
                    if (pending.isEmpty) {
                        CompanionWriteSummary(0, 0)
                    } else {
                        flushLocked(appContext, pending)
                    }
                }
            }.onFailure { err ->
                BridgeLog.e("HC companion async flush failed", err)
            }.getOrElse {
                CompanionWriteSummary(0, HealthConnectCompanionStore.pendingCount(appContext), allSucceeded = false)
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

        return flushWithPlatform(
            context = context,
            pending = pending,
            allowLbm = allowLbm,
            allowBone = allowBone,
            allowWater = allowWater,
            allowBmr = allowBmr,
            allowSkinTemp = allowSkinTemp,
            recordBuilder = PlatformRecordBuilder,
            insertRecords = { recs, batchSize -> PlatformHealthConnectApi34.insertRecordsDetailed(context, recs, batchSize) },
            deleteSupersededSkinTemp = { ids ->
                if (Build.VERSION.SDK_INT >= 35) PlatformSkinTempApi35.deleteSkinTempRecordsByClientIds(context, ids) else true
            },
        )
    }

    internal enum class ScaleMetricKind { LBM, BONE, WATER, BMR }

    internal interface RecordBuilder<R> {
        fun leanBodyMass(sample: ExtractedScaleSample): R
        fun boneMass(sample: ExtractedScaleSample): R
        fun bodyWaterMass(sample: ExtractedScaleSample): R
        fun bmr(sample: ExtractedScaleSample): R
        fun skinTemperature(session: WristTempSession): R
    }

    private object PlatformRecordBuilder : RecordBuilder<android.health.connect.datatypes.Record> {
        override fun leanBodyMass(sample: ExtractedScaleSample) = PlatformHealthConnectApi34.leanBodyMassRecord(sample)
        override fun boneMass(sample: ExtractedScaleSample) = PlatformHealthConnectApi34.boneMassRecord(sample)
        override fun bodyWaterMass(sample: ExtractedScaleSample) = PlatformHealthConnectApi34.bodyWaterMassRecord(sample)
        override fun bmr(sample: ExtractedScaleSample) = PlatformHealthConnectApi34.basalMetabolicRateRecord(sample)
        override fun skinTemperature(session: WristTempSession) = PlatformSkinTempApi35.skinTemperatureRecord(session)
    }

    internal fun <R> flushWithPlatform(
        context: Context,
        pending: CompanionSyncPayload,
        allowLbm: Boolean,
        allowBone: Boolean,
        allowWater: Boolean,
        allowBmr: Boolean,
        allowSkinTemp: Boolean,
        recordBuilder: RecordBuilder<R>,
        insertRecords: (List<R>, Int) -> PlatformHealthConnectApi34.InsertBatchResult,
        deleteSupersededSkinTemp: (List<String>) -> Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
    ): CompanionWriteSummary {
        val scaleRecords = mutableListOf<R>()
        val scaleRecordRefs = mutableListOf<Pair<Long, ScaleMetricKind>>()
        val clearLbm = HashSet<Long>()
        val clearBone = HashSet<Long>()
        val clearWater = HashSet<Long>()
        val clearBmr = HashSet<Long>()

        fun addSafeScaleRecords(
            allowed: Boolean,
            kind: ScaleMetricKind,
            items: List<ExtractedScaleSample>,
            clearSet: MutableSet<Long>,
            build: (ExtractedScaleSample) -> R,
        ) {
            if (!allowed || items.isEmpty()) return
            for (sample in items) {
                runCatching { build(sample) }
                    .onSuccess {
                        scaleRecords += it
                        scaleRecordRefs += (sample.timestampMs to kind)
                    }
                    .onFailure { err ->
                        clearSet += sample.timestampMs
                        BridgeLog.e("HC companion invalid scale record skipped", err)
                    }
            }
        }

        addSafeScaleRecords(allowLbm, ScaleMetricKind.LBM, pending.scaleSamples.filter { it.leanBodyMassKg != null }, clearLbm) {
            recordBuilder.leanBodyMass(it)
        }
        addSafeScaleRecords(allowBone, ScaleMetricKind.BONE, pending.scaleSamples.filter { it.boneMassKg != null }, clearBone) {
            recordBuilder.boneMass(it)
        }
        addSafeScaleRecords(allowWater, ScaleMetricKind.WATER, pending.scaleSamples.filter { it.bodyWaterMassKg != null }, clearWater) {
            recordBuilder.bodyWaterMass(it)
        }
        addSafeScaleRecords(allowBmr, ScaleMetricKind.BMR, pending.scaleSamples.filter { it.bmrKcalPerDay != null }, clearBmr) {
            recordBuilder.bmr(it)
        }

        var scaleInserted = 0
        var scaleInsertSucceeded = true
        if (scaleRecords.isNotEmpty()) {
            val scaleRes = insertRecords(scaleRecords, 500)
            scaleInserted = scaleRes.insertedCount
            scaleInsertSucceeded = scaleRes.allSucceeded
            val handledIndices = scaleRes.succeededIndices + scaleRes.invalidDroppedIndices
            for (idx in handledIndices) {
                val (ts, kind) = scaleRecordRefs.getOrNull(idx) ?: continue
                when (kind) {
                    ScaleMetricKind.LBM -> clearLbm += ts
                    ScaleMetricKind.BONE -> clearBone += ts
                    ScaleMetricKind.WATER -> clearWater += ts
                    ScaleMetricKind.BMR -> clearBmr += ts
                }
            }
        }

        var skinTempInserted = 0
        var skinTempInsertSucceeded = true
        val clearTemp = HashSet<Long>()
        val skinSynced = if (allowSkinTemp && pending.wristTempSessions.isNotEmpty()) {
            val skinTempRecords = mutableListOf<R>()
            val skinTempTimestamps = mutableListOf<Long>()
            for (session in pending.wristTempSessions) {
                runCatching { recordBuilder.skinTemperature(session) }
                    .onSuccess {
                        skinTempRecords += it
                        skinTempTimestamps += session.startTimeMs
                    }
                    .onFailure { err ->
                        clearTemp += session.startTimeMs
                        BridgeLog.e("HC companion invalid skinTemp session skipped", err)
                    }
            }
            if (skinTempRecords.isNotEmpty()) {
                runCatching {
                    val skinRes = insertRecords(skinTempRecords, SKIN_TEMP_BATCH_SIZE)
                    skinTempInserted = skinRes.insertedCount
                    skinTempInsertSucceeded = skinRes.allSucceeded
                    val handledIndices = skinRes.succeededIndices + skinRes.invalidDroppedIndices
                    for (idx in handledIndices) {
                        skinTempTimestamps.getOrNull(idx)?.let { clearTemp += it }
                    }
                }.onFailure { error ->
                    skinTempInsertSucceeded = false
                    BridgeLog.e("HC companion skinTemp write failed: ${error.javaClass.simpleName}", error)
                }
            }
            true
        } else {
            false
        }

        var remainingSuperseded = if (sdkInt < 35) emptyList() else pending.supersededSkinTempClientIds
        if (allowSkinTemp && pending.supersededSkinTempClientIds.isNotEmpty() && skinTempInsertSucceeded) {
            val deleted = runCatching {
                deleteSupersededSkinTemp(pending.supersededSkinTempClientIds)
            }.onFailure { err ->
                BridgeLog.e("HC companion skinTemp delete failed: ${err.javaClass.simpleName}", err)
            }.getOrDefault(false)
            if (deleted) {
                remainingSuperseded = emptyList()
            }
        }

        val totalInserted = scaleInserted + skinTempInserted
        if (totalInserted > 0) {
            HealthConnectCompanionStore.recordSuccess(context, totalInserted, nowMsProvider())
        }

        val remainingScales = pending.scaleSamples.mapNotNull { sample ->
            val updated = sample.copy(
                leanBodyMassKg = if (sample.timestampMs in clearLbm) null else sample.leanBodyMassKg,
                boneMassKg = if (sample.timestampMs in clearBone) null else sample.boneMassKg,
                bodyWaterMassKg = if (sample.timestampMs in clearWater) null else sample.bodyWaterMassKg,
                bmrKcalPerDay = if (sample.timestampMs in clearBmr) null else sample.bmrKcalPerDay,
            )
            if (updated.hasCompanionMetrics) updated else null
        }

        val remainingTemps = when {
            sdkInt < 35 -> emptyList()
            else -> pending.wristTempSessions.filterNot { it.startTimeMs in clearTemp }
        }

        val nextPending = CompanionSyncPayload(
            scaleSamples = remainingScales,
            wristTempSessions = remainingTemps,
            supersededSkinTempClientIds = remainingSuperseded,
        )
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
            allSucceeded = scaleInsertSucceeded && skinTempInsertSucceeded,
            scaleQueuedCount = remainingScales.size,
            skinTempQueuedCount = remainingTemps.size,
            scaleSucceeded = scaleInsertSucceeded,
            skinTempSucceeded = skinTempInsertSucceeded,
        )
    }
}
