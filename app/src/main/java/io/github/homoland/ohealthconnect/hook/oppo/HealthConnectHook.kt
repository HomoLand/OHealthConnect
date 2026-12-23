package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.health.connect.datatypes.DistanceRecord
import android.health.connect.datatypes.ElevationGainedRecord
import android.health.connect.datatypes.ExerciseSessionRecord
import android.health.connect.datatypes.FloorsClimbedRecord
import android.health.connect.datatypes.HeartRateRecord
import android.health.connect.datatypes.SpeedRecord
import android.health.connect.datatypes.StepsCadenceRecord
import android.health.connect.datatypes.StepsRecord
import android.health.connect.datatypes.TotalCaloriesBurnedRecord
import android.health.connect.datatypes.Vo2MaxRecord
import android.os.Build
import android.os.SystemClock
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.getParcelableExtraCompat
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.healthconnect.ActiveCalorieEntry
import io.github.homoland.ohealthconnect.healthconnect.CompanionSyncPayload
import io.github.homoland.ohealthconnect.healthconnect.DailyActivityDeduplicator
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectPayloadCodec
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectSyncPolicy
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectSyncStatus
import io.github.homoland.ohealthconnect.healthconnect.PlatformHealthConnectApi34
import io.github.homoland.ohealthconnect.healthconnect.SyncProgressSnapshot
import io.github.homoland.ohealthconnect.healthconnect.WristTempGroupedResult
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-channel Health Connect enhancement installed inside OPPO Health:
 * 1) Writes host-permitted missing/higher-granularity records directly via Android 14+ HealthConnectManager.
 * 2) Extracts additional body-composition and Android 15+ wrist-temperature sessions to the OHealth Connect companion app.
 */
internal object HealthConnectHook {
    const val ACTION_REQUEST_HC_SYNC = "io.github.homoland.ohealthconnect.ACTION_REQUEST_HC_SYNC"
    const val ACTION_CALLER_PROOF = "io.github.homoland.ohealthconnect.HC_CALLER_PROOF"
    const val ACTION_HOST_PROOF = "io.github.homoland.ohealthconnect.HC_HOST_PROOF"
    const val EXTRA_FULL_BACKFILL = "full_backfill"
    const val EXTRA_LOOKBACK_DAYS = HealthConnectSyncStatus.EXTRA_LOOKBACK_DAYS
    const val EXTRA_REQUEST_ID = HealthConnectSyncStatus.EXTRA_REQUEST_ID
    const val EXTRA_EMIT_STATUS = "emit_status"
    const val EXTRA_CALLER_PROOF = "caller_proof"
    const val EXTRA_HOST_PROOF = "host_proof"
    private const val LOCK_FILE_NAME = "ohealthconnect_hc_sync.lock"
    private const val WATERMARKS_FILE_NAME = "ohealthconnect_hc_watermarks.json"
    private const val LAST_REQUEST_FILE_NAME = "ohealthconnect_hc_last_req.txt"
    private const val CLEANED_IDS_FILE_NAME = "ohealthconnect_hc_cleaned_ids.txt"
    private const val WORKOUT_LEDGER_FILE_NAME = "ohealthconnect_hc_workouts.txt"
    private const val COMPANION_BLOCKED_FILE_NAME = "ohealthconnect_hc_companion_blocked.txt"
    private val COMPANION_SCALE_PERMISSIONS = listOf(
        PlatformHealthConnectApi34.PERM_LEAN_BODY_MASS,
        PlatformHealthConnectApi34.PERM_BONE_MASS,
        PlatformHealthConnectApi34.PERM_BODY_WATER_MASS,
        PlatformHealthConnectApi34.PERM_BMR,
    )
    private const val MAX_CLEANED_IDS_HISTORY = 5000
    private const val FULL_SYNC_DEBOUNCE_MS = 30_000L
    private const val FAST_SYNC_DEDUP_WINDOW_MS = 15_000L
    private const val FAST_SYNC_MAX_CACHE_ENTRIES = 64
    private const val MAX_FAST_SYNC_ITEMS_PER_SAVE = 3
    private const val DEFAULT_BATCH_SIZE = 500
    private const val HR_INSERT_BATCH_SIZE = 100
    private const val LOCK_WAIT_ATTEMPTS = 150
    private const val LOCK_WAIT_INTERVAL_MS = 100L
    private const val MAX_CLAIMED_REQUEST_HISTORY = 16

    private enum class LockOutcome { EXECUTED, ALREADY_CLAIMED, BUSY }

    private data class CompanionSyncResult(
        val ok: Boolean,
        val inserted: Int,
        val scaleInserted: Int,
        val skinTempInserted: Int,
        val activeCalInserted: Int = 0,
        val scaleOk: Boolean = ok,
        val skinTempOk: Boolean = ok,
        val activeCalOk: Boolean = ok,
        val scaleQueued: Int = 0,
        val skinTempQueued: Int = 0,
        val activeCalQueued: Int = 0,
    )

