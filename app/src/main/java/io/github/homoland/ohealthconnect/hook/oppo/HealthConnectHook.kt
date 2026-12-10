package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.health.connect.datatypes.Device
import android.health.connect.datatypes.Record
import android.os.Build
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.healthconnect.CompanionSyncPayload
import io.github.homoland.ohealthconnect.healthconnect.ExtractedScaleSample
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectPayloadCodec
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectSyncPolicy
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectSyncStatus
import io.github.homoland.ohealthconnect.healthconnect.PlatformHealthConnectApi34
import io.github.homoland.ohealthconnect.healthconnect.ScaleBodyCompositionExtractor
import io.github.homoland.ohealthconnect.healthconnect.SyncProgressSnapshot
import io.github.homoland.ohealthconnect.healthconnect.WristTempDailyStat
import io.github.homoland.ohealthconnect.healthconnect.WristTempPoint
import io.github.homoland.ohealthconnect.healthconnect.WristTempSession
import io.github.homoland.ohealthconnect.healthconnect.WristTempSessionGrouper
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-channel Health Connect enhancement installed inside OPPO Health:
 * 1) Writes host-permitted missing/higher-granularity records directly via Android 14+ HealthConnectManager.
 * 2) Extracts additional body-composition and Android 15+ wrist-temperature sessions to the OHealth Connect companion app.
 */
internal object HealthConnectHook {
    const val ACTION_REQUEST_HC_SYNC = "io.github.homoland.ohealthconnect.ACTION_REQUEST_HC_SYNC"
    const val EXTRA_FULL_BACKFILL = "full_backfill"
    const val EXTRA_REQUEST_ID = HealthConnectSyncStatus.EXTRA_REQUEST_ID
    const val EXTRA_EMIT_STATUS = "emit_status"
    private const val LOCK_FILE_NAME = "ohealthconnect_hc_sync.lock"
    private const val WATERMARKS_FILE_NAME = "ohealthconnect_hc_watermarks.json"
    private const val LAST_REQUEST_FILE_NAME = "ohealthconnect_hc_last_req.txt"
    private const val FULL_SYNC_DEBOUNCE_MS = 30_000L
    private const val PAGE_SIZE = 5000
    private const val HR_INSERT_BATCH_SIZE = 100
    private const val LOCK_WAIT_ATTEMPTS = 150
    private const val LOCK_WAIT_INTERVAL_MS = 100L

    private const val TABLE_SPORT_DATA_DETAIL = 1001
    private const val TABLE_HEART_RATE = 1008
    private const val TABLE_SPO2 = 1014
    private const val TABLE_WEIGHT_BODY_FAT = 1021
    private const val TABLE_WRIST_TEMPERATURE = 1063
    private const val TABLE_WRIST_TEMPERATURE_STAT = 1064
    private const val TABLE_PHYSICAL_MENTAL_STATUS = 1073

    private data class CollectedBatch(
        val records: List<Record>,
        val maxTimestampMs: Long?,
    )

    private data class CompanionSyncResult(
        val ok: Boolean,
        val inserted: Int,
        val scaleInserted: Int,
        val skinTempInserted: Int,
    )

