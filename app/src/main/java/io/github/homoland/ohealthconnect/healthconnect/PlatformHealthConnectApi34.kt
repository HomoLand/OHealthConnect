package io.github.homoland.ohealthconnect.healthconnect

import android.content.Context
import android.content.pm.PackageManager
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.InsertRecordsResponse
import android.health.connect.RecordIdFilter
import android.health.connect.datatypes.ActiveCaloriesBurnedRecord
import android.health.connect.datatypes.BasalMetabolicRateRecord
import android.health.connect.datatypes.BodyFatRecord
import android.health.connect.datatypes.BodyWaterMassRecord
import android.health.connect.datatypes.BoneMassRecord
import android.health.connect.datatypes.Device
import android.health.connect.datatypes.DistanceRecord
import android.health.connect.datatypes.HeartRateRecord
import android.health.connect.datatypes.HeartRateVariabilityRmssdRecord
import android.health.connect.datatypes.LeanBodyMassRecord
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.OxygenSaturationRecord
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.SleepSessionRecord
import android.health.connect.datatypes.StepsRecord
import android.health.connect.datatypes.TotalCaloriesBurnedRecord
import android.health.connect.datatypes.WeightRecord
import android.health.connect.datatypes.units.Energy
import android.health.connect.datatypes.units.Length
import android.health.connect.datatypes.units.Mass
import android.health.connect.datatypes.units.Percentage
import android.health.connect.datatypes.units.Power
import android.os.OutcomeReceiver
import io.github.homoland.ohealthconnect.BridgeLog
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object PlatformHealthConnectApi34 {
    const val PERM_WEIGHT = "android.permission.health.WRITE_WEIGHT"
    const val PERM_BODY_FAT = "android.permission.health.WRITE_BODY_FAT"
    const val PERM_HRV = "android.permission.health.WRITE_HEART_RATE_VARIABILITY"
    const val PERM_HEART_RATE = "android.permission.health.WRITE_HEART_RATE"
    const val PERM_SPO2 = "android.permission.health.WRITE_OXYGEN_SATURATION"
    const val PERM_DISTANCE = "android.permission.health.WRITE_DISTANCE"
    const val PERM_SLEEP = "android.permission.health.WRITE_SLEEP"
    const val PERM_STEPS = "android.permission.health.WRITE_STEPS"
    const val PERM_TOTAL_CALORIES = "android.permission.health.WRITE_TOTAL_CALORIES_BURNED"
    const val PERM_EXERCISE = "android.permission.health.WRITE_EXERCISE"

    const val PERM_LEAN_BODY_MASS = "android.permission.health.WRITE_LEAN_BODY_MASS"
    const val PERM_BONE_MASS = "android.permission.health.WRITE_BONE_MASS"
    const val PERM_BODY_WATER_MASS = "android.permission.health.WRITE_BODY_WATER_MASS"
    const val PERM_BMR = "android.permission.health.WRITE_BASAL_METABOLIC_RATE"
    const val PERM_SKIN_TEMP = "android.permission.health.WRITE_SKIN_TEMPERATURE"
    const val PERM_ACTIVE_CALORIES = "android.permission.health.WRITE_ACTIVE_CALORIES_BURNED"
    const val PERM_FLOORS_CLIMBED = "android.permission.health.WRITE_FLOORS_CLIMBED"
    const val PERM_ELEVATION_GAINED = "android.permission.health.WRITE_ELEVATION_GAINED"
    const val PERM_SPEED = "android.permission.health.WRITE_SPEED"
    const val PERM_VO2_MAX = "android.permission.health.WRITE_VO2_MAX"

    internal enum class InsertErrorKind {
        NONE,
        INVALID_ARGUMENT,
        RATE_LIMITED,
        SECURITY,
        UNSUPPORTED,
        TIMEOUT,
        TRANSIENT,
    }

    internal data class InsertBatchResult(
        val insertedCount: Int,
        val allSucceeded: Boolean,
        val succeededIndices: Set<Int> = emptySet(),
        val invalidDroppedIndices: Set<Int> = emptySet(),
        val terminalError: InsertErrorKind = InsertErrorKind.NONE,
    )

    private const val BATCH_SIZE = 500
    private const val MAX_CONSECUTIVE_TIMEOUTS = 2
    private const val MAX_CONSECUTIVE_TRANSIENT = 2
    private val directExecutor = Executor { it.run() }

    fun hasPermission(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun insertRecords(context: Context, records: List<Record>, batchSize: Int = BATCH_SIZE): Boolean =
        insertRecordsDetailed(context, records, batchSize).allSucceeded

    fun insertRecordsDetailed(
        context: Context,
        records: List<Record>,
        batchSize: Int = BATCH_SIZE,
        onProgress: ((processedCount: Int, totalCount: Int) -> Unit)? = null,
    ): InsertBatchResult {
        if (records.isEmpty()) return InsertBatchResult(insertedCount = 0, allSucceeded = true)
        val manager = context.getSystemService(HealthConnectManager::class.java)
            ?: return InsertBatchResult(
                insertedCount = 0,
                allSucceeded = false,
                terminalError = InsertErrorKind.UNSUPPORTED,
            )
        return insertRecordsWithStrategy(
            items = records,
            batchSize = batchSize,
            onProgress = onProgress,
            insertBatch = { batch -> executeInsertBatch(manager, batch) },
        )
    }

    private fun executeInsertBatch(
        manager: HealthConnectManager,
        batch: List<Record>,
    ): InsertErrorKind {
        val latch = CountDownLatch(1)
        var errorKind = InsertErrorKind.TRANSIENT
        val batchOk = AtomicBoolean(false)
        runCatching {
            manager.insertRecords(
                batch,
                directExecutor,
                object : OutcomeReceiver<InsertRecordsResponse, HealthConnectException> {
                    override fun onResult(result: InsertRecordsResponse) {
                        batchOk.set(true)
                        latch.countDown()
                    }

                    override fun onError(error: HealthConnectException) {
                        BridgeLog.e("HC insertRecords failed: code=${error.errorCode} type=${error.javaClass.simpleName}")
                        errorKind = classifyErrorCode(error.errorCode)
                        latch.countDown()
                    }
                },
            )
        }.onFailure { err ->
            BridgeLog.e("HC insertRecords threw: ${err.javaClass.simpleName}")
            errorKind = when (err) {
                is IllegalArgumentException -> InsertErrorKind.INVALID_ARGUMENT
                is SecurityException -> InsertErrorKind.SECURITY
                is UnsupportedOperationException -> InsertErrorKind.UNSUPPORTED
                else -> InsertErrorKind.TRANSIENT
            }
            latch.countDown()
        }
        val timedOut = !latch.await(15, TimeUnit.SECONDS)
        if (timedOut) {
            BridgeLog.e("HC insertRecords timed out")
            return InsertErrorKind.TIMEOUT
        }
        return if (batchOk.get()) InsertErrorKind.NONE else errorKind
    }

    internal fun classifyErrorCode(errorCode: Int): InsertErrorKind = when (errorCode) {
        HealthConnectException.ERROR_INVALID_ARGUMENT -> InsertErrorKind.INVALID_ARGUMENT
        HealthConnectException.ERROR_RATE_LIMIT_EXCEEDED,
        HealthConnectException.ERROR_DATA_SYNC_IN_PROGRESS -> InsertErrorKind.RATE_LIMITED
        HealthConnectException.ERROR_SECURITY -> InsertErrorKind.SECURITY
        HealthConnectException.ERROR_UNSUPPORTED_OPERATION -> InsertErrorKind.UNSUPPORTED
        else -> InsertErrorKind.TRANSIENT
    }

    internal fun <T> insertRecordsWithStrategy(
        items: List<T>,
        batchSize: Int = BATCH_SIZE,
        onProgress: ((processedCount: Int, totalCount: Int) -> Unit)? = null,
        insertBatch: (List<T>) -> InsertErrorKind,
    ): InsertBatchResult {
        if (items.isEmpty()) return InsertBatchResult(insertedCount = 0, allSucceeded = true)
        val stepSize = batchSize.coerceAtLeast(1)
        val succeededIndices = LinkedHashSet<Int>()
        val invalidDroppedIndices = LinkedHashSet<Int>()
        var terminalError = InsertErrorKind.NONE
        var consecutiveTimeouts = 0
        var consecutiveTransient = 0

        fun notifyProgress() {
            onProgress?.invoke(succeededIndices.size + invalidDroppedIndices.size, items.size)
        }

        fun shouldAbortOn(kind: InsertErrorKind): Boolean = when (kind) {
            InsertErrorKind.NONE -> false
            InsertErrorKind.RATE_LIMITED,
            InsertErrorKind.SECURITY,
            InsertErrorKind.UNSUPPORTED -> true
            InsertErrorKind.TIMEOUT -> {
                consecutiveTimeouts++
                consecutiveTransient = 0
                consecutiveTimeouts >= MAX_CONSECUTIVE_TIMEOUTS
            }
            InsertErrorKind.TRANSIENT -> {
                consecutiveTransient++
                consecutiveTimeouts = 0
                consecutiveTransient >= MAX_CONSECUTIVE_TRANSIENT
            }
            InsertErrorKind.INVALID_ARGUMENT -> false
        }

        fun processRange(lo: Int, hi: Int): Boolean {
            if (lo >= hi) return true
            return when (val kind = insertBatch(items.subList(lo, hi))) {
                InsertErrorKind.NONE -> {
                    consecutiveTimeouts = 0
                    consecutiveTransient = 0
                    for (idx in lo until hi) succeededIndices += idx
                    notifyProgress()
                    true
                }
                InsertErrorKind.INVALID_ARGUMENT -> {
                    consecutiveTimeouts = 0
                    consecutiveTransient = 0
                    if (hi - lo == 1) {
                        invalidDroppedIndices += lo
                        BridgeLog.e("HC dropped single invalid record at index=$lo")
                        notifyProgress()
                        true
                    } else {
                        val mid = lo + (hi - lo) / 2
                        processRange(lo, mid) && processRange(mid, hi)
                    }
                }
                else -> {
                    if (terminalError == InsertErrorKind.NONE) terminalError = kind
                    !shouldAbortOn(kind)
                }
            }
        }

        var start = 0
        while (start < items.size) {
            val end = minOf(start + stepSize, items.size)
            if (!processRange(start, end)) {
                break
            }
            start = end
        }

        val allHandled = (succeededIndices.size + invalidDroppedIndices.size == items.size) &&
            terminalError == InsertErrorKind.NONE
        return InsertBatchResult(
            insertedCount = succeededIndices.size,
            allSucceeded = allHandled,
            succeededIndices = succeededIndices,
            invalidDroppedIndices = invalidDroppedIndices,
            terminalError = terminalError,
        )
    }

    fun buildHostScaleRecords(
        sample: ExtractedScaleSample,
        allowWeight: Boolean,
        allowBodyFat: Boolean,
        allowHr: Boolean,
    ): List<Record> {
        val out = mutableListOf<Record>()
        if (allowWeight) {
            out += weightRecord(
                timestampMs = sample.timestampMs,
                zoneOffsetSeconds = sample.zoneOffsetSeconds,
                weightKg = sample.weightKg,
                deviceModel = sample.deviceModel,
            )
        }
        if (allowBodyFat && sample.bodyFatPct != null) {
            out += bodyFatRecord(
                timestampMs = sample.timestampMs,
                zoneOffsetSeconds = sample.zoneOffsetSeconds,
                bodyFatPct = sample.bodyFatPct,
                deviceModel = sample.deviceModel,
            )
        }
        if (allowHr && sample.heartRateBpm != null) {
            out += heartRateRecord(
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
        return out
    }

    fun hrvRecord(
        timestampMs: Long,
        zoneOffsetSeconds: Int,
        rmssdMs: Double,
        deviceModel: String?,
    ): Record = HeartRateVariabilityRmssdRecord.Builder(
        watchMetadata("ohealthconnect-hrv", timestampMs, deviceModel),
        Instant.ofEpochMilli(timestampMs),
        rmssdMs,
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)).build()

    fun weightRecord(
        timestampMs: Long,
        zoneOffsetSeconds: Int,
        weightKg: Double,
        deviceModel: String?,
    ): Record = WeightRecord.Builder(
        scaleMetadata("ohealthconnect-weight", timestampMs, deviceModel),
        Instant.ofEpochMilli(timestampMs),
        Mass.fromGrams(weightKg * 1000.0),
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)).build()

    fun bodyFatRecord(
        timestampMs: Long,
        zoneOffsetSeconds: Int,
        bodyFatPct: Double,
        deviceModel: String?,
    ): Record = BodyFatRecord.Builder(
        scaleMetadata("ohealthconnect-bodyfat", timestampMs, deviceModel),
        Instant.ofEpochMilli(timestampMs),
        Percentage.fromValue(bodyFatPct),
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)).build()

    fun heartRateRecord(
        startMs: Long,
        endMs: Long,
        zoneOffsetSeconds: Int,
        samples: List<Pair<Long, Long>>,
        clientRecordId: String,
        clientRecordVersion: Long,
        deviceType: Int,
        deviceModel: String?,
    ): Record {
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(if (endMs > startMs) endMs else startMs + 1000L)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = clientRecordId,
            version = clientRecordVersion,
            deviceType = deviceType,
            manufacturer = null,
            model = deviceModel,
        )
        val hrSamples = samples.map { (ts, bpm) ->
            HeartRateRecord.HeartRateSample(bpm, Instant.ofEpochMilli(ts))
        }
        return HeartRateRecord.Builder(meta, start, end, hrSamples)
            .setStartZoneOffset(offset)
            .setEndZoneOffset(offset)
            .build()
    }

    fun spo2Record(
        timestampMs: Long,
        zoneOffsetSeconds: Int,
        spo2Pct: Double,
        deviceModel: String?,
    ): Record = OxygenSaturationRecord.Builder(
        watchMetadata("ohealthconnect-spo2", timestampMs, deviceModel),
        Instant.ofEpochMilli(timestampMs),
        Percentage.fromValue(spo2Pct),
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)).build()

    fun distanceRecord(
        startMs: Long,
        endMs: Long,
        zoneOffsetSeconds: Int,
        meters: Double,
        clientRecordId: String,
    ): Record {
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(if (endMs > startMs) endMs else startMs + 60_000L)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = clientRecordId,
            version = end.toEpochMilli(),
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = null,
        )
        return DistanceRecord.Builder(meta, start, end, Length.fromMeters(meters))
            .setStartZoneOffset(offset)
            .setEndZoneOffset(offset)
            .build()
    }

    fun leanBodyMassRecord(sample: ExtractedScaleSample): Record = LeanBodyMassRecord.Builder(
        scaleMetadata("ohealthconnect-lbm", sample.timestampMs, sample.deviceModel),
        Instant.ofEpochMilli(sample.timestampMs),
        Mass.fromGrams(requireNotNull(sample.leanBodyMassKg) * 1000.0),
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)).build()

    fun boneMassRecord(sample: ExtractedScaleSample): Record = BoneMassRecord.Builder(
        scaleMetadata("ohealthconnect-bone", sample.timestampMs, sample.deviceModel),
        Instant.ofEpochMilli(sample.timestampMs),
        Mass.fromGrams(requireNotNull(sample.boneMassKg) * 1000.0),
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)).build()

    fun bodyWaterMassRecord(sample: ExtractedScaleSample): Record = BodyWaterMassRecord.Builder(
        scaleMetadata("ohealthconnect-water", sample.timestampMs, sample.deviceModel),
        Instant.ofEpochMilli(sample.timestampMs),
        Mass.fromGrams(requireNotNull(sample.bodyWaterMassKg) * 1000.0),
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)).build()

    internal data class DeleteBatchResult(
        val succeededIds: Set<String>,
        val invalidDroppedIds: Set<String> = emptySet(),
        val terminalError: InsertErrorKind = InsertErrorKind.NONE,
    )

    internal fun deleteIdsWithStrategy(
        clientRecordIds: Collection<String>,
        batchSize: Int = BATCH_SIZE,
        deleteBatch: (List<String>) -> InsertErrorKind,
    ): Set<String> =
        deleteIdsWithStrategyDetailed(clientRecordIds, batchSize, deleteBatch).succeededIds

    internal fun deleteIdsWithStrategyDetailed(
        clientRecordIds: Collection<String>,
        batchSize: Int = BATCH_SIZE,
        deleteBatch: (List<String>) -> InsertErrorKind,
    ): DeleteBatchResult {
        val cleanIds = clientRecordIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        if (cleanIds.isEmpty()) return DeleteBatchResult(emptySet())
        val stepSize = batchSize.coerceAtLeast(1)
        val succeededIds = LinkedHashSet<String>()
        val invalidDroppedIds = LinkedHashSet<String>()
        var terminalError = InsertErrorKind.NONE

        fun processRange(lo: Int, hi: Int): Boolean {
            if (lo >= hi) return true
            return when (val kind = deleteBatch(cleanIds.subList(lo, hi))) {
                InsertErrorKind.NONE -> {
                    for (idx in lo until hi) succeededIds += cleanIds[idx]
                    true
                }
                InsertErrorKind.INVALID_ARGUMENT -> {
                    if (hi - lo == 1) {
                        invalidDroppedIds += cleanIds[lo]
                        BridgeLog.e("HC dropped single invalid delete id=${cleanIds[lo]}")
                        true
                    } else {
                        val mid = lo + (hi - lo) / 2
                        processRange(lo, mid) && processRange(mid, hi)
                    }
                }
                InsertErrorKind.RATE_LIMITED,
                InsertErrorKind.SECURITY,
                InsertErrorKind.UNSUPPORTED,
                InsertErrorKind.TIMEOUT -> {
                    if (terminalError == InsertErrorKind.NONE) terminalError = kind
                    false
                }
                InsertErrorKind.TRANSIENT -> {
                    if (terminalError == InsertErrorKind.NONE) terminalError = kind
                    true
                }
            }
        }

        for (start in cleanIds.indices step stepSize) {
            val end = minOf(start + stepSize, cleanIds.size)
            if (!processRange(start, end)) {
                break
            }
        }
        return DeleteBatchResult(
            succeededIds = succeededIds,
            invalidDroppedIds = invalidDroppedIds,
            terminalError = terminalError,
        )
    }

    fun deleteRecordsByClientIds(
        context: Context,
        recordClass: Class<out Record>,
        clientRecordIds: Collection<String>,
        batchSize: Int = BATCH_SIZE,
    ): Set<String> =
        deleteRecordsByClientIdsDetailed(context, recordClass, clientRecordIds, batchSize).succeededIds

    fun deleteRecordsByClientIdsDetailed(
        context: Context,
        recordClass: Class<out Record>,
        clientRecordIds: Collection<String>,
        batchSize: Int = BATCH_SIZE,
    ): DeleteBatchResult {
        val manager = context.getSystemService(HealthConnectManager::class.java)
            ?: return DeleteBatchResult(emptySet(), terminalError = InsertErrorKind.UNSUPPORTED)
        return deleteIdsWithStrategyDetailed(clientRecordIds, batchSize) { batchIds ->
            val filters = batchIds.map { id -> RecordIdFilter.fromClientRecordId(recordClass, id) }
            val latch = CountDownLatch(1)
            val batchOk = AtomicBoolean(false)
            var errorKind = InsertErrorKind.TRANSIENT
            runCatching {
                manager.deleteRecords(
                    filters,
                    directExecutor,
                    object : OutcomeReceiver<Void, HealthConnectException> {
                        override fun onResult(result: Void?) {
                            batchOk.set(true)
                            latch.countDown()
                        }

                        override fun onError(error: HealthConnectException) {
                            BridgeLog.e(
                                "HC deleteRecords(${recordClass.simpleName}) failed: code=${error.errorCode}",
                            )
                            errorKind = classifyErrorCode(error.errorCode)
                            latch.countDown()
                        }
                    },
                )
            }.onFailure { err ->
                BridgeLog.e("HC deleteRecords(${recordClass.simpleName}) threw: ${err.javaClass.simpleName}")
                errorKind = when (err) {
                    is IllegalArgumentException -> InsertErrorKind.INVALID_ARGUMENT
                    is SecurityException -> InsertErrorKind.SECURITY
                    is UnsupportedOperationException -> InsertErrorKind.UNSUPPORTED
                    else -> InsertErrorKind.TRANSIENT
                }
                latch.countDown()
            }
            val timedOut = !latch.await(15, TimeUnit.SECONDS)
            if (timedOut) {
                BridgeLog.e("HC deleteRecords(${recordClass.simpleName}) timed out")
                InsertErrorKind.TIMEOUT
            } else if (batchOk.get()) {
                InsertErrorKind.NONE
            } else {
                errorKind
            }
        }
    }

    fun basalMetabolicRateRecord(sample: ExtractedScaleSample): Record = BasalMetabolicRateRecord.Builder(
        scaleMetadata("ohealthconnect-bmr", sample.timestampMs, sample.deviceModel),
        Instant.ofEpochMilli(sample.timestampMs),
        Power.fromWatts(ScaleBodyCompositionExtractor.kcalPerDayToWatts(requireNotNull(sample.bmrKcalPerDay))),
    ).setZoneOffset(ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)).build()

    fun sleepSessionRecord(
        session: HealthConnectSleepBuilder.BuiltSleepSession,
        startZoneOffsetSeconds: Int,
        endZoneOffsetSeconds: Int = startZoneOffsetSeconds,
    ): Record {
        val start = Instant.ofEpochMilli(session.startMs)
        val end = Instant.ofEpochMilli(session.endMs)
        val startOffset = ZoneOffset.ofTotalSeconds(startZoneOffsetSeconds)
        val endOffset = ZoneOffset.ofTotalSeconds(endZoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = session.clientRecordId,
            version = session.version,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = null,
        )
        val builder = SleepSessionRecord.Builder(meta, start, end)
            .setStartZoneOffset(startOffset)
            .setEndZoneOffset(endOffset)
        if (session.stages.isNotEmpty()) {
            builder.setStages(
                session.stages.map { stage ->
                    SleepSessionRecord.Stage(
                        Instant.ofEpochMilli(stage.startMs),
                        Instant.ofEpochMilli(stage.endMs),
                        stage.platformStageType,
                    )
                },
            )
        }
        return builder.build()
    }

    fun stepsRecord(
        startMs: Long,
        endMs: Long,
        zoneOffsetSeconds: Int,
        steps: Long,
        clientRecordId: String,
        version: Long,
    ): Record {
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(if (endMs > startMs) endMs else startMs + 60_000L)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = clientRecordId,
            version = version,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = null,
        )
        return StepsRecord.Builder(meta, start, end, steps)
            .setStartZoneOffset(offset)
            .setEndZoneOffset(offset)
            .build()
    }

    fun totalCaloriesBurnedRecord(
        startMs: Long,
        endMs: Long,
        zoneOffsetSeconds: Int,
        caloriesSmallCal: Double,
        clientRecordId: String,
        version: Long,
    ): Record {
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(if (endMs > startMs) endMs else startMs + 60_000L)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = clientRecordId,
            version = version,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = null,
        )
        return TotalCaloriesBurnedRecord.Builder(meta, start, end, Energy.fromCalories(caloriesSmallCal))
            .setStartZoneOffset(offset)
            .setEndZoneOffset(offset)
            .build()
    }

    fun activeCaloriesBurnedRecord(entry: ActiveCalorieEntry): Record {
        val start = Instant.ofEpochMilli(entry.startMs)
        val end = Instant.ofEpochMilli(if (entry.endMs > entry.startMs) entry.endMs else entry.startMs + 60_000L)
        val offset = ZoneOffset.ofTotalSeconds(entry.zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = entry.clientRecordId,
            version = entry.version,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = null,
        )
        return ActiveCaloriesBurnedRecord.Builder(meta, start, end, Energy.fromCalories(entry.caloriesCal.toDouble()))
            .setStartZoneOffset(offset)
            .setEndZoneOffset(offset)
            .build()
    }

    private fun watchMetadata(prefix: String, timestampMs: Long, model: String?): Metadata = metadata(
        clientRecordId = "$prefix-$timestampMs",
        version = timestampMs,
        deviceType = Device.DEVICE_TYPE_WATCH,
        manufacturer = "OPPO",
        model = model,
    )

    private fun scaleMetadata(prefix: String, timestampMs: Long, model: String?): Metadata = metadata(
        clientRecordId = "$prefix-$timestampMs",
        version = timestampMs,
        deviceType = Device.DEVICE_TYPE_SCALE,
        manufacturer = null,
        model = model,
    )

    fun metadata(
        clientRecordId: String,
        version: Long,
        deviceType: Int,
        manufacturer: String?,
        model: String?,
    ): Metadata {
        val deviceBuilder = Device.Builder().setType(deviceType)
        manufacturer?.trim()?.takeIf { it.isNotEmpty() }?.let { deviceBuilder.setManufacturer(it) }
        model?.trim()?.takeIf { it.isNotEmpty() }?.let { deviceBuilder.setModel(it) }
        return Metadata.Builder()
            .setClientRecordId(clientRecordId)
            .setClientRecordVersion(version)
            .setRecordingMethod(Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED)
            .setDevice(deviceBuilder.build())
            .build()
    }
}