    private val syncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OHB-HC-Sync").apply { isDaemon = true }
    }
    private val receiverRegistered = AtomicBoolean(false)
    private val fastSyncSucceededMs = ConcurrentHashMap<String, Long>()
    private val syncCoordinator = FullSyncResyncCoordinator(
        enqueue = { task -> syncExecutor.execute(task) },
        onError = { error -> BridgeLog.e("HC full sync failed: ${error.javaClass.simpleName}", error) },
    )

    internal class FullSyncResyncCoordinator(
        private val debounceMs: Long = FULL_SYNC_DEBOUNCE_MS,
        private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
        private val enqueue: (() -> Unit) -> Unit,
        private val onError: ((Throwable) -> Unit)? = null,
        private val onBeforeLoopCheck: (() -> Unit)? = null,
    ) {
        private val lock = Any()
        private var inProgress: Boolean = false
        private var pendingPostWorkoutResync: Boolean = false
        private var queuedPostWorkoutResync: Boolean = false
        private var pendingNonForcedCount: Int = 0
        private var lastSyncMs: Long = 0L

        fun markSyncExecuted(nowMs: Long = nowMsProvider()) {
            synchronized(lock) {
                lastSyncMs = nowMs
            }
        }

        fun shouldRunNonForced(): Boolean =
            synchronized(lock) { nowMsProvider() - lastSyncMs >= debounceMs }

        fun schedule(
            force: Boolean = false,
            fullBackfill: Boolean = false,
            postWorkout: Boolean = false,
            runTask: (waitForLock: Boolean) -> Unit,
            runFollowUpTask: () -> Unit = { runTask(true) },
        ) {
            val bypassDebounce = force || fullBackfill || postWorkout
            synchronized(lock) {
                if (postWorkout) {
                    if (inProgress) {
                        pendingPostWorkoutResync = true
                        return
                    }
                    if (queuedPostWorkoutResync) return
                    queuedPostWorkoutResync = true
                } else if (!bypassDebounce) {
                    if (nowMsProvider() - lastSyncMs < debounceMs) return
                    if (pendingNonForcedCount > 0) return
                    pendingNonForcedCount = 1
                }
            }

            try {
                enqueue {
                    var shouldExecute = true
                    synchronized(lock) {
                        if (postWorkout) {
                            queuedPostWorkoutResync = false
                        } else if (!bypassDebounce) {
                            pendingNonForcedCount = 0
                            if (nowMsProvider() - lastSyncMs < debounceMs) {
                                shouldExecute = false
                            }
                        }
                        if (shouldExecute) {
                            inProgress = true
                        }
                    }
                    if (!shouldExecute) return@enqueue

                    try {
                        runTask(bypassDebounce)
                        var followUpCount = 0
                        while (true) {
                            onBeforeLoopCheck?.invoke()
                            val next = synchronized(lock) {
                                if (followUpCount < 3 && pendingPostWorkoutResync) {
                                    pendingPostWorkoutResync = false
                                    followUpCount++
                                    true
                                } else {
                                    inProgress = false
                                    pendingPostWorkoutResync = false
                                    false
                                }
                            }
                            if (!next) break
                            runFollowUpTask()
                        }
                    } catch (error: Throwable) {
                        if (onError != null) {
                            onError.invoke(error)
                        } else {
                            throw error
                        }
                    } finally {
                        synchronized(lock) {
                            inProgress = false
                            pendingPostWorkoutResync = false
                        }
                    }
                }
            } catch (error: Throwable) {
                synchronized(lock) {
                    if (postWorkout) {
                        queuedPostWorkoutResync = false
                    } else if (!bypassDebounce) {
                        pendingNonForcedCount = 0
                    }
                }
                throw error
            }
        }
    }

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
        XposedApi.hookAfter(managerClass, "insertAllData") { _, result ->
            scheduleFullSync(cl)
            result
        }
        XposedApi.hookAfter(managerClass, "insertData") { _, result ->
            scheduleFullSync(cl)
            result
        }

        listOf(
            OppoHostContract.HC_HRV_STORE,
            OppoHostContract.HC_WEIGHT_STORE,
            OppoHostContract.HC_HEART_RATE_STORE,
            OppoHostContract.HC_SPO2_STORE,
            OppoHostContract.HC_WORKOUT_STORE,
        ).forEach { className ->
            val storeClass = XposedApi.findClass(cl, className)
            XposedApi.hookBefore(storeClass, "insert") { _ ->
                scheduleFullSync(cl)
            }
        }

        // Replace buggy official HCSleepDataStore (30-min drop + watermark jump) and HCDailyActivityStore
        // (no workout exclusion + end_time <= now drop + watermark jump) with our accurate sync stages.
        listOf(
            OppoHostContract.HC_SLEEP_STORE,
            OppoHostContract.HC_DAILY_ACTIVITY_STORE,
        ).forEach { className ->
            val storeClass = XposedApi.findClass(cl, className)
            XposedApi.hookAll(storeClass, "insert") { chain ->
                if (chain.args.firstOrNull() != null) {
                    scheduleFullSync(cl)
                }
                kotlinUnit(cl) ?: chain.proceed()
            }
        }

        val workoutSyncHelperClass = XposedApi.findClass(cl, OppoHostContract.HC_WORKOUT_SYNC_HELPER)
        XposedApi.hookAll(workoutSyncHelperClass, "syncWorkoutToHc") { chain ->
            if (chain.args.size != 4) return@hookAll chain.proceed()
            val list = chain.args[1] as? List<*> ?: return@hookAll chain.proceed()
            val filtered = list.filter { item ->
                if (item == null) return@filter false
                val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: 1
                if (display == 2) return@filter false
                val meta = OppoReflect.readString(item, "getMetaData")
                DailyActivityDeduplicator.parseAbnormalTrack(meta) == 0
            }
            if (filtered.size == list.size) {
                val res = chain.proceed()
                schedulePostWorkoutResync(cl)
                return@hookAll res
            }
            BridgeLog.i("HC workout filter: ${list.size} -> ${filtered.size} (excluded abnormalTrack/deleted)")
            if (filtered.isEmpty()) {
                schedulePostWorkoutResync(cl)
                return@hookAll java.lang.Boolean.TRUE
            }
            val res = chain.proceed(arrayOf(chain.args[0], filtered, chain.args[2], chain.args[3]))
            schedulePostWorkoutResync(cl)
            res
        }
        XposedApi.hookAfter(workoutSyncHelperClass, "getExerciseType") { chain, result ->
            val mode = (chain.args.firstOrNull() as? Number)?.toInt()
            if (mode == FtmsUuids.OPPO_TREADMILL_CLIMB_SPORT_MODE && (result as? Number)?.toInt() == 0) {
                79 // ExerciseTypes.WALKING
            } else {
                result
            }
        }

        listOf(
            OppoHostContract.PHYSICAL_MENTAL_STORE,
            OppoHostContract.WRIST_TEMPERATURE_STORE,
            OppoHostContract.WRIST_TEMPERATURE_STAT_STORE,
            OppoHostContract.SLEEP_STORE,
            OppoHostContract.SPORT_DATA_DETAIL_STORE,
            OppoHostContract.ONE_TIME_SPORT_STORE,
        ).forEach { storeName ->
            val dataStoreClass = XposedApi.findClass(cl, storeName)
            XposedApi.hookAfter(dataStoreClass, "b") { chain, result ->
                if ((result as? Number)?.toInt() == 0) {
                    val first = (chain.args.firstOrNull() as? List<*>)?.firstOrNull()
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
            runCatching {
                if (result != null) scheduleSingleScaleRecord(cl, result)
            }.onFailure { err ->
                if (err is VirtualMachineError) throw err
                BridgeLog.e("HC mapper fast-sync hook failed", err)
            }
            result
        }

        val serviceClass = XposedApi.findClass(cl, OppoHostContract.WEIGHT_SCALE_SERVICE_IMPL)
        XposedApi.hookAfter(serviceClass, OppoHostContract.WEIGHT_SCALE_CLAIM_METHOD) { _, result ->
            runCatching {
                if (result != null) scheduleSingleScaleRecord(cl, result)
            }.onFailure { err ->
                if (err is VirtualMachineError) throw err
                BridgeLog.e("HC service fast-sync hook failed", err)
            }
            result
        }

        val bodyFatStoreClass = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_STORE)
        XposedApi.hookAfter(bodyFatStoreClass, "b") { chain, result ->
            runCatching {
                if ((result as? Number)?.toInt() == 0) {
                    val items = (chain.args.firstOrNull() as? List<*>)?.filterNotNull().orEmpty()
                    if (items.isEmpty()) return@runCatching
                    val accountSsoid = runCatching { OppoAccount.manager(cl) }.getOrNull()
                        ?.let { runCatching { OppoReflect.call(it, "getSsoid") as? String }.getOrNull() }
                        ?.takeIf { it.isNotBlank() }
                    val matching = items.mapNotNull { item ->
                        val itemSsoid = OppoReflect.readString(item, "getSsoid", "ssoid")?.takeIf { it.isNotBlank() }
                        val effectiveSsoid = accountSsoid ?: itemSsoid
                        val userTagId = OppoReflect.readString(item, "getUserTagId", "userTagId")
                        if (shouldFastSyncScaleRecord(userTagId, effectiveSsoid)) {
                            Triple(item, itemSsoid, effectiveSsoid)
                        } else {
                            null
                        }
                    }
                    if (matching.isEmpty()) return@runCatching
                    if (shouldUseBulkSyncForStoreBatch(matching.size)) {
                        scheduleFullSync(
                            cl = cl,
                            force = false,
                            fullBackfill = false,
                            fallbackSsoid = matching.first().third,
                        )
                    } else {
                        var needClaimFullSyncSsoid: String? = null
                        for ((item, itemSsoid, effectiveSsoid) in matching) {
                            if (OppoHealthDbReader.extractScaleSample(item) != null) {
                                scheduleSingleScaleRecord(cl, item, fallbackSsoid = itemSsoid)
                            } else if (needClaimFullSyncSsoid == null) {
                                needClaimFullSyncSsoid = effectiveSsoid
                            }
                        }
                        if (needClaimFullSyncSsoid != null) {
                            scheduleFullSync(cl, force = true, fullBackfill = false, fallbackSsoid = needClaimFullSyncSsoid)
                        }
                    }
                }
            }.onFailure { err ->
                if (err is VirtualMachineError) throw err
                BridgeLog.e("HC BodyFatStore hook failed", err)
            }
            result
        }

        BridgeLog.i("HealthConnectHook installed (API ${Build.VERSION.SDK_INT})")
    }

    private fun registerSyncReceiver(cl: ClassLoader, context: Context) {
        val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        if (processName != BridgeConstants.TARGET_PACKAGE) return
        if (!receiverRegistered.compareAndSet(false, true)) return

        val appContext = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == ACTION_REQUEST_HC_SYNC) {
                    val proof = intent.getParcelableExtraCompat(EXTRA_CALLER_PROOF, PendingIntent::class.java)
                    val fromPkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) sentFromPackage else null
                    val fromUid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) sentFromUid else android.os.Process.INVALID_UID
                    if (!isValidCallerBroadcast(
                            fromPkg = fromPkg,
                            fromUid = fromUid,
                            hostUid = appContext.applicationInfo.uid,
                            proofCreatorPkg = proof?.creatorPackage,
                            proofCreatorUid = proof?.creatorUid ?: android.os.Process.INVALID_UID,
                        )
                    ) {
                        BridgeLog.i("HC sync broadcast rejected: invalid caller proof (fromPkg=$fromPkg fromUid=$fromUid)")
                        return
                    }
                    val fullBackfill = intent.getBooleanExtra(EXTRA_FULL_BACKFILL, false)
                    val lookbackDays = HealthConnectSyncPolicy.clampLookbackDays(
                        intent.getIntExtra(EXTRA_LOOKBACK_DAYS, HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS),
                    )
                    val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
                    val emitStatus = intent.getBooleanExtra(EXTRA_EMIT_STATUS, requestId != null)
                    BridgeLog.i(
                        "HC sync requested via foreground broadcast (fullBackfill=$fullBackfill, days=$lookbackDays, req=$requestId, emitStatus=$emitStatus)",
                    )
                    if (requestId != null && emitStatus && processName == BridgeConstants.TARGET_PACKAGE) {
                        emitSyncStatus(
                            appContext,
                            requestId,
                            SyncProgressSnapshot(
                                state = HealthConnectSyncStatus.STATE_RUNNING,
                                step = 0,
                                totalSteps = HealthConnectSyncStatus.TOTAL_STEPS,
                                stageLabel = "已收到同步请求，准备同步...",
                                fullBackfill = fullBackfill,
                                lookbackDays = lookbackDays,
                            ),
                        )
                    }
                    scheduleFullSync(
                        cl = cl,
                        force = true,
                        fullBackfill = fullBackfill,
                        lookbackDays = lookbackDays,
                        requestId = requestId,
                        emitStatus = emitStatus,
                        fallbackContext = appContext,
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

    private fun schedulePostWorkoutResync(cl: ClassLoader) {
        scheduleFullSync(cl = cl, force = true, postWorkout = true)
    }

    private fun scheduleFullSync(
        cl: ClassLoader,
        force: Boolean = false,
        fullBackfill: Boolean = false,
        lookbackDays: Int = HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS,
        fallbackSsoid: String? = null,
        requestId: String? = null,
        emitStatus: Boolean = false,
        fallbackContext: Context? = null,
        postWorkout: Boolean = false,
    ) {
        if (Build.VERSION.SDK_INT < 34) return
        syncCoordinator.schedule(
            force = force,
            fullBackfill = fullBackfill,
            postWorkout = postWorkout,
            runTask = { waitForLock ->
                runFullSync(
                    cl = cl,
                    fullBackfill = fullBackfill,
                    lookbackDays = lookbackDays,
                    waitForLock = waitForLock,
                    fallbackSsoid = fallbackSsoid,
                    requestId = requestId,
                    emitStatus = emitStatus,
                    fallbackContext = fallbackContext,
                )
            },
            runFollowUpTask = {
                runFullSync(
                    cl = cl,
                    fullBackfill = false,
                    lookbackDays = HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS,
                    waitForLock = true,
                    fallbackSsoid = fallbackSsoid,
                    requestId = null,
                    emitStatus = false,
                    fallbackContext = fallbackContext,
                )
            },
        )
    }

    internal fun shouldFastSyncScaleRecord(userTagId: String?, rawSsoid: String?): Boolean {
        val cleanTag = userTagId?.trim().orEmpty()
        val cleanSsoid = rawSsoid?.trim().orEmpty()
        return cleanTag.isNotEmpty() && cleanSsoid.isNotEmpty() && cleanTag == cleanSsoid
    }

    internal fun shouldUseBulkSyncForStoreBatch(matchingCount: Int): Boolean =
        matchingCount > MAX_FAST_SYNC_ITEMS_PER_SAVE

    internal fun fastSyncKey(
        timestampMs: Long,
        weightKg: Double,
        bodyFatPct: Double? = null,
        heartRateBpm: Int? = null,
        hasCompanionMetrics: Boolean = false,
    ): String = "$timestampMs:$weightKg:${bodyFatPct ?: "none"}:${heartRateBpm ?: "none"}:$hasCompanionMetrics"

    internal fun shouldSkipFastSync(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prev = fastSyncSucceededMs[key] ?: return false
        if (nowMs >= prev && nowMs - prev < FAST_SYNC_DEDUP_WINDOW_MS) return true
        fastSyncSucceededMs.remove(key, prev)
        return false
    }

    internal fun markFastSyncSucceeded(key: String, nowMs: Long = System.currentTimeMillis()) {
        if (fastSyncSucceededMs.size >= FAST_SYNC_MAX_CACHE_ENTRIES) {
            fastSyncSucceededMs.entries.removeIf { nowMs - it.value >= FAST_SYNC_DEDUP_WINDOW_MS || nowMs < it.value }
            if (fastSyncSucceededMs.size >= FAST_SYNC_MAX_CACHE_ENTRIES) {
                fastSyncSucceededMs.clear()
            }
        }
        fastSyncSucceededMs[key] = nowMs
    }

    internal fun shouldCollectScaleSamples(
        allowWeight: Boolean,
        allowBodyFat: Boolean,
        allowHr: Boolean,
        hasCompanionPerms: Boolean,
    ): Boolean = allowWeight || allowBodyFat || allowHr || hasCompanionPerms

    internal fun hasCompanionScalePermissions(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        return COMPANION_SCALE_PERMISSIONS.any { perm ->
            runCatching {
                pm.checkPermission(perm, BuildConfig.APPLICATION_ID) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }
    }

    internal fun hasCompanionActiveCaloriesPermission(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        return runCatching {
            pm.checkPermission(PlatformHealthConnectApi34.PERM_ACTIVE_CALORIES, BuildConfig.APPLICATION_ID) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    internal fun resolveStageWatermarkTarget(batch: OppoHealthDbReader.CollectedBatch): Long? =
        if (batch.truncated) batch.completedUpToMs else batch.maxTimestampMs

    internal fun resolveCleanedWorkoutIds(
        remainingHostCleanedWorkouts: Set<String>,
        anyHostWorkoutPermission: Boolean,
        hasCompanionActiveCalPermission: Boolean,
        companionActiveCalCleanupOk: Boolean,
    ): Set<String> {
        if (remainingHostCleanedWorkouts.isEmpty()) return emptySet()
        if (!anyHostWorkoutPermission && !hasCompanionActiveCalPermission) return emptySet()
        if (hasCompanionActiveCalPermission && !companionActiveCalCleanupOk) return emptySet()
        return remainingHostCleanedWorkouts
    }

    internal fun clearFastSyncDedupCache() {
        fastSyncSucceededMs.clear()
    }

    private fun scheduleSingleScaleRecord(cl: ClassLoader, weightBodyFat: Any, fallbackSsoid: String? = null) {
        if (Build.VERSION.SDK_INT < 34) return
        val userTagId = OppoReflect.readString(weightBodyFat, "getUserTagId", "userTagId")
        val rawSsoid = runCatching { OppoAccount.manager(cl) }.getOrNull()
            ?.let { runCatching { OppoReflect.call(it, "getSsoid") as? String }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
            ?: fallbackSsoid?.takeIf { it.isNotBlank() }
        if (!shouldFastSyncScaleRecord(userTagId, rawSsoid)) return
        val sample = OppoHealthDbReader.extractScaleSample(weightBodyFat) ?: return
        val dedupKey = fastSyncKey(
            timestampMs = sample.timestampMs,
            weightKg = sample.weightKg,
            bodyFatPct = sample.bodyFatPct,
            heartRateBpm = sample.heartRateBpm,
            hasCompanionMetrics = sample.hasCompanionMetrics,
        )
        syncExecutor.execute {
            try {
                if (shouldSkipFastSync(dedupKey)) return@execute
                val context = OppoReflect.context()?.applicationContext ?: return@execute
                val hostRecords = PlatformHealthConnectApi34.buildHostScaleRecords(
                    sample = sample,
                    allowWeight = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_WEIGHT),
                    allowBodyFat = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BODY_FAT),
                    allowHr = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HEART_RATE),
                )
                val hostRes = if (hostRecords.isNotEmpty()) {
                    PlatformHealthConnectApi34.insertRecordsDetailed(context, hostRecords)
                } else {
                    PlatformHealthConnectApi34.InsertBatchResult(insertedCount = 0, allSucceeded = true)
                }
                val companionRes = if (sample.hasCompanionMetrics) {
                    var synced: CompanionSyncResult? = null
                    val outcome = withCrossProcessSyncLock(
                        context = context,
                        waitForLock = true,
                        requestId = null,
                    ) {
                        synced = sendToCompanion(
                            context,
                            CompanionSyncPayload(scaleSamples = listOf(sample)),
                            fromForegroundRequest = false,
                        )
                    }
                    if (outcome == LockOutcome.EXECUTED) {
                        synced ?: CompanionSyncResult(ok = false, inserted = 0, scaleInserted = 0, skinTempInserted = 0)
                    } else {
                        CompanionSyncResult(ok = false, inserted = 0, scaleInserted = 0, skinTempInserted = 0)
                    }
                } else {
                    CompanionSyncResult(ok = true, inserted = 0, scaleInserted = 0, skinTempInserted = 0)
                }
                if (hostRes.allSucceeded && companionRes.ok) {
                    markFastSyncSucceeded(dedupKey)
                }
                BridgeLog.i(
                    "HC scale fast-sync ts=${sample.timestampMs} hostWritten=${hostRes.insertedCount} " +
                        "hostOk=${hostRes.allSucceeded} companionWritten=${companionRes.inserted} companionOk=${companionRes.ok}",
                )
            } catch (error: Throwable) {
                BridgeLog.e("HC scale fast-sync failed: ${error.javaClass.simpleName}", error)
            }
        }
    }

    private fun runFullSync(
        cl: ClassLoader,
        fullBackfill: Boolean = false,
        lookbackDays: Int = HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS,
        waitForLock: Boolean = false,
        fallbackSsoid: String? = null,
        requestId: String? = null,
        emitStatus: Boolean = false,
        fallbackContext: Context? = null,
    ) {
        val context = OppoReflect.context()?.applicationContext ?: fallbackContext?.applicationContext ?: return
        var blockEntered = false
        val outcome = try {
            withCrossProcessSyncLock(context, waitForLock = waitForLock, requestId = requestId) {
                blockEntered = true
                runFullSyncLocked(
                    cl = cl,
                    context = context,
                    fullBackfill = fullBackfill,
                    lookbackDays = lookbackDays,
                    fallbackSsoid = fallbackSsoid,
                    requestId = requestId,
                    emitStatus = emitStatus,
                )
            }
        } catch (error: Throwable) {
            if (!blockEntered &&
                requestId != null &&
                emitStatus &&
                runCatching { Application.getProcessName() }.getOrNull() == BridgeConstants.TARGET_PACKAGE &&
                !isRequestAlreadyClaimed(context, requestId)
            ) {
                emitSyncStatus(
                    context,
                    requestId,
                    SyncProgressSnapshot.error("同步锁异常：${error.javaClass.simpleName}"),
                )
            }
            throw error
        }
        if (outcome == LockOutcome.BUSY &&
            requestId != null &&
            emitStatus &&
            runCatching { Application.getProcessName() }.getOrNull() == BridgeConstants.TARGET_PACKAGE &&
            !isRequestAlreadyClaimed(context, requestId)
        ) {
            emitSyncStatus(
                context,
                requestId,
                SyncProgressSnapshot.error("同步任务繁忙，请稍后重试"),
            )
        }
    }

    private fun runFullSyncLocked(
        cl: ClassLoader,
        context: Context,
        fullBackfill: Boolean,
        lookbackDays: Int,
        fallbackSsoid: String?,
        requestId: String?,
        emitStatus: Boolean,
    ) {
        val resolvedLookbackDays = HealthConnectSyncPolicy.clampLookbackDays(lookbackDays)
        val initialLookbackMs = if (fullBackfill) {
            HealthConnectSyncPolicy.lookbackMsForDays(resolvedLookbackDays)
        } else {
            HealthConnectSyncPolicy.INITIAL_LOOKBACK_MS
        }
        val rawSsoid = runCatching { OppoAccount.manager(cl) }.getOrNull()
            ?.let { runCatching { OppoReflect.call(it, "getSsoid") as? String }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
            ?: fallbackSsoid?.takeIf { it.isNotBlank() }
        val accountKey = rawSsoid?.let { runCatching { OppoAccount.hashSsoid(it) }.getOrNull() }
        if (rawSsoid == null || accountKey == null) {
            val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
            if (processName == "${BridgeConstants.TARGET_PACKAGE}:SportDaemonService") {
                return
            }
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
        syncCoordinator.markSyncExecuted()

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
                        lookbackDays = resolvedLookbackDays,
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
        var sleepCount = 0
        var dailyActivityCount = 0
        var distanceCount = 0
        var scaleCompanionCount = 0
        var skinTempCount = 0
        var activeCalCount = 0
        var cleanedCount = 0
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
                    lookbackDays = resolvedLookbackDays,
                    hostWritten = hostWritten,
                    companionWritten = companionWritten,
                    hrvCount = hrvCount,
                    scaleHostCount = scaleHostCount,
                    spo2Count = spo2Count,
                    hrCount = hrCount,
                    sleepCount = sleepCount,
                    dailyActivityCount = dailyActivityCount,
                    distanceCount = distanceCount,
                    scaleCompanionCount = scaleCompanionCount,
                    skinTempCount = skinTempCount,
                    activeCalCount = activeCalCount,
                    cleanedCount = cleanedCount,
                    failedStages = failedStages,
                ),
            )
        }

        fun updateWatermark(key: String, maxObservedTs: Long?): Boolean {
            val prev = watermarks[key] ?: 0L
            val next = HealthConnectSyncPolicy.nextWatermark(prev, maxObservedTs, now)
            if (next > prev) {
                watermarks[key] = next
                return true
            }
            return false
        }

        fun syncHostStage(
            step: Int,
            stageLabel: String,
            suffix: String,
            permitted: Boolean,
            overlapMs: Long,
            batchSize: Int = DEFAULT_BATCH_SIZE,
            alignStartToMinute: Boolean = false,
            collect: (startMs: Long) -> OppoHealthDbReader.CollectedBatch,
        ): Int {
            if (!permitted) return 0
            val wmKey = "${accountKey}_$suffix"
            val prevWm = watermarks[wmKey] ?: 0L
            val rawStart = HealthConnectSyncPolicy.computeWindowStart(
                storedWatermarkMs = prevWm,
                nowMs = now,
                overlapMs = overlapMs,
                fullBackfill = fullBackfill,
                initialLookbackMs = initialLookbackMs,
            )
            val startMs = if (alignStartToMinute) (rawStart / 60_000L) * 60_000L else rawStart
            val batch = collect(startMs)
            val watermarkTarget = resolveStageWatermarkTarget(batch)
            if (batch.records.isEmpty()) {
                if (updateWatermark(wmKey, watermarkTarget)) {
                    saveWatermarks(context, watermarks)
                }
                return 0
            }
            var lastProgressEmitMs = 0L
            val res = PlatformHealthConnectApi34.insertRecordsDetailed(
                context = context,
                records = batch.records,
                batchSize = batchSize,
                onProgress = { processed, total ->
                    if (total > batchSize && processed < total) {
                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (nowElapsed - lastProgressEmitMs >= 2_000L) {
                            lastProgressEmitMs = nowElapsed
                            emitStep(step, "$stageLabel ($processed/$total)")
                        }
                    }
                },
            )
            hostWritten += res.insertedCount
            if (res.allSucceeded) {
                if (updateWatermark(wmKey, watermarkTarget)) {
                    saveWatermarks(context, watermarks)
                }
            } else {
                failedStages++
            }
            return res.insertedCount
        }

        try {
            // Step 1/8: HRV
            emitStep(1, "HRV")
            hrvCount += syncHostStage(
                step = 1,
                stageLabel = "HRV",
                suffix = "hrv",
                permitted = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HRV),
                overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
            ) { startMs -> OppoHealthDbReader.collectHrvRecords(cl, rawSsoid, startMs, now) }

            // Step 2/8: Scale (weight / body fat / scale HR) — query scale samples once for Step 2 & Step 8.
            emitStep(2, "体脂秤")
            val allowWeight = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_WEIGHT)
            val allowBodyFat = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BODY_FAT)
            val allowHr = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HEART_RATE)
            val hasCompanionPerms = hasCompanionScalePermissions(context)

            val scaleHostKey = "${accountKey}_scale_host"
            val scaleCompanionKey = "${accountKey}_scale_companion"
            val scaleHostStart = HealthConnectSyncPolicy.computeWindowStart(
                storedWatermarkMs = watermarks[scaleHostKey] ?: 0L,
                nowMs = now,
                overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                fullBackfill = fullBackfill,
                initialLookbackMs = initialLookbackMs,
            )
            val scaleCompanionStart = HealthConnectSyncPolicy.computeWindowStart(
                storedWatermarkMs = watermarks[scaleCompanionKey] ?: 0L,
                nowMs = now,
                overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                fullBackfill = fullBackfill,
                initialLookbackMs = initialLookbackMs,
            )
            val scaleSamples = if (shouldCollectScaleSamples(allowWeight, allowBodyFat, allowHr, hasCompanionPerms)) {
                OppoHealthDbReader.collectScaleSamples(
                    cl,
                    rawSsoid,
                    minOf(scaleHostStart, scaleCompanionStart),
                    now,
                )
            } else {
                emptyList()
            }

            if (allowWeight || allowBodyFat || allowHr) {
                val hostScaleSamples = scaleSamples.filter { it.timestampMs >= scaleHostStart }
                val scaleRecords = hostScaleSamples.flatMap { sample ->
                    PlatformHealthConnectApi34.buildHostScaleRecords(sample, allowWeight, allowBodyFat, allowHr)
                }
                val maxHostScaleTs = hostScaleSamples.maxOfOrNull { it.timestampMs }
                if (scaleRecords.isNotEmpty()) {
                    var lastScaleProgressMs = 0L
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(
                        context = context,
                        records = scaleRecords,
                        onProgress = { processed, total ->
                            if (total > DEFAULT_BATCH_SIZE && processed < total) {
                                val nowElapsed = SystemClock.elapsedRealtime()
                                if (nowElapsed - lastScaleProgressMs >= 2_000L) {
                                    lastScaleProgressMs = nowElapsed
                                    emitStep(2, "体脂秤 ($processed/$total)")
                                }
                            }
                        },
                    )
                    scaleHostCount += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        if (updateWatermark(scaleHostKey, maxHostScaleTs)) {
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                } else if (maxHostScaleTs != null) {
                    if (updateWatermark(scaleHostKey, maxHostScaleTs)) {
                        saveWatermarks(context, watermarks)
                    }
                }
            }

            // Step 3/8: SpO2 (type = 4)
            emitStep(3, "血氧")
            spo2Count += syncHostStage(
                step = 3,
                stageLabel = "血氧",
                suffix = "spo2",
                permitted = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_SPO2),
                overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
            ) { startMs -> OppoHealthDbReader.collectSpo2Type4Records(cl, rawSsoid, startMs, now) }

            // Step 4/8: High-res Heart Rate
            emitStep(4, "心率")
            hrCount += syncHostStage(
                step = 4,
                stageLabel = "心率",
                suffix = "hr",
                permitted = allowHr,
                overlapMs = HealthConnectSyncPolicy.HIGH_FREQ_METRIC_OVERLAP_MS,
                batchSize = HR_INSERT_BATCH_SIZE,
                alignStartToMinute = true,
            ) { startMs -> OppoHealthDbReader.collectHighResHeartRateRecords(cl, rawSsoid, startMs, now) }

            // Step 5/8: Sleep (no 30-minute holdback or watermark jump)
            emitStep(5, "睡眠")
            sleepCount += syncHostStage(
                step = 5,
                stageLabel = "睡眠",
                suffix = "sleep",
                permitted = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_SLEEP),
                overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
            ) { startMs -> OppoHealthDbReader.collectSleepRecords(cl, rawSsoid, startMs, now) }

            // Step 6/8 & Step 7/8 share one DBSportDataDetail + OneTimeSport query.
            val allowSteps = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_STEPS)
            val allowCalories = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_TOTAL_CALORIES)
            val allowDistance = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_DISTANCE)
            val allowExercise = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_EXERCISE)
            val allowFloors = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_FLOORS_CLIMBED)
            val allowElevation = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_ELEVATION_GAINED)
            val allowSpeed = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_SPEED)
            val allowVo2Max = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_VO2_MAX)
            val allowActiveCalCompanion = hasCompanionActiveCaloriesPermission(context)

            val dailyKey = "${accountKey}_daily_activity"
            val distanceKey = "${accountKey}_distance"
            val activeCalKey = "${accountKey}_active_cal"
            val dailyStart = if (allowSteps || allowCalories) {
                (HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = watermarks[dailyKey] ?: 0L,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.HIGH_FREQ_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                    initialLookbackMs = initialLookbackMs,
                ) / 60_000L) * 60_000L
            } else {
                null
            }
            val distanceStart = if (allowDistance) {
                (HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = watermarks[distanceKey] ?: 0L,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.HIGH_FREQ_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                    initialLookbackMs = initialLookbackMs,
                ) / 60_000L) * 60_000L
            } else {
                null
            }
            val activeCalStart = if (allowActiveCalCompanion) {
                (HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = watermarks[activeCalKey] ?: 0L,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.HIGH_FREQ_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                    initialLookbackMs = initialLookbackMs,
                ) / 60_000L) * 60_000L
            } else {
                null
            }

            val workoutLedger = if (dailyStart != null || distanceStart != null || activeCalStart != null) {
                loadWorkoutLedger(context)
            } else {
                LinkedHashMap()
            }
            var workoutsResult: OppoHealthDbReader.WorkoutIntervalsResult? = null
            val dailyPlan = if (dailyStart != null || distanceStart != null || activeCalStart != null) {
                emitStep(6, "步数与热量")
                val planStart = minOf(
                    dailyStart ?: Long.MAX_VALUE,
                    distanceStart ?: Long.MAX_VALUE,
                    activeCalStart ?: Long.MAX_VALUE,
                )
                val queriedWorkouts = OppoHealthDbReader.collectWorkoutIntervalsWithStatus(
                    cl = cl,
                    rawSsoid = rawSsoid,
                    startMs = (planStart - 12L * 60 * 60 * 1000L).coerceAtLeast(0L),
                    endMs = now,
                )
                workoutsResult = queriedWorkouts
                val disappearedWorkoutIds = if (queriedWorkouts.querySucceeded) {
                    DailyActivityDeduplicator.findDisappearedWorkoutIds(
                        ledger = workoutLedger,
                        queriedWorkouts = queriedWorkouts.intervals,
                        windowStartMs = planStart,
                        windowEndMs = now,
                    )
                } else {
                    emptySet()
                }
                OppoHealthDbReader.collectDailyActivityPlan(
                    cl = cl,
                    rawSsoid = rawSsoid,
                    startMs = planStart,
                    endMs = now,
                    workouts = queriedWorkouts.intervals,
                    disappearedWorkoutClientIds = disappearedWorkoutIds,
                )
            } else {
                null
            }

            val previouslyCleaned = if (dailyPlan != null) loadCleanedIds(context) else LinkedHashSet()
            var cleanedIdsChanged = false

            fun deleteObsoleteRecords(
                recordClass: Class<out android.health.connect.datatypes.Record>,
                typePrefix: String,
                rawIds: Collection<String>,
                countInBanner: Boolean,
            ): Pair<Int, Set<String>> {
                val distinctIds = rawIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
                if (distinctIds.isEmpty()) return 0 to emptySet()
                val alreadyCleaned = if (fullBackfill) {
                    emptySet()
                } else {
                    distinctIds.filterTo(LinkedHashSet()) { "$typePrefix:$it" in previouslyCleaned }
                }
                val toSubmit = distinctIds.filter { it !in alreadyCleaned }
                val succeeded = if (toSubmit.isEmpty()) {
                    emptySet()
                } else {
                    PlatformHealthConnectApi34.deleteRecordsByClientIds(context, recordClass, toSubmit)
                }
                var newlyAdded = 0
                for (id in succeeded) {
                    val key = "$typePrefix:$id"
                    if (previouslyCleaned.add(key)) {
                        cleanedIdsChanged = true
                        newlyAdded++
                    }
                }
                val confirmed = LinkedHashSet<String>(alreadyCleaned.size + succeeded.size)
                confirmed.addAll(alreadyCleaned)
                confirmed.addAll(succeeded)
                return (if (countInBanner) newlyAdded else 0) to confirmed
            }

            val remainingCleanedWorkouts = dailyPlan?.obsoleteWorkoutClientIds?.toMutableSet() ?: mutableSetOf()

            if (dailyPlan != null && dailyStart != null) {
                // Delete obsolete / overlapping 1-min daily activity & suppressed abnormal workout records before upserting.
                val deleteDailyIds = dailyPlan.obsoleteDailyClientIds + dailyPlan.obsoleteWorkoutClientIds
                if (deleteDailyIds.isNotEmpty()) {
                    if (allowSteps) {
                        val (added, confirmed) = deleteObsoleteRecords(
                            StepsRecord::class.java,
                            "steps",
                            deleteDailyIds,
                            countInBanner = true,
                        )
                        cleanedCount += added
                        remainingCleanedWorkouts.retainAll(confirmed)
                    }
                    if (allowCalories) {
                        val (added, confirmed) = deleteObsoleteRecords(
                            TotalCaloriesBurnedRecord::class.java,
                            "cal",
                            deleteDailyIds,
                            countInBanner = true,
                        )
                        cleanedCount += added
                        remainingCleanedWorkouts.retainAll(confirmed)
                    }
                }

                val dailyRecords = OppoHealthDbReader.buildDailyStepsAndCaloriesRecords(
                    plan = dailyPlan,
                    minStartMs = dailyStart,
                    allowSteps = allowSteps,
                    allowCalories = allowCalories,
                )
                if (dailyRecords.isNotEmpty()) {
                    var lastDailyProgressMs = 0L
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(
                        context = context,
                        records = dailyRecords,
                        batchSize = DEFAULT_BATCH_SIZE,
                        onProgress = { processed, total ->
                            if (total > DEFAULT_BATCH_SIZE && processed < total) {
                                val nowElapsed = SystemClock.elapsedRealtime()
                                if (nowElapsed - lastDailyProgressMs >= 2_000L) {
                                    lastDailyProgressMs = nowElapsed
                                    emitStep(6, "步数与热量 ($processed/$total)")
                                }
                            }
                        },
                    )
                    dailyActivityCount += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        if (updateWatermark(dailyKey, dailyPlan.maxObservedTsMs)) {
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                } else if (updateWatermark(dailyKey, dailyPlan.maxObservedTsMs)) {
                    saveWatermarks(context, watermarks)
                }
            }

            if (dailyPlan != null && dailyPlan.obsoleteWorkoutClientIds.isNotEmpty()) {
                if (allowExercise) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        ExerciseSessionRecord::class.java,
                        "ex",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = true,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
                if (allowDistance) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        DistanceRecord::class.java,
                        "wdist",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = false,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
                if (allowHr) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        HeartRateRecord::class.java,
                        "whr",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = false,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
                if (allowFloors) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        FloorsClimbedRecord::class.java,
                        "wfloors",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = false,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
                if (allowElevation) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        ElevationGainedRecord::class.java,
                        "welev",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = false,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
                if (allowSteps) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        StepsCadenceRecord::class.java,
                        "wcad",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = false,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
                if (allowSpeed) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        SpeedRecord::class.java,
                        "wspeed",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = false,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
                if (allowVo2Max) {
                    val (added, confirmed) = deleteObsoleteRecords(
                        Vo2MaxRecord::class.java,
                        "wvo2",
                        dailyPlan.obsoleteWorkoutClientIds,
                        countInBanner = false,
                    )
                    cleanedCount += added
                    remainingCleanedWorkouts.retainAll(confirmed)
                }
            }

            // Step 7/8: Daily Distance (workout intervals excluded)
            emitStep(7, "日常距离")
            if (dailyPlan != null && distanceStart != null) {
                if (dailyPlan.obsoleteDailyDistanceClientIds.isNotEmpty()) {
                    val (added, _) = deleteObsoleteRecords(
                        DistanceRecord::class.java,
                        "ddist",
                        dailyPlan.obsoleteDailyDistanceClientIds,
                        countInBanner = true,
                    )
                    cleanedCount += added
                }
                val distBatch = OppoHealthDbReader.buildDailyDistanceRecords(dailyPlan, distanceStart)
                if (distBatch.records.isNotEmpty()) {
                    var lastDistProgressMs = 0L
                    val res = PlatformHealthConnectApi34.insertRecordsDetailed(
                        context = context,
                        records = distBatch.records,
                        batchSize = DEFAULT_BATCH_SIZE,
                        onProgress = { processed, total ->
                            if (total > DEFAULT_BATCH_SIZE && processed < total) {
                                val nowElapsed = SystemClock.elapsedRealtime()
                                if (nowElapsed - lastDistProgressMs >= 2_000L) {
                                    lastDistProgressMs = nowElapsed
                                    emitStep(7, "日常距离 ($processed/$total)")
                                }
                            }
                        },
                    )
                    distanceCount += res.insertedCount
                    hostWritten += res.insertedCount
                    if (res.allSucceeded) {
                        if (updateWatermark(distanceKey, distBatch.maxTimestampMs)) {
                            saveWatermarks(context, watermarks)
                        }
                    } else {
                        failedStages++
                    }
                } else if (updateWatermark(distanceKey, distBatch.maxTimestampMs)) {
                    saveWatermarks(context, watermarks)
                }
            }
            if (cleanedIdsChanged) {
                saveCleanedIds(context, previouslyCleaned)
            }

            // Step 8/8: Companion body-composition & wrist temperature
            emitStep(8, "体成分与腕温")
            val companionWindowScales = scaleSamples.filter { it.timestampMs >= scaleCompanionStart }
            val companionScales = companionWindowScales.filter { it.hasCompanionMetrics }
            if (companionScales.isEmpty()) {
                val maxCompanionWindowTs = companionWindowScales.maxOfOrNull { it.timestampMs }
                if (maxCompanionWindowTs != null && updateWatermark(scaleCompanionKey, maxCompanionWindowTs)) {
                    saveWatermarks(context, watermarks)
                }
            }
            val tempKey = "${accountKey}_temp"
            val tempResult: WristTempGroupedResult = if (Build.VERSION.SDK_INT >= 35) {
                val zoneId = ZoneId.systemDefault()
                val rawTempStart = HealthConnectSyncPolicy.computeWindowStart(
                    storedWatermarkMs = watermarks[tempKey] ?: 0L,
                    nowMs = now,
                    overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
                    fullBackfill = fullBackfill,
                    initialLookbackMs = initialLookbackMs,
                )
                OppoHealthDbReader.collectWristTempResult(cl, rawSsoid, rawTempStart, now, zoneId)
            } else {
                WristTempGroupedResult(emptyList())
            }

            val activeCalEntries = if (dailyPlan != null && activeCalStart != null) {
                val dailyAcals = dailyPlan.calorieBuckets
                    .asSequence()
                    .filter { it.startMs >= activeCalStart && it.endMs > it.startMs }
                    .map { bucket ->
                        ActiveCalorieEntry(
                            startMs = bucket.startMs,
                            endMs = bucket.endMs,
                            zoneOffsetSeconds = OppoHealthDbReader.resolveZoneOffsetSeconds(bucket.timezone, bucket.endMs),
                            caloriesCal = bucket.caloriesCal,
                            clientRecordId = "ohealthconnect-acal-${bucket.startMs}",
                            version = now,
                        )
                    }
                val workoutAcals = dailyPlan.activeWorkoutCalories
                    .asSequence()
                    .filter { it.endMs >= activeCalStart && it.endMs > it.startMs }
                    .map { bucket ->
                        ActiveCalorieEntry(
                            startMs = bucket.startMs,
                            endMs = bucket.endMs,
                            zoneOffsetSeconds = OppoHealthDbReader.resolveZoneOffsetSeconds(bucket.timezone, bucket.endMs),
                            caloriesCal = bucket.caloriesCal,
                            clientRecordId = "ohealthconnect-acal-w-${bucket.startMs}",
                            version = now,
                        )
                    }
                (dailyAcals + workoutAcals).toList()
            } else {
                emptyList()
            }
            val obsoleteActiveCalIds = if (dailyPlan != null && activeCalStart != null) {
                (dailyPlan.obsoleteDailyClientIds.map { "ohealthconnect-acal-$it" } +
                    dailyPlan.obsoleteWorkoutClientIds.map { "ohealthconnect-acal-w-$it" }).distinct()
            } else {
                emptyList()
            }

            val companionPayload = CompanionSyncPayload(
                scaleSamples = companionScales,
                wristTempSessions = tempResult.sessions,
                supersededSkinTempClientIds = tempResult.supersededStatClientIds,
                activeCalories = activeCalEntries,
                obsoleteActiveCalIds = obsoleteActiveCalIds,
            )
            var companionActiveCalCleanupOk = true
            if (!companionPayload.isEmpty) {
                val companionRes = sendToCompanion(
                    context = context,
                    payload = companionPayload,
                    fromForegroundRequest = (requestId != null),
                )
                companionActiveCalCleanupOk = companionRes.activeCalOk && companionRes.activeCalQueued == 0
                companionWritten += companionRes.inserted
                scaleCompanionCount += companionRes.scaleInserted
                skinTempCount += companionRes.skinTempInserted
                activeCalCount += companionRes.activeCalInserted
                var wmChanged = false
                if (companionRes.scaleOk && companionRes.scaleQueued == 0 &&
                    updateWatermark(scaleCompanionKey, companionWindowScales.maxOfOrNull { it.timestampMs })
                ) {
                    wmChanged = true
                }
                if (Build.VERSION.SDK_INT >= 35 &&
                    companionRes.skinTempOk && companionRes.skinTempQueued == 0 &&
                    updateWatermark(tempKey, tempResult.sessions.maxOfOrNull { it.endTimeMs })
                ) {
                    wmChanged = true
                }
                if (activeCalStart != null &&
                    companionRes.activeCalOk && companionRes.activeCalQueued == 0 &&
                    updateWatermark(activeCalKey, dailyPlan?.maxObservedTsMs)
                ) {
                    wmChanged = true
                }
                if (wmChanged) {
                    saveWatermarks(context, watermarks)
                }
                if (!companionRes.ok) {
                    failedStages++
                }
            } else {
                if (activeCalStart != null && updateWatermark(activeCalKey, dailyPlan?.maxObservedTsMs)) {
                    saveWatermarks(context, watermarks)
                }
                if (requestId != null) {
                    val blockedMarkerFile = noBackupFile(context, COMPANION_BLOCKED_FILE_NAME)
                    if (blockedMarkerFile.isFile) {
                        runCatching {
                            MiHomeBridgeClient.syncCompanionHealthConnect(
                                context = context,
                                payloadJson = "{}",
                                previouslyBlocked = true,
                                fromForegroundRequest = true,
                            )
                        }.onSuccess {
                            runCatching { blockedMarkerFile.delete() }
                        }
                    }
                }
            }

            workoutsResult?.takeIf { it.querySucceeded }?.let { qr ->
                val cleanedForLedger = resolveCleanedWorkoutIds(
                    remainingHostCleanedWorkouts = remainingCleanedWorkouts,
                    anyHostWorkoutPermission = allowSteps || allowCalories || allowExercise ||
                        allowDistance || allowHr || allowFloors || allowElevation || allowSpeed || allowVo2Max,
                    hasCompanionActiveCalPermission = activeCalStart != null,
                    companionActiveCalCleanupOk = companionActiveCalCleanupOk,
                )
                val updatedLedger = DailyActivityDeduplicator.applyWorkoutLedgerUpdates(
                    ledger = workoutLedger,
                    queriedWorkouts = qr.intervals,
                    cleanedWorkoutIds = cleanedForLedger,
                )
                if (updatedLedger != workoutLedger) {
                    saveWorkoutLedger(context, updatedLedger)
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
                        lookbackDays = resolvedLookbackDays,
                        hostWritten = hostWritten,
                        companionWritten = companionWritten,
                        hrvCount = hrvCount,
                        scaleHostCount = scaleHostCount,
                        spo2Count = spo2Count,
                        hrCount = hrCount,
                        sleepCount = sleepCount,
                        dailyActivityCount = dailyActivityCount,
                        distanceCount = distanceCount,
                        scaleCompanionCount = scaleCompanionCount,
                        skinTempCount = skinTempCount,
                        activeCalCount = activeCalCount,
                        cleanedCount = cleanedCount,
                        failedStages = failedStages,
                    ),
                )
            }

            BridgeLog.i(
                "HC sync done backfill=$fullBackfill days=$resolvedLookbackDays hostWritten=$hostWritten " +
                    "sleep=$sleepCount daily=$dailyActivityCount dist=$distanceCount cleaned=$cleanedCount " +
                    "companionWritten=$companionWritten scaleCompanion=$scaleCompanionCount " +
                    "skinTemp=$skinTempCount activeCal=$activeCalCount failedStages=$failedStages",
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

    private fun emitSyncStatus(context: Context, requestId: String, snapshot: SyncProgressSnapshot) {
        val hostProof = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_HOST_PROOF).setPackage(BridgeConstants.TARGET_PACKAGE),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val intent = Intent(HealthConnectSyncStatus.ACTION_HC_SYNC_STATUS)
            .setPackage(BuildConfig.APPLICATION_ID)
            .putExtra(EXTRA_HOST_PROOF, hostProof)
            .putExtra(HealthConnectSyncStatus.EXTRA_REQUEST_ID, requestId)
            .putExtra(HealthConnectSyncStatus.EXTRA_STATE, snapshot.state)
            .putExtra(HealthConnectSyncStatus.EXTRA_STEP, snapshot.step)
            .putExtra(HealthConnectSyncStatus.EXTRA_TOTAL_STEPS, snapshot.totalSteps)
            .putExtra(HealthConnectSyncStatus.EXTRA_STAGE_LABEL, snapshot.stageLabel)
            .putExtra(HealthConnectSyncStatus.EXTRA_FULL_BACKFILL, snapshot.fullBackfill)
            .putExtra(HealthConnectSyncStatus.EXTRA_LOOKBACK_DAYS, snapshot.lookbackDays)
            .putExtra(HealthConnectSyncStatus.EXTRA_HOST_WRITTEN, snapshot.hostWritten)
            .putExtra(HealthConnectSyncStatus.EXTRA_COMPANION_WRITTEN, snapshot.companionWritten)
            .putExtra(HealthConnectSyncStatus.EXTRA_HRV_COUNT, snapshot.hrvCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SCALE_HOST_COUNT, snapshot.scaleHostCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SPO2_COUNT, snapshot.spo2Count)
            .putExtra(HealthConnectSyncStatus.EXTRA_HR_COUNT, snapshot.hrCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SLEEP_COUNT, snapshot.sleepCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_DAILY_ACTIVITY_COUNT, snapshot.dailyActivityCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_DISTANCE_COUNT, snapshot.distanceCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SCALE_COMPANION_COUNT, snapshot.scaleCompanionCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_SKIN_TEMP_COUNT, snapshot.skinTempCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_ACTIVE_CAL_COUNT, snapshot.activeCalCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_CLEANED_COUNT, snapshot.cleanedCount)
            .putExtra(HealthConnectSyncStatus.EXTRA_FAILED_STAGES, snapshot.failedStages)
            .putExtra(HealthConnectSyncStatus.EXTRA_ERROR_MESSAGE, snapshot.errorMessage)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.sendBroadcast(intent, null, options)
            } else {
                context.sendBroadcast(intent)
            }
        }.onFailure {
            BridgeLog.e("HC status broadcast failed: ${it.javaClass.simpleName}")
        }
    }

    internal fun isValidCallerBroadcast(
        fromPkg: String?,
        fromUid: Int,
        hostUid: Int,
        proofCreatorPkg: String?,
        proofCreatorUid: Int,
    ): Boolean {
        if (fromPkg != BuildConfig.APPLICATION_ID) return false
        if (fromUid == android.os.Process.INVALID_UID || fromUid < 0) return false
        if (fromUid / 100000 != hostUid / 100000) return false
        if (proofCreatorPkg != BuildConfig.APPLICATION_ID) return false
        return proofCreatorUid == fromUid
    }

    private fun sendToCompanion(
        context: Context,
        payload: CompanionSyncPayload,
        fromForegroundRequest: Boolean = false,
    ): CompanionSyncResult {
        val blockedMarkerFile = noBackupFile(context, COMPANION_BLOCKED_FILE_NAME)
        val previouslyBlocked = blockedMarkerFile.isFile
        val chunks = HealthConnectPayloadCodec.encodeChunks(payload)
        var totalInserted = 0
        var totalScaleInserted = 0
        var totalSkinTempInserted = 0
        var totalActiveCalInserted = 0
        var allOk = true
        var scaleOk = true
        var skinTempOk = true
        var activeCalOk = true
        var lastScaleQueued = 0
        var lastSkinTempQueued = 0
        var lastActiveCalQueued = 0
        var providerUnavailable = false
        var anyChunkDelivered = false
        for (json in chunks) {
            val res = runCatching {
                val result = MiHomeBridgeClient.syncCompanionHealthConnect(
                    context = context,
                    payloadJson = json,
                    previouslyBlocked = previouslyBlocked,
                    fromForegroundRequest = fromForegroundRequest,
                )
                anyChunkDelivered = true
                val inserted = result.getInt("inserted", 0)
                val scaleInserted = result.getInt("scaleInserted", 0)
                val skinTempInserted = result.getInt("skinTempInserted", 0)
                val activeCalInserted = result.getInt("activeCalInserted", 0)
                val queued = result.getInt("queued", 0)
                val chunkAllOk = result.getBoolean("allSucceeded", true)
                val chunkScaleOk = result.getBoolean("scaleSucceeded", chunkAllOk)
                val chunkSkinOk = result.getBoolean("skinTempSucceeded", chunkAllOk)
                val chunkActiveCalOk = result.getBoolean("activeCalSucceeded", chunkAllOk)
                lastScaleQueued = result.getInt("scaleQueued", if (chunkScaleOk) 0 else queued)
                lastSkinTempQueued = result.getInt("skinTempQueued", if (chunkSkinOk) 0 else queued)
                lastActiveCalQueued = result.getInt("activeCalQueued", if (chunkActiveCalOk) 0 else queued)
                BridgeLog.i(
                    "HC companion synced inserted=$inserted scale=$scaleInserted skinTemp=$skinTempInserted " +
                        "activeCal=$activeCalInserted queued=$queued scaleQ=$lastScaleQueued tempQ=$lastSkinTempQueued acalQ=$lastActiveCalQueued ok=$chunkAllOk",
                )
                totalInserted += inserted
                totalScaleInserted += scaleInserted
                totalSkinTempInserted += skinTempInserted
                totalActiveCalInserted += activeCalInserted
                if (!chunkAllOk) allOk = false
                if (!chunkScaleOk) scaleOk = false
                if (!chunkSkinOk) skinTempOk = false
                if (!chunkActiveCalOk) activeCalOk = false
            }.onFailure {
                allOk = false
                if (payload.scaleSamples.isNotEmpty()) scaleOk = false
                if (payload.wristTempSessions.isNotEmpty()) skinTempOk = false
                if (payload.activeCalories.isNotEmpty() || payload.obsoleteActiveCalIds.isNotEmpty()) activeCalOk = false
                if (MiHomeBridgeClient.isProviderUnavailableError(it)) {
                    providerUnavailable = true
                    writeTextAtomically(blockedMarkerFile, System.currentTimeMillis().toString())
                    BridgeLog.e("HC companion IPC blocked by OS (allow background execution / associated startup for OHealth Connect)")
                } else {
                    BridgeLog.e("HC companion IPC failed: ${it.javaClass.simpleName}")
                }
            }
            if (res.isFailure) break
        }
        if (!providerUnavailable && anyChunkDelivered && blockedMarkerFile.isFile) {
            runCatching { blockedMarkerFile.delete() }
        }
        return CompanionSyncResult(
            ok = allOk,
            inserted = totalInserted,
            scaleInserted = totalScaleInserted,
            skinTempInserted = totalSkinTempInserted,
            activeCalInserted = totalActiveCalInserted,
            scaleOk = scaleOk,
            skinTempOk = skinTempOk,
            activeCalOk = activeCalOk,
            scaleQueued = lastScaleQueued,
            skinTempQueued = lastSkinTempQueued,
            activeCalQueued = lastActiveCalQueued,
        )
    }

    private fun withCrossProcessSyncLock(
        context: Context,
        waitForLock: Boolean,
        requestId: String?,
        block: () -> Unit,
    ): LockOutcome {
        if (requestId != null && isRequestAlreadyClaimed(context, requestId)) return LockOutcome.ALREADY_CLAIMED
        val lockFile = noBackupFile(context, LOCK_FILE_NAME)
        val raf = RandomAccessFile(lockFile, "rw")
        try {
            val channel = raf.channel
            var lock: FileLock? = channel.tryLock()
            if (lock == null && waitForLock) {
                for (attempt in 0 until LOCK_WAIT_ATTEMPTS) {
                    if (requestId != null && isRequestAlreadyClaimed(context, requestId)) return LockOutcome.ALREADY_CLAIMED
                    Thread.sleep(LOCK_WAIT_INTERVAL_MS)
                    lock = channel.tryLock()
                    if (lock != null) break
                }
            }
            if (lock == null) {
                BridgeLog.i("HC sync skipped: another process holds sync lock")
                return LockOutcome.BUSY
            }
            try {
                if (requestId != null && isRequestAlreadyClaimed(context, requestId)) return LockOutcome.ALREADY_CLAIMED
                block()
                return LockOutcome.EXECUTED
            } finally {
                runCatching { lock.release() }
            }
        } finally {
            runCatching { raf.close() }
        }
    }

    private fun noBackupFile(context: Context, name: String): File {
        val dir = runCatching { context.noBackupFilesDir }.getOrNull() ?: context.filesDir
        dir.mkdirs()
        return File(dir, name)
    }

    private fun writeTextAtomically(file: File, content: String) {
        val tmp = File(file.parentFile, "${file.name}.${android.os.Process.myPid()}.tmp")
        runCatching {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                error("Failed to rename ${tmp.name} -> ${file.name}")
            }
        }.onFailure { err ->
            runCatching { tmp.delete() }
            BridgeLog.e("HC atomic file write failed: ${file.name}", err)
        }
    }

    private fun isRequestAlreadyClaimed(context: Context, requestId: String): Boolean {
        val file = noBackupFile(context, LAST_REQUEST_FILE_NAME)
        if (!file.isFile) return false
        val claimed = runCatching {
            file.readText(Charsets.UTF_8).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }.getOrNull() ?: return false
        return requestId in claimed
    }

    private fun claimRequestId(context: Context, requestId: String) {
        val file = noBackupFile(context, LAST_REQUEST_FILE_NAME)
        val existing = if (file.isFile) {
            runCatching {
                file.readText(Charsets.UTF_8).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            }.getOrElse { mutableListOf() }
        } else {
            mutableListOf()
        }
        existing.remove(requestId)
        existing.add(requestId)
        val trimmed = existing.takeLast(MAX_CLAIMED_REQUEST_HISTORY).joinToString("\n")
        writeTextAtomically(file, trimmed)
    }

    private fun loadWatermarks(context: Context): MutableMap<String, Long> {
        val file = noBackupFile(context, WATERMARKS_FILE_NAME)
        if (!file.isFile) return LinkedHashMap()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        return HealthConnectSyncPolicy.parseWatermarks(raw)
    }

    private fun kotlinUnit(cl: ClassLoader): Any? =
        runCatching { cl.loadClass("kotlin.Unit").getField("INSTANCE").get(null) }.getOrNull()

    private fun saveWatermarks(context: Context, watermarks: Map<String, Long>) =
        writeTextAtomically(noBackupFile(context, WATERMARKS_FILE_NAME), HealthConnectSyncPolicy.encodeWatermarks(watermarks))

    private fun loadCleanedIds(context: Context): LinkedHashSet<String> {
        val file = noBackupFile(context, CLEANED_IDS_FILE_NAME)
        val out = LinkedHashSet<String>()
        if (!file.isFile) return out
        runCatching {
            file.readText(Charsets.UTF_8)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { out += it }
        }
        return out
    }

    private fun saveCleanedIds(context: Context, ids: Set<String>) {
        val trimmed = if (ids.size > MAX_CLEANED_IDS_HISTORY) {
            ids.toList().takeLast(MAX_CLEANED_IDS_HISTORY)
        } else {
            ids.toList()
        }
        writeTextAtomically(noBackupFile(context, CLEANED_IDS_FILE_NAME), trimmed.joinToString("\n"))
    }

    private fun loadWorkoutLedger(context: Context): LinkedHashMap<Long, Long> {
        val file = noBackupFile(context, WORKOUT_LEDGER_FILE_NAME)
        if (!file.isFile) return LinkedHashMap()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        return DailyActivityDeduplicator.parseWorkoutLedger(raw)
    }

    private fun saveWorkoutLedger(context: Context, ledger: Map<Long, Long>) {
        writeTextAtomically(
            noBackupFile(context, WORKOUT_LEDGER_FILE_NAME),
            DailyActivityDeduplicator.encodeWorkoutLedger(ledger),
        )
    }
}