    private val syncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OHB-HC-Sync").apply { isDaemon = true }
    }
    private val fullSyncQueued = AtomicBoolean(false)
    private val lastFullSyncMs = AtomicLong(0L)
    private val receiverRegistered = AtomicBoolean(false)

    fun install(cl: ClassLoader) {
        if (Build.VERSION.SDK_INT < 34) {
            BridgeLog.i("HealthConnectHook skipped on API < 34")
            return
        }

        XposedApi.hookAfter(Application::class.java, "onCreate") { chain, result ->
            (chain.thisObject as? Application)?.let { app ->
                runCatching { registerSyncReceiver(cl, app) }
            }
            result
        }
        OppoReflect.context()?.let { ctx ->
            runCatching { registerSyncReceiver(cl, ctx) }
        }

        val managerClass = XposedApi.findClass(cl, OppoHostContract.HC_DATA_MANAGER)
        XposedApi.hookAfter(managerClass, "C4") { _, result ->
            scheduleFullSync(cl)
            result
        }
        XposedApi.hookAfter(managerClass, "h") { _, result ->
            scheduleFullSync(cl)
            result
        }

        val storeClassNames = listOf(
            OppoHostContract.HC_HRV_STORE,
            OppoHostContract.HC_WEIGHT_STORE,
            OppoHostContract.HC_HEART_RATE_STORE,
            OppoHostContract.HC_SPO2_STORE,
            OppoHostContract.HC_DAILY_ACTIVITY_STORE,
        )
        storeClassNames.forEach { className ->
            val storeClass = XposedApi.findClass(cl, className)
            XposedApi.hookBefore(storeClass, "a") { _ ->
                scheduleFullSync(cl)
            }
        }

        listOf(
            OppoHostContract.PHYSICAL_MENTAL_STORE,
            OppoHostContract.WRIST_TEMPERATURE_STORE,
            OppoHostContract.WRIST_TEMPERATURE_STAT_STORE,
        ).forEach { storeName ->
            val dataStoreClass = XposedApi.findClass(cl, storeName)
            XposedApi.hookAfter(dataStoreClass, "b") { chain, result ->
                if ((result as? Number)?.toInt() == 0) {
                    val items = chain.args.firstOrNull() as? List<*>
                    val first = items?.firstOrNull()
                    if (first != null) {
                        val fallbackSsoid = OppoReflect.readString(first, "getSsoid")?.takeIf { it.isNotBlank() }
                        scheduleFullSync(cl, force = false, fullBackfill = false, fallbackSsoid = fallbackSsoid)
                    }
                }
                result
            }
        }

        val mapperClass = XposedApi.findClass(cl, OppoHostContract.BOOHEE_WEIGHT_MAPPER)
        XposedApi.hookAfter(mapperClass, "d") { _, result ->
            if (result != null) scheduleSingleScaleRecord(cl, result)
            result
        }

        val serviceClass = XposedApi.findClass(cl, OppoHostContract.WEIGHT_SCALE_SERVICE_IMPL)
        XposedApi.hookAfter(serviceClass, "r0") { _, result ->
            if (result != null) scheduleSingleScaleRecord(cl, result)
            result
        }

        BridgeLog.i("HealthConnectHook installed (API ${Build.VERSION.SDK_INT})")
    }

    private fun registerSyncReceiver(cl: ClassLoader, context: Context) {
        val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        val allowed = processName == BridgeConstants.TARGET_PACKAGE ||
            processName == "${BridgeConstants.TARGET_PACKAGE}:SportDaemonService"
        if (!allowed) return
        if (!receiverRegistered.compareAndSet(false, true)) return

        val appContext = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == ACTION_REQUEST_HC_SYNC) {
                    val fullBackfill = intent.getBooleanExtra(EXTRA_FULL_BACKFILL, false)
                    val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
                    val emitStatus = intent.getBooleanExtra(EXTRA_EMIT_STATUS, requestId != null)
                    BridgeLog.i(
                        "HC sync requested via foreground broadcast (fullBackfill=$fullBackfill, req=$requestId, emitStatus=$emitStatus)",
                    )
                    scheduleFullSync(
                        cl = cl,
                        force = true,
                        fullBackfill = fullBackfill,
                        requestId = requestId,
                        emitStatus = emitStatus,
                    )
                }
            }
        }
        runCatching {
            appContext.registerReceiver(receiver, IntentFilter(ACTION_REQUEST_HC_SYNC), Context.RECEIVER_EXPORTED)
        }.onFailure {
            receiverRegistered.set(false)
            BridgeLog.e("HC broadcast receiver register failed: ${it.javaClass.simpleName}")
        }
    }

    private fun scheduleFullSync(
        cl: ClassLoader,
        force: Boolean = false,
        fullBackfill: Boolean = false,
        fallbackSsoid: String? = null,
        requestId: String? = null,
        emitStatus: Boolean = false,
    ) {
        if (Build.VERSION.SDK_INT < 34) return
        val bypassDebounce = force || fullBackfill
        val now = System.currentTimeMillis()
        if (!bypassDebounce && now - lastFullSyncMs.get() < FULL_SYNC_DEBOUNCE_MS) return
        if (!bypassDebounce) {
            if (!fullSyncQueued.compareAndSet(false, true)) return
        } else {
            fullSyncQueued.set(true)
        }

        syncExecutor.execute {
            try {
                if (requestId != null) {
                    val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
                    if (processName == "${BridgeConstants.TARGET_PACKAGE}:SportDaemonService") {
                        // Let the main process claim manual foreground sync requests first when alive.
                        Thread.sleep(150L)
                    }
                }
                val runStart = System.currentTimeMillis()
                if (!bypassDebounce && runStart - lastFullSyncMs.get() < FULL_SYNC_DEBOUNCE_MS) return@execute
                lastFullSyncMs.set(runStart)
                runFullSync(
                    cl = cl,
                    fullBackfill = fullBackfill,
                    waitForLock = bypassDebounce,
                    fallbackSsoid = fallbackSsoid,
                    requestId = requestId,
                    emitStatus = emitStatus,
                )
            } catch (error: Throwable) {
                BridgeLog.e("HC full sync failed: ${error.javaClass.simpleName}", error)
            } finally {
                fullSyncQueued.set(false)
            }
        }
    }

    private fun scheduleSingleScaleRecord(cl: ClassLoader, weightBodyFat: Any) {
        if (Build.VERSION.SDK_INT < 34) return
        val sample = extractScaleSample(weightBodyFat) ?: return
        syncExecutor.execute {
            try {
                val context = OppoReflect.context()?.applicationContext ?: return@execute
                val hostRecords = mutableListOf<Record>()
                if (PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_WEIGHT)) {
                    hostRecords += PlatformHealthConnectApi34.weightRecord(
                        timestampMs = sample.timestampMs,
                        zoneOffsetSeconds = sample.zoneOffsetSeconds,
                        weightKg = sample.weightKg,
                        deviceModel = sample.deviceModel,
                    )
                }
                if (sample.bodyFatPct != null &&
                    PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BODY_FAT)
                ) {
                    hostRecords += PlatformHealthConnectApi34.bodyFatRecord(
                        timestampMs = sample.timestampMs,
                        zoneOffsetSeconds = sample.zoneOffsetSeconds,
                        bodyFatPct = sample.bodyFatPct,
                        deviceModel = sample.deviceModel,
                    )
                }
                if (sample.heartRateBpm != null &&
                    PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HEART_RATE)
                ) {
                    hostRecords += PlatformHealthConnectApi34.heartRateRecord(
                        startMs = sample.timestampMs,
                        endMs = sample.timestampMs + 1000L,
                        zoneOffsetSeconds = sample.zoneOffsetSeconds,
                        samples = listOf(sample.timestampMs to sample.heartRateBpm.toLong()),
                        clientRecordId = "ohealthconnect-scale-hr-${sample.timestampMs}",
                        clientRecordVersion = sample.timestampMs,
                        deviceType = Device.DEVICE_TYPE_SCALE,
                        deviceModel = sample.deviceModel,
                    )
                }
                if (hostRecords.isNotEmpty()) {
                    PlatformHealthConnectApi34.insertRecords(context, hostRecords)
                }
                val hasCompanionFields = sample.leanBodyMassKg != null ||
                    sample.boneMassKg != null ||
                    sample.bodyWaterMassKg != null ||
                    sample.bmrKcalPerDay != null
                if (hasCompanionFields) {
                    val payload = CompanionSyncPayload(scaleSamples = listOf(sample))
                    sendToCompanion(context, payload)
                }
            } catch (error: Throwable) {
                BridgeLog.e("HC scale fast-sync failed: ${error.javaClass.simpleName}", error)
            }
        }
    }

    private fun runFullSync(
        cl: ClassLoader,
        fullBackfill: Boolean = false,
        waitForLock: Boolean = false,
        fallbackSsoid: String? = null,
        requestId: String? = null,
        emitStatus: Boolean = false,
    ) {
        val context = OppoReflect.context()?.applicationContext ?: return
        withCrossProcessSyncLock(context, waitForLock = waitForLock, requestId = requestId) {
            runFullSyncLocked(
                cl = cl,
                context = context,
                fullBackfill = fullBackfill,
                fallbackSsoid = fallbackSsoid,
                requestId = requestId,
                emitStatus = emitStatus,
            )
        }
    }

    private fun runFullSyncLocked(
        cl: ClassLoader,
        context: Context,
        fullBackfill: Boolean,
        fallbackSsoid: String?,
        requestId: String?,
        emitStatus: Boolean,
    ) {
        val rawSsoid = runCatching { OppoAccount.manager(cl) }.getOrNull()
            ?.let { runCatching { OppoReflect.call(it, "getSsoid") as? String }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
            ?: fallbackSsoid?.takeIf { it.isNotBlank() }
        if (rawSsoid == null) {
            if (requestId != null) {
                claimRequestId(context, requestId)
                if (emitStatus) {
                    emitSyncStatus(
                        context,
                        requestId,
                        SyncProgressSnapshot.error("未获取到 OPPO 健康登录状态，请先打开 OPPO 健康"),
                    )
                }
            }
            return
        }
        val accountKey = runCatching { OppoAccount.hashSsoid(rawSsoid) }.getOrNull()
        if (accountKey == null) {
            if (requestId != null) {
                claimRequestId(context, requestId)
                if (emitStatus) {
                    emitSyncStatus(
                        context,
                        requestId,
                        SyncProgressSnapshot.error("未获取到 OPPO 健康登录状态，请先打开 OPPO 健康"),
                    )
                }
            }
            return
        }

        if (requestId != null) {
            claimRequestId(context, requestId)
            if (emitStatus) {
                emitSyncStatus(
                    context,
                    requestId,
                    SyncProgressSnapshot(
                        state = HealthConnectSyncStatus.STATE_RUNNING,
                        step = 0,
                        totalSteps = HealthConnectSyncStatus.TOTAL_STEPS,
                        stageLabel = "准备同步数据...",
                        fullBackfill = fullBackfill,
                    ),
                )
            }
        }

        val now = System.currentTimeMillis()
        val watermarks = loadWatermarks(context)
        var hostWritten = 0
        var companionWritten = 0
        var hrvCount = 0
        var scaleHostCount = 0
        var spo2Count = 0
        var hrCount = 0
        var distanceCount = 0
        var scaleCompanionCount = 0
        var skinTempCount = 0
        var failedStages = 0

        fun emitStep(step: Int, stageLabel: String) {
            if (requestId == null || !emitStatus) return
            emitSyncStatus(
                context,
                requestId,
                SyncProgressSnapshot(
                    state = HealthConnectSyncStatus.STATE_RUNNING,
                    step = step,
                    totalSteps = HealthConnectSyncStatus.TOTAL_STEPS,
                    stageLabel = stageLabel,
                    fullBackfill = fullBackfill,
                    hostWritten = hostWritten,
                    companionWritten = companionWritten,
                    hrvCount = hrvCount,
                    scaleHostCount = scaleHostCount,
                    spo2Count = spo2Count,
                    hrCount = hrCount,
                    distanceCount = distanceCount,
                    scaleCompanionCount = scaleCompanionCount,
                    skinTempCount = skinTempCount,
                    failedStages = failedStages,
                ),
            )
        }

        try {
            // Step 1/6: HRV
            emitStep(1, "HRV")
            if (PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HRV)) {
                val wmKey = "${accountKey}_hrv"
                val prevWm = watermarks[wmKey] ?: 0L
                val startMs = HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = prevWm,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                )
                val batch = collectHrvRecords(cl, rawSsoid, startMs, now)
                if (batch.records.isNotEmpty()) {
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(context, batch.records)
                    hrvCount += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        val nextWm = HealthConnectSyncPolicy.nextWatermark(prevWm, batch.maxTimestampMs, now)
                        if (nextWm > prevWm) {
                            watermarks[wmKey] = nextWm
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                }
            }

            // Step 2/6: Scale (weight / body fat / scale HR) — query scale samples once for Step 2 & Step 6.
            emitStep(2, "体脂秤")
            val allowWeight = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_WEIGHT)
            val allowBodyFat = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BODY_FAT)
            val allowHr = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HEART_RATE)

            val scaleHostKey = "${accountKey}_scale_host"
            val scaleCompanionKey = "${accountKey}_scale_companion"
            val prevScaleHostWm = watermarks[scaleHostKey] ?: 0L
            val prevScaleCompanionWm = watermarks[scaleCompanionKey] ?: 0L
            val scaleHostStart = HealthConnectSyncPolicy.computeWindowStart(
                storedWatermarkMs = prevScaleHostWm,
                nowMs = now,
                overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                fullBackfill = fullBackfill,
            )
            val scaleCompanionStart = HealthConnectSyncPolicy.computeWindowStart(
                storedWatermarkMs = prevScaleCompanionWm,
                nowMs = now,
                overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                fullBackfill = fullBackfill,
            )
            val scaleQueryStart = minOf(scaleHostStart, scaleCompanionStart)
            val scaleSamples = collectScaleSamples(cl, rawSsoid, scaleQueryStart, now)

            if (allowWeight || allowBodyFat || allowHr) {
                val hostScaleSamples = scaleSamples.filter { it.timestampMs >= scaleHostStart }
                val scaleRecords = mutableListOf<Record>()
                hostScaleSamples.forEach { sample ->
                    if (allowWeight) {
                        scaleRecords += PlatformHealthConnectApi34.weightRecord(
                            timestampMs = sample.timestampMs,
                            zoneOffsetSeconds = sample.zoneOffsetSeconds,
                            weightKg = sample.weightKg,
                            deviceModel = sample.deviceModel,
                        )
                    }
                    if (allowBodyFat && sample.bodyFatPct != null) {
                        scaleRecords += PlatformHealthConnectApi34.bodyFatRecord(
                            timestampMs = sample.timestampMs,
                            zoneOffsetSeconds = sample.zoneOffsetSeconds,
                            bodyFatPct = sample.bodyFatPct,
                            deviceModel = sample.deviceModel,
                        )
                    }
                    if (allowHr && sample.heartRateBpm != null) {
                        scaleRecords += PlatformHealthConnectApi34.heartRateRecord(
                            startMs = sample.timestampMs,
                            endMs = sample.timestampMs + 1000L,
                            zoneOffsetSeconds = sample.zoneOffsetSeconds,
                            samples = listOf(sample.timestampMs to sample.heartRateBpm.toLong()),
                            clientRecordId = "ohealthconnect-scale-hr-${sample.timestampMs}",
                            clientRecordVersion = sample.timestampMs,
                            deviceType = Device.DEVICE_TYPE_SCALE,
                            deviceModel = sample.deviceModel,
                        )
                    }
                }
                if (scaleRecords.isNotEmpty()) {
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(context, scaleRecords)
                    scaleHostCount += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        val nextWm = HealthConnectSyncPolicy.nextWatermark(
                            prevScaleHostWm,
                            hostScaleSamples.maxOfOrNull { it.timestampMs },
                            now,
                        )
                        if (nextWm > prevScaleHostWm) {
                            watermarks[scaleHostKey] = nextWm
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                }
            }

            // Step 3/6: SpO2 (type = 4)
            emitStep(3, "血氧")
            if (PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_SPO2)) {
                val wmKey = "${accountKey}_spo2"
                val prevWm = watermarks[wmKey] ?: 0L
                val startMs = HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = prevWm,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                )
                val batch = collectSpo2Type4Records(cl, rawSsoid, startMs, now)
                if (batch.records.isNotEmpty()) {
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(context, batch.records)
                    spo2Count += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        val nextWm = HealthConnectSyncPolicy.nextWatermark(prevWm, batch.maxTimestampMs, now)
                        if (nextWm > prevWm) {
                            watermarks[wmKey] = nextWm
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                }
            }

            // Step 4/6: High-res Heart Rate (chunked in smaller batches to keep Binder transactions responsive)
            emitStep(4, "心率")
            if (allowHr) {
                val wmKey = "${accountKey}_hr"
                val prevWm = watermarks[wmKey] ?: 0L
                val rawStart = HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = prevWm,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.HIGH_FREQ_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                )
                val minuteAlignedStart = (rawStart / 60_000L) * 60_000L
                val batch = collectHighResHeartRateRecords(cl, rawSsoid, minuteAlignedStart, now)
                if (batch.records.isNotEmpty()) {
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(
                        context = context,
                        records = batch.records,
                        batchSize = HR_INSERT_BATCH_SIZE,
                    )
                    hrCount += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        val nextWm = HealthConnectSyncPolicy.nextWatermark(prevWm, batch.maxTimestampMs, now)
                        if (nextWm > prevWm) {
                            watermarks[wmKey] = nextWm
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                }
            }

            // Step 5/6: Daily Distance
            emitStep(5, "日常距离")
            if (PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_DISTANCE)) {
                val wmKey = "${accountKey}_distance"
                val prevWm = watermarks[wmKey] ?: 0L
                val startMs = HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = prevWm,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.HIGH_FREQ_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                )
                val batch = collectDailyDistanceRecords(cl, rawSsoid, startMs, now)
                if (batch.records.isNotEmpty()) {
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(context, batch.records)
                    distanceCount += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        val nextWm = HealthConnectSyncPolicy.nextWatermark(prevWm, batch.maxTimestampMs, now)
                        if (nextWm > prevWm) {
                            watermarks[wmKey] = nextWm
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                }
            }

            // Step 6/6: Companion body-composition & wrist temperature
            emitStep(6, "体成分与腕温")
            val companionScales = scaleSamples.filter { s ->
                s.timestampMs >= scaleCompanionStart && (
                    s.leanBodyMassKg != null ||
                        s.boneMassKg != null ||
                        s.bodyWaterMassKg != null ||
                        s.bmrKcalPerDay != null
                    )
            }
            val maxCompanionScaleTs = companionScales.maxOfOrNull { it.timestampMs }

            val tempKey = "${accountKey}_temp"
            val prevTempWm = watermarks[tempKey] ?: 0L
            val tempSessions: List<WristTempSession> = if (Build.VERSION.SDK_INT >= 35) {
                val tempStart = HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = prevTempWm,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                )
                collectWristTempSessions(cl, rawSsoid, tempStart, now)
            } else {
                emptyList()
            }
            val maxTempTs = tempSessions.maxOfOrNull { it.endTimeMs }

            val companionPayload = CompanionSyncPayload(
                scaleSamples = companionScales,
                wristTempSessions = tempSessions,
            )
            if (!companionPayload.isEmpty) {
                val companionRes = sendToCompanion(context, companionPayload)
                if (companionRes.ok) {
                    companionWritten += companionRes.inserted
                    scaleCompanionCount += companionRes.scaleInserted
                    skinTempCount += companionRes.skinTempInserted
                    var wmChanged = false
                    val nextScaleCompanionWm = HealthConnectSyncPolicy.nextWatermark(
                        prevScaleCompanionWm,
                        maxCompanionScaleTs,
                        now,
                    )
                    if (nextScaleCompanionWm > prevScaleCompanionWm) {
                        watermarks[scaleCompanionKey] = nextScaleCompanionWm
                        wmChanged = true
                    }
                    if (Build.VERSION.SDK_INT >= 35) {
                        val nextTempWm = HealthConnectSyncPolicy.nextWatermark(prevTempWm, maxTempTs, now)
                        if (nextTempWm > prevTempWm) {
                            watermarks[tempKey] = nextTempWm
                            wmChanged = true
                        }
                    }
                    if (wmChanged) {
                        saveWatermarks(context, watermarks)
                    }
                } else {
                    failedStages++
                }
            }

            if (requestId != null && emitStatus) {
                emitSyncStatus(
                    context,
                    requestId,
                    SyncProgressSnapshot(
                        state = HealthConnectSyncStatus.STATE_DONE,
                        step = HealthConnectSyncStatus.TOTAL_STEPS,
                        totalSteps = HealthConnectSyncStatus.TOTAL_STEPS,
                        stageLabel = "同步完成",
                        fullBackfill = fullBackfill,
                        hostWritten = hostWritten,
                        companionWritten = companionWritten,
                        hrvCount = hrvCount,
                        scaleHostCount = scaleHostCount,
                        spo2Count = spo2Count,
                        hrCount = hrCount,
                        distanceCount = distanceCount,
                        scaleCompanionCount = scaleCompanionCount,
                        skinTempCount = skinTempCount,
                        failedStages = failedStages,
                    ),
                )
            }

            BridgeLog.i(
                "HC sync done backfill=$fullBackfill hostWritten=$hostWritten " +
                    "companionWritten=$companionWritten scaleCompanion=$scaleCompanionCount " +
                    "skinTemp=$skinTempCount failedStages=$failedStages",
            )
        } catch (error: Throwable) {
            if (requestId != null && emitStatus) {
                emitSyncStatus(
                    context,
                    requestId,
                    SyncProgressSnapshot.error("同步异常：${error.javaClass.simpleName}"),
                )
            }
            throw error
        }
    }

    private fun collectHrvRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_PHYSICAL_MENTAL_STATUS,
            startMs = startMs,
            endMs = endMs,
            maxPages = 10,
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seenTimestamps = HashSet<Long>()
        val records = mutableListOf<Record>()
        var maxTs: Long? = null
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val value = (OppoReflect.read(item, "getValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || value !in 1..200 || ts <= 0L) continue
            if (!seenTimestamps.add(ts)) continue
            if (maxTs == null || ts > maxTs) maxTs = ts
            val model = OppoReflect.readString(item, "getClientModel") ?: "OPPO Watch"
            records += PlatformHealthConnectApi34.hrvRecord(
                timestampMs = ts,
                zoneOffsetSeconds = zoneOffsetSeconds(ts),
                rmssdMs = value.toDouble(),
                deviceModel = model,
            )
        }
        return CollectedBatch(records, maxTs)
    }

    private fun collectScaleSamples(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): List<ExtractedScaleSample> {
        // count = 0 with non-empty weightUserTagId queries DBWeightBodyFatTable directly in [startMs, endMs].
        val raw = queryTable(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_WEIGHT_BODY_FAT,
            startMs = startMs,
            endMs = endMs,
            count = 0,
            weightUserTagId = rawSsoid,
        )
        val byTimestamp = LinkedHashMap<Long, ExtractedScaleSample>()
        for (item in raw) {
            val sample = extractScaleSample(item) ?: continue
            if (sample.timestampMs in startMs..endMs) {
                byTimestamp[sample.timestampMs] = sample
            }
        }
        return byTimestamp.values.toList()
    }

    private fun collectHighResHeartRateRecords(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): CollectedBatch {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_HEART_RATE,
            startMs = startMs,
            endMs = endMs,
            maxPages = 40,
            dataReadType = "one_day_or_one_data",
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val buckets = LinkedHashMap<Pair<String, Long>, MutableList<Pair<Long, Long>>>()
        var maxTs: Long? = null
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val bpm = (OppoReflect.read(item, "getHeartRateValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || bpm !in 25..250 || ts <= 0L) continue
            val devId = OppoReflect.readString(item, "getDeviceUniqueId").orEmpty()
            val minuteKey = ts / 60_000L
            buckets.getOrPut(devId to minuteKey) { mutableListOf() } += (ts to bpm.toLong())
        }
        val records = mutableListOf<Record>()
        for ((key, rawSamples) in buckets) {
            val sorted = rawSamples.sortedBy { it.first }.distinctBy { it.first }
            if (sorted.size <= 4) continue
            val (devId, minuteKey) = key
            val bucketStartMs = minuteKey * 60_000L
            val minTs = sorted.first().first
            val maxSampleTs = sorted.last().first
            if (maxTs == null || maxSampleTs > maxTs) maxTs = maxSampleTs
            val bucketEndMs = if (maxSampleTs > minTs) maxSampleTs else minTs + 1000L
            val clientRecordId = "hr-${Integer.toHexString(devId.hashCode())}-$bucketStartMs"
            records += PlatformHealthConnectApi34.heartRateRecord(
                startMs = minTs,
                endMs = bucketEndMs,
                zoneOffsetSeconds = zoneOffsetSeconds(bucketStartMs),
                samples = sorted,
                clientRecordId = clientRecordId,
                clientRecordVersion = maxSampleTs + 1L,
                deviceType = Device.DEVICE_TYPE_WATCH,
                deviceModel = null,
            )
        }
        return CollectedBatch(records, maxTs)
    }

    private fun collectSpo2Type4Records(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_SPO2,
            startMs = startMs,
            endMs = endMs,
            maxPages = 10,
            readHealthDataType = 4,
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seen = HashSet<Long>()
        val records = mutableListOf<Record>()
        var maxTs: Long? = null
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val spo2 = (OppoReflect.read(item, "getBloodOxygenSaturationValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || spo2 !in 50..100 || ts <= 0L) continue
            if (!seen.add(ts)) continue
            if (maxTs == null || ts > maxTs) maxTs = ts
            records += PlatformHealthConnectApi34.spo2Record(
                timestampMs = ts,
                zoneOffsetSeconds = zoneOffsetSeconds(ts),
                spo2Pct = spo2.toDouble(),
                deviceModel = "OPPO Watch",
            )
        }
        return CollectedBatch(records, maxTs)
    }

    private fun collectDailyDistanceRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): CollectedBatch {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_SPORT_DATA_DETAIL,
            startMs = startMs,
            endMs = endMs,
            maxPages = 40,
            dataReadType = "one_day_or_one_data",
            tsExtractor = { (OppoReflect.read(it, "getStartTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seen = HashSet<Pair<String, Long>>()
        val records = mutableListOf<Record>()
        var maxTs: Long? = null
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val workout = (OppoReflect.read(item, "getWorkout") as? Number)?.toInt() ?: continue
            val distance = (OppoReflect.read(item, "getDistance") as? Number)?.toInt() ?: continue
            val startTs = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || workout != 0 || distance !in 1..100_000 || startTs <= 0L) continue
            val devId = OppoReflect.readString(item, "getDeviceUniqueId").orEmpty()
            if (!seen.add(devId to startTs)) continue
            if (maxTs == null || startTs > maxTs) maxTs = startTs
            val clientRecordId = "ohealthconnect-dist-${Integer.toHexString(devId.hashCode())}-$startTs"
            records += PlatformHealthConnectApi34.distanceRecord(
                startMs = startTs,
                endMs = startTs + 60_000L,
                zoneOffsetSeconds = zoneOffsetSeconds(startTs),
                meters = distance.toDouble(),
                clientRecordId = clientRecordId,
            )
        }
        return CollectedBatch(records, maxTs)
    }

    private fun collectWristTempSessions(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ): List<WristTempSession> {
        val raw1063 = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_WRIST_TEMPERATURE,
            startMs = startMs,
            endMs = endMs,
            maxPages = 10,
            tsExtractor = { (OppoReflect.read(it, "getStartTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val raw1064 = queryTable(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_WRIST_TEMPERATURE_STAT,
            startMs = startMs,
            endMs = endMs,
            count = 0,
        )

        val points = raw1063.mapNotNull { item ->
            val ts = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: return@mapNotNull null
            val value = (OppoReflect.read(item, "getValue") as? Number)?.toInt() ?: return@mapNotNull null
            val baseLine = (OppoReflect.read(item, "getBaseLine") as? Number)?.toInt() ?: return@mapNotNull null
            val model = OppoReflect.readString(item, "getClientModel")
            WristTempPoint(
                timestampMs = ts,
                valueCentiC = value,
                baseLineCentiC = baseLine,
                deviceModel = model,
            )
        }
        val dailyStats = raw1064.mapNotNull { item ->
            val date = (OppoReflect.read(item, "getDate") as? Number)?.toInt() ?: return@mapNotNull null
            val value = (OppoReflect.read(item, "getWristTemperature") as? Number)?.toInt() ?: return@mapNotNull null
            val baseLine = (OppoReflect.read(item, "getDayBaseLineWristTemperature") as? Number)?.toInt()
                ?: return@mapNotNull null
            val confidence = (OppoReflect.read(item, "getConfidence") as? Number)?.toInt() ?: 0
            val model = OppoReflect.readString(item, "getClientModel")
            WristTempDailyStat(
                dateYyyyMmDd = date,
                valueCentiC = value,
                baselineCentiC = baseLine,
                confidence = confidence,
                deviceModel = model,
            )
        }
        val sessions = WristTempSessionGrouper.groupWithStats(points, dailyStats)
        val sample1063 = raw1063.firstOrNull()?.let { item ->
            val v = (OppoReflect.read(item, "getValue") as? Number)?.toInt()
            val b = (OppoReflect.read(item, "getBaseLine") as? Number)?.toInt()
            val c = (OppoReflect.read(item, "getConfidence") as? Number)?.toInt()
            "(v=$v,b=$b,c=$c)"
        } ?: "none"
        val sample1064 = raw1064.firstOrNull()?.let { item ->
            val d = (OppoReflect.read(item, "getDate") as? Number)?.toInt()
            val v = (OppoReflect.read(item, "getWristTemperature") as? Number)?.toInt()
            val b = (OppoReflect.read(item, "getDayBaseLineWristTemperature") as? Number)?.toInt()
            val c = (OppoReflect.read(item, "getConfidence") as? Number)?.toInt()
            "(d=$d,v=$v,b=$b,c=$c)"
        } ?: "none"
        BridgeLog.i(
            "HC wristTemp raw1063=${raw1063.size} sample1063=$sample1063 " +
                "raw1064=${raw1064.size} sample1064=$sample1064 sessions=${sessions.size}",
        )
        return sessions
    }

    private fun extractScaleSample(weightBodyFat: Any): ExtractedScaleSample? {
        val ts = (OppoReflect.read(weightBodyFat, "getMeasurementTime") as? Number)?.toLong() ?: return null
        if (ts <= 0L) return null
        val weightRaw = OppoReflect.readString(weightBodyFat, "getWeight")
        val bodyFatRate = (OppoReflect.read(weightBodyFat, "getBodyFatRate") as? Number)?.toInt()
        val heartRateRaw = OppoReflect.readString(weightBodyFat, "getHeartRate")
        val detailJson = OppoReflect.readString(weightBodyFat, "getBodyCompositionDetail")
        val deviceName = OppoReflect.readString(weightBodyFat, "getDeviceName")
        return ScaleBodyCompositionExtractor.extract(
            measurementTimeMs = ts,
            weightRaw = weightRaw,
            bodyFatRateHundredths = bodyFatRate,
            heartRateRaw = heartRateRaw,
            bodyCompositionDetailJson = detailJson,
            deviceModel = deviceName,
            zoneOffsetSeconds = zoneOffsetSeconds(ts),
        )
    }

    private inline fun queryPaginated(
        cl: ClassLoader,
        rawSsoid: String,
        tableId: Int,
        startMs: Long,
        endMs: Long,
        maxPages: Int,
        readHealthDataType: Int? = null,
        dataReadType: String? = null,
        tsExtractor: (Any) -> Long,
    ): List<Any> {
        val out = mutableListOf<Any>()
        var cursor = startMs
        for (page in 0 until maxPages) {
            if (cursor > endMs) break
            val batch = queryTable(
                cl = cl,
                rawSsoid = rawSsoid,
                tableId = tableId,
                startMs = cursor,
                endMs = endMs,
                count = PAGE_SIZE,
                readHealthDataType = readHealthDataType,
                dataReadType = dataReadType,
            )
            if (batch.isEmpty()) break
            out.addAll(batch)
            if (batch.size < PAGE_SIZE) break
            val lastTs = batch.maxOfOrNull(tsExtractor) ?: break
            if (lastTs < cursor) break
            cursor = lastTs + 1L
        }
        return out
    }

    private fun queryTable(
        cl: ClassLoader,
        rawSsoid: String,
        tableId: Int,
        startMs: Long,
        endMs: Long,
        count: Int = PAGE_SIZE,
        readHealthDataType: Int? = null,
        dataReadType: String? = null,
        weightUserTagId: String? = null,
    ): List<Any> = runCatching {
        val option = cl.loadClass(OppoHostContract.DATA_READ_OPTION).getDeclaredConstructor().newInstance()
        OppoReflect.call(option, "setSsoid", rawSsoid)
        OppoReflect.call(option, "setStartTime", startMs)
        OppoReflect.call(option, "setEndTime", endMs)
        OppoReflect.call(option, "setDataTable", tableId)
        OppoReflect.call(option, "setSortOrder", 0)
        OppoReflect.call(option, "setCount", count)
        if (readHealthDataType != null) {
            OppoReflect.call(option, "setReadHealthDataType", readHealthDataType)
        }
        if (dataReadType != null) {
            OppoReflect.call(option, "setDataReadType", dataReadType)
        }
        if (weightUserTagId != null) {
            OppoReflect.call(option, "setWeightUserTagId", weightUserTagId)
        }
        val api = cl.loadClass(OppoHostContract.SPORT_HEALTH_DATA_API).getMethod("getInstance").invoke(null)
            ?: return emptyList()
        val observable = OppoReflect.call(api, "readSportHealthData", option) ?: return emptyList()
        val bean = OppoReflect.call(observable, "blockingFirst") ?: return emptyList()
        val code = (OppoReflect.read(bean, "getErrorCode") as? Number)?.toInt() ?: -1
        if (code != 0) return emptyList()
        (OppoReflect.read(bean, "getObj") as? List<*>)?.filterNotNull().orEmpty()
    }.onFailure {
        BridgeLog.e("HC table $tableId query failed: ${it.javaClass.simpleName}")
    }.getOrDefault(emptyList())

    private fun emitSyncStatus(context: Context, requestId: String, snapshot: SyncProgressSnapshot) {
        val intent = Intent(HealthConnectSyncStatus.ACTION_HC_SYNC_STATUS)
            .setPackage(BuildConfig.APPLICATION_ID)
            .putExtra(HealthConnectSyncStatus.EXTRA_REQUEST_ID, requestId)
            .putExtra(HealthConnectSyncStatus.EXTRA_STATE, snapshot.state)
            .putExtra(HealthConnectSyncStatus.EXTRA_STEP, snapshot.step)
            .putExtra(HealthConnectSyncStatus.EXTRA_TOTAL_STEPS, snapshot.totalSteps)
            .putExtra(HealthConnectSyncStatus.EXTRA_STAGE_LABEL, snapshot.stageLabel)
            .putExtra(HealthConnectSyncStatus.EXTRA_FULL_BACKFILL, snapshot.fullBackfill)
            .putExtra(HealthConnectSyncStatus.EXTRA_HOST_WRITTEN, snapshot.hostWritten)
            .putExtra(HealthConnectSyncStatus.EXTRA_COMPANION_WRITTEN, snapshot.companionWritten)
            .putExtra(HealthConnectSyncStatus.EXTRA_HRV_COUNT, snapshot.hrvCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SCALE_HOST_COUNT, snapshot.scaleHostCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SPO2_COUNT, snapshot.spo2Count)
            .putExtra(HealthConnectSyncStatus.EXTRA_HR_COUNT, snapshot.hrCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_DISTANCE_COUNT, snapshot.distanceCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SCALE_COMPANION_COUNT, snapshot.scaleCompanionCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SKIN_TEMP_COUNT, snapshot.skinTempCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_FAILED_STAGES, snapshot.failedStages)
            .putExtra(HealthConnectSyncStatus.EXTRA_ERROR_MESSAGE, snapshot.errorMessage)
        runCatching {
            context.sendBroadcast(intent)
        }.onFailure {
            BridgeLog.e("HC status broadcast failed: ${it.javaClass.simpleName}")
        }
    }

    private fun sendToCompanion(context: Context, payload: CompanionSyncPayload): CompanionSyncResult {
        val json = HealthConnectPayloadCodec.encode(payload)
        return runCatching {
            val result = MiHomeBridgeClient.syncCompanionHealthConnect(context, json)
            val inserted = result.getInt("inserted", 0)
            val scaleInserted = result.getInt("scaleInserted", 0)
            val skinTempInserted = result.getInt("skinTempInserted", 0)
            val queued = result.getInt("queued", 0)
            BridgeLog.i(
                "HC companion synced inserted=$inserted scale=$scaleInserted skinTemp=$skinTempInserted queued=$queued",
            )
            CompanionSyncResult(
                ok = true,
                inserted = inserted,
                scaleInserted = scaleInserted,
                skinTempInserted = skinTempInserted,
            )
        }.onFailure {
            if (MiHomeBridgeClient.isProviderUnavailableError(it)) {
                BridgeLog.e("HC companion IPC blocked by OS (allow background execution / associated startup for OHealth Connect)")
            } else {
                BridgeLog.e("HC companion IPC failed: ${it.javaClass.simpleName}")
            }
        }.getOrDefault(CompanionSyncResult(ok = false, inserted = 0, scaleInserted = 0, skinTempInserted = 0))
    }

    private fun withCrossProcessSyncLock(
        context: Context,
        waitForLock: Boolean,
        requestId: String?,
        block: () -> Unit,
    ) {
        if (requestId != null && isRequestAlreadyClaimed(context, requestId)) return
        val dir = runCatching { context.noBackupFilesDir }.getOrNull() ?: context.filesDir
        dir.mkdirs()
        val lockFile = File(dir, LOCK_FILE_NAME)
        val raf = RandomAccessFile(lockFile, "rw")
        try {
            val channel = raf.channel
            var lock: FileLock? = channel.tryLock()
            if (lock == null && waitForLock) {
                for (attempt in 0 until LOCK_WAIT_ATTEMPTS) {
                    if (requestId != null && isRequestAlreadyClaimed(context, requestId)) return
                    Thread.sleep(LOCK_WAIT_INTERVAL_MS)
                    lock = channel.tryLock()
                    if (lock != null) break
                }
            }
            if (lock == null) {
                BridgeLog.i("HC sync skipped: another process holds sync lock")
                return
            }
            try {
                if (requestId != null && isRequestAlreadyClaimed(context, requestId)) return
                block()
            } finally {
                runCatching { lock.release() }
            }
        } finally {
            runCatching { raf.close() }
        }
    }

    private fun lastRequestFile(context: Context): File {
        val dir = runCatching { context.noBackupFilesDir }.getOrNull() ?: context.filesDir
        dir.mkdirs()
        return File(dir, LAST_REQUEST_FILE_NAME)
    }

    private fun isRequestAlreadyClaimed(context: Context, requestId: String): Boolean {
        val file = lastRequestFile(context)
        if (!file.isFile) return false
        val claimed = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull()
        return claimed == requestId
    }

    private fun claimRequestId(context: Context, requestId: String) {
        val file = lastRequestFile(context)
        val tmp = File(file.parentFile, "$LAST_REQUEST_FILE_NAME.tmp")
        runCatching {
            tmp.writeText(requestId, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(requestId, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            runCatching { file.writeText(requestId, Charsets.UTF_8) }
        }
    }

    private fun watermarksFile(context: Context): File {
        val dir = runCatching { context.noBackupFilesDir }.getOrNull() ?: context.filesDir
        dir.mkdirs()
        return File(dir, WATERMARKS_FILE_NAME)
    }

    private fun loadWatermarks(context: Context): MutableMap<String, Long> {
        val file = watermarksFile(context)
        if (!file.isFile) return LinkedHashMap()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        return HealthConnectSyncPolicy.parseWatermarks(raw)
    }

    private fun saveWatermarks(context: Context, watermarks: Map<String, Long>) {
        val file = watermarksFile(context)
        val encoded = HealthConnectSyncPolicy.encodeWatermarks(watermarks)
        val tmp = File(file.parentFile, "$WATERMARKS_FILE_NAME.tmp")
        runCatching {
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            runCatching { file.writeText(encoded, Charsets.UTF_8) }
        }
    }

    private fun zoneOffsetSeconds(timestampMs: Long): Int =
        ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(timestampMs)).totalSeconds
}
