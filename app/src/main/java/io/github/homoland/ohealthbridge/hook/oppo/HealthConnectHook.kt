package io.github.homoland.ohealthbridge.hook.oppo

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.health.connect.datatypes.Device
import android.health.connect.datatypes.Record
import android.os.Build
import io.github.homoland.ohealthbridge.BridgeConstants
import io.github.homoland.ohealthbridge.BridgeLog
import io.github.homoland.ohealthbridge.healthconnect.CompanionSyncPayload
import io.github.homoland.ohealthbridge.healthconnect.ExtractedScaleSample
import io.github.homoland.ohealthbridge.healthconnect.HealthConnectPayloadCodec
import io.github.homoland.ohealthbridge.healthconnect.PlatformHealthConnectApi34
import io.github.homoland.ohealthbridge.healthconnect.ScaleBodyCompositionExtractor
import io.github.homoland.ohealthbridge.healthconnect.WristTempPoint
import io.github.homoland.ohealthbridge.healthconnect.WristTempSessionGrouper
import io.github.homoland.ohealthbridge.hook.XposedApi
import io.github.homoland.ohealthbridge.xiaomi.MiHomeBridgeClient
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-channel Health Connect enhancement installed inside OPPO Health:
 * 1) Writes host-permitted missing/higher-granularity records directly via Android 14+ HealthConnectManager.
 * 2) Extracts additional body-composition and Android 15+ wrist-temperature sessions to the OHealth Bridge companion app.
 */
internal object HealthConnectHook {
    const val ACTION_REQUEST_HC_SYNC = "io.github.homoland.ohealthbridge.ACTION_REQUEST_HC_SYNC"
    private const val PREFS_WATERMARKS = "ohealthbridge_hc_watermarks"
    private const val INITIAL_LOOKBACK_MS = 30L * 24 * 60 * 60 * 1000L
    private const val OVERLAP_MS = 5L * 60 * 1000L
    private const val TEMP_OVERLAP_MS = 12L * 60 * 60 * 1000L
    private const val FULL_SYNC_DEBOUNCE_MS = 30_000L
    private const val PAGE_SIZE = 5000

    private const val TABLE_SPORT_DATA_DETAIL = 1001
    private const val TABLE_HEART_RATE = 1008
    private const val TABLE_SPO2 = 1014
    private const val TABLE_WEIGHT_BODY_FAT = 1021
    private const val TABLE_WRIST_TEMPERATURE = 1063
    private const val TABLE_PHYSICAL_MENTAL_STATUS = 1073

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
                    BridgeLog.i("HC sync requested via foreground broadcast")
                    scheduleFullSync(cl, force = true)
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

    private fun scheduleFullSync(cl: ClassLoader, force: Boolean = false) {
        if (Build.VERSION.SDK_INT < 34) return
        val now = System.currentTimeMillis()
        if (!force && now - lastFullSyncMs.get() < FULL_SYNC_DEBOUNCE_MS) return
        if (!fullSyncQueued.compareAndSet(false, true)) return

        syncExecutor.execute {
            try {
                val runStart = System.currentTimeMillis()
                if (!force && runStart - lastFullSyncMs.get() < FULL_SYNC_DEBOUNCE_MS) return@execute
                lastFullSyncMs.set(runStart)
                runFullSync(cl)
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
                        clientRecordId = "ohealthbridge-scale-hr-${sample.timestampMs}",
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

    private fun runFullSync(cl: ClassLoader) {
        val context = OppoReflect.context()?.applicationContext ?: return
        val accountMgr = runCatching { OppoAccount.manager(cl) }.getOrNull() ?: return
        val rawSsoid = (runCatching { OppoReflect.call(accountMgr, "getSsoid") }.getOrNull() as? String)
            ?.takeIf { it.isNotBlank() } ?: return
        val accountKey = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return

        val now = System.currentTimeMillis()
        val defaultStart = now - INITIAL_LOOKBACK_MS
        val prefs = context.getSharedPreferences(PREFS_WATERMARKS, Context.MODE_PRIVATE)
        val hostRecords = mutableListOf<Record>()
        val syncedKeys = mutableListOf<String>()

        if (PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HRV)) {
            val wmKey = "${accountKey}_hrv"
            val startMs = windowStart(prefs.getLong(wmKey, 0L), defaultStart, OVERLAP_MS)
            val records = collectHrvRecords(cl, rawSsoid, startMs, now)
            hostRecords += records
            syncedKeys += wmKey
        }

        val allowWeight = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_WEIGHT)
        val allowBodyFat = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_BODY_FAT)
        val allowHr = PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_HEART_RATE)

        if (allowHr) {
            val wmKey = "${accountKey}_hr"
            val rawStart = windowStart(prefs.getLong(wmKey, 0L), defaultStart, OVERLAP_MS)
            val minuteAlignedStart = (rawStart / 60_000L) * 60_000L
            hostRecords += collectHighResHeartRateRecords(cl, rawSsoid, minuteAlignedStart, now)
            syncedKeys += wmKey
        }

        if (PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_SPO2)) {
            val wmKey = "${accountKey}_spo2"
            val startMs = windowStart(prefs.getLong(wmKey, 0L), defaultStart, OVERLAP_MS)
            hostRecords += collectSpo2Type4Records(cl, rawSsoid, startMs, now)
            syncedKeys += wmKey
        }

        if (PlatformHealthConnectApi34.hasPermission(context, PlatformHealthConnectApi34.PERM_DISTANCE)) {
            val wmKey = "${accountKey}_distance"
            val startMs = windowStart(prefs.getLong(wmKey, 0L), defaultStart, OVERLAP_MS)
            hostRecords += collectDailyDistanceRecords(cl, rawSsoid, startMs, now)
            syncedKeys += wmKey
        }

        val scaleHostKey = "${accountKey}_scale_host"
        val scaleCompanionKey = "${accountKey}_scale_companion"
        val scaleHostStart = windowStart(prefs.getLong(scaleHostKey, 0L), defaultStart, OVERLAP_MS)
        val scaleCompanionStart = windowStart(prefs.getLong(scaleCompanionKey, 0L), defaultStart, OVERLAP_MS)
        val scaleQueryStart = minOf(scaleHostStart, scaleCompanionStart)
        val scaleSamples = collectScaleSamples(cl, rawSsoid, scaleQueryStart, now)

        val anyHostScalePerm = allowWeight || allowBodyFat || allowHr
        if (anyHostScalePerm) {
            scaleSamples
                .filter { it.timestampMs >= scaleHostStart }
                .forEach { sample ->
                    if (allowWeight) {
                        hostRecords += PlatformHealthConnectApi34.weightRecord(
                            timestampMs = sample.timestampMs,
                            zoneOffsetSeconds = sample.zoneOffsetSeconds,
                            weightKg = sample.weightKg,
                            deviceModel = sample.deviceModel,
                        )
                    }
                    if (allowBodyFat && sample.bodyFatPct != null) {
                        hostRecords += PlatformHealthConnectApi34.bodyFatRecord(
                            timestampMs = sample.timestampMs,
                            zoneOffsetSeconds = sample.zoneOffsetSeconds,
                            bodyFatPct = sample.bodyFatPct,
                            deviceModel = sample.deviceModel,
                        )
                    }
                    if (allowHr && sample.heartRateBpm != null) {
                        hostRecords += PlatformHealthConnectApi34.heartRateRecord(
                            startMs = sample.timestampMs,
                            endMs = sample.timestampMs + 1000L,
                            zoneOffsetSeconds = sample.zoneOffsetSeconds,
                            samples = listOf(sample.timestampMs to sample.heartRateBpm.toLong()),
                            clientRecordId = "ohealthbridge-scale-hr-${sample.timestampMs}",
                            clientRecordVersion = sample.timestampMs,
                            deviceType = Device.DEVICE_TYPE_SCALE,
                            deviceModel = sample.deviceModel,
                        )
                    }
                }
            syncedKeys += scaleHostKey
        }

        val hostOk = if (hostRecords.isNotEmpty()) {
            PlatformHealthConnectApi34.insertRecords(context, hostRecords)
        } else {
            true
        }
        if (hostOk && syncedKeys.isNotEmpty()) {
            prefs.edit().apply {
                syncedKeys.forEach { key -> putLong(key, now) }
            }.apply()
        }

        val companionScales = scaleSamples.filter { s ->
            s.timestampMs >= scaleCompanionStart && (
                s.leanBodyMassKg != null ||
                    s.boneMassKg != null ||
                    s.bodyWaterMassKg != null ||
                    s.bmrKcalPerDay != null
                )
        }

        val tempKey = "${accountKey}_temp"
        val tempSessions = if (Build.VERSION.SDK_INT >= 35) {
            val tempStart = windowStart(prefs.getLong(tempKey, 0L), defaultStart, TEMP_OVERLAP_MS)
            collectWristTempSessions(cl, rawSsoid, tempStart, now)
        } else {
            emptyList()
        }

        val companionPayload = CompanionSyncPayload(
            scaleSamples = companionScales,
            wristTempSessions = tempSessions,
        )
        val companionOk = if (!companionPayload.isEmpty) {
            sendToCompanion(context, companionPayload)
        } else {
            true
        }
        if (companionOk) {
            prefs.edit().apply {
                putLong(scaleCompanionKey, now)
                if (Build.VERSION.SDK_INT >= 35) putLong(tempKey, now)
            }.apply()
        }
    }

    private fun collectHrvRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): List<Record> {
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
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val value = (OppoReflect.read(item, "getValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || value !in 1..200 || ts <= 0L) continue
            if (!seenTimestamps.add(ts)) continue
            val model = OppoReflect.readString(item, "getClientModel") ?: "OPPO Watch"
            records += PlatformHealthConnectApi34.hrvRecord(
                timestampMs = ts,
                zoneOffsetSeconds = zoneOffsetSeconds(ts),
                rmssdMs = value.toDouble(),
                deviceModel = model,
            )
        }
        return records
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
    ): List<Record> {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_HEART_RATE,
            startMs = startMs,
            endMs = endMs,
            maxPages = 20,
            dataReadType = "one_day_or_one_data",
            tsExtractor = { (OppoReflect.read(it, "getDataCreatedTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val buckets = LinkedHashMap<Pair<String, Long>, MutableList<Pair<Long, Long>>>()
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
            val maxTs = sorted.last().first
            val bucketEndMs = if (maxTs > minTs) maxTs else minTs + 1000L
            val clientRecordId = "hr-${Integer.toHexString(devId.hashCode())}-$bucketStartMs"
            records += PlatformHealthConnectApi34.heartRateRecord(
                startMs = minTs,
                endMs = bucketEndMs,
                zoneOffsetSeconds = zoneOffsetSeconds(bucketStartMs),
                samples = sorted,
                clientRecordId = clientRecordId,
                clientRecordVersion = maxTs + 1L,
                deviceType = Device.DEVICE_TYPE_WATCH,
                deviceModel = null,
            )
        }
        return records
    }

    private fun collectSpo2Type4Records(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): List<Record> {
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
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val spo2 = (OppoReflect.read(item, "getBloodOxygenSaturationValue") as? Number)?.toInt() ?: continue
            val ts = (OppoReflect.read(item, "getDataCreatedTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || spo2 !in 50..100 || ts <= 0L) continue
            if (!seen.add(ts)) continue
            records += PlatformHealthConnectApi34.spo2Record(
                timestampMs = ts,
                zoneOffsetSeconds = zoneOffsetSeconds(ts),
                spo2Pct = spo2.toDouble(),
                deviceModel = "OPPO Watch",
            )
        }
        return records
    }

    private fun collectDailyDistanceRecords(cl: ClassLoader, rawSsoid: String, startMs: Long, endMs: Long): List<Record> {
        val raw = queryPaginated(
            cl = cl,
            rawSsoid = rawSsoid,
            tableId = TABLE_SPORT_DATA_DETAIL,
            startMs = startMs,
            endMs = endMs,
            maxPages = 20,
            dataReadType = "one_day_or_one_data",
            tsExtractor = { (OppoReflect.read(it, "getStartTimestamp") as? Number)?.toLong() ?: 0L },
        )
        val seen = HashSet<Pair<String, Long>>()
        val records = mutableListOf<Record>()
        for (item in raw) {
            val display = (OppoReflect.read(item, "getDisplay") as? Number)?.toInt() ?: continue
            val workout = (OppoReflect.read(item, "getWorkout") as? Number)?.toInt() ?: continue
            val distance = (OppoReflect.read(item, "getDistance") as? Number)?.toInt() ?: continue
            val startTs = (OppoReflect.read(item, "getStartTimestamp") as? Number)?.toLong() ?: continue
            if (display != 1 || workout != 0 || distance !in 1..100_000 || startTs <= 0L) continue
            val devId = OppoReflect.readString(item, "getDeviceUniqueId").orEmpty()
            if (!seen.add(devId to startTs)) continue
            val clientRecordId = "ohealthbridge-dist-${Integer.toHexString(devId.hashCode())}-$startTs"
            records += PlatformHealthConnectApi34.distanceRecord(
                startMs = startTs,
                endMs = startTs + 60_000L,
                zoneOffsetSeconds = zoneOffsetSeconds(startTs),
                meters = distance.toDouble(),
                clientRecordId = clientRecordId,
            )
        }
        return records
    }

    private fun collectWristTempSessions(
        cl: ClassLoader,
        rawSsoid: String,
        startMs: Long,
        endMs: Long,
    ) = queryPaginated(
        cl = cl,
        rawSsoid = rawSsoid,
        tableId = TABLE_WRIST_TEMPERATURE,
        startMs = startMs,
        endMs = endMs,
        maxPages = 10,
        tsExtractor = { (OppoReflect.read(it, "getStartTimestamp") as? Number)?.toLong() ?: 0L },
    ).mapNotNull { item ->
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
    }.let { points ->
        WristTempSessionGrouper.group(points) { ts -> zoneOffsetSeconds(ts) }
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

    private fun sendToCompanion(context: Context, payload: CompanionSyncPayload): Boolean {
        val json = HealthConnectPayloadCodec.encode(payload)
        return runCatching {
            val result = MiHomeBridgeClient.syncCompanionHealthConnect(context, json)
            val inserted = result.getInt("inserted", 0)
            val queued = result.getInt("queued", 0)
            BridgeLog.i("HC companion synced inserted=$inserted queued=$queued")
            true
        }.onFailure {
            if (MiHomeBridgeClient.isProviderUnavailableError(it)) {
                BridgeLog.e("HC companion IPC blocked by OS (allow associated startup for OHealth Bridge)")
            } else {
                BridgeLog.e("HC companion IPC failed: ${it.javaClass.simpleName}")
            }
        }.getOrDefault(false)
    }

    private fun windowStart(storedWatermarkMs: Long, defaultStartMs: Long, overlapMs: Long): Long =
        if (storedWatermarkMs > 0L) {
            maxOf(defaultStartMs, storedWatermarkMs - overlapMs)
        } else {
            defaultStartMs
        }

    private fun zoneOffsetSeconds(timestampMs: Long): Int =
        ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(timestampMs)).totalSeconds
}
