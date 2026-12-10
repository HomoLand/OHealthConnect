package io.github.homoland.ohealthconnect.healthconnect

import android.content.Context
import android.content.pm.PackageManager
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.InsertRecordsResponse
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
import android.health.connect.datatypes.WeightRecord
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

internal object PlatformHealthConnectApi34 {
    const val PERM_WEIGHT = "android.permission.health.WRITE_WEIGHT"
    const val PERM_BODY_FAT = "android.permission.health.WRITE_BODY_FAT"
    const val PERM_HRV = "android.permission.health.WRITE_HEART_RATE_VARIABILITY"
    const val PERM_HEART_RATE = "android.permission.health.WRITE_HEART_RATE"
    const val PERM_SPO2 = "android.permission.health.WRITE_OXYGEN_SATURATION"
    const val PERM_DISTANCE = "android.permission.health.WRITE_DISTANCE"

    const val PERM_LEAN_BODY_MASS = "android.permission.health.WRITE_LEAN_BODY_MASS"
    const val PERM_BONE_MASS = "android.permission.health.WRITE_BONE_MASS"
    const val PERM_BODY_WATER_MASS = "android.permission.health.WRITE_BODY_WATER_MASS"
    const val PERM_BMR = "android.permission.health.WRITE_BASAL_METABOLIC_RATE"
    const val PERM_SKIN_TEMP = "android.permission.health.WRITE_SKIN_TEMPERATURE"

    internal data class InsertBatchResult(
        val insertedCount: Int,
        val allSucceeded: Boolean,
    )

    private const val BATCH_SIZE = 500
    private val directExecutor = Executor { it.run() }

    fun hasPermission(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun insertRecords(context: Context, records: List<Record>, batchSize: Int = BATCH_SIZE): Boolean =
        insertRecordsDetailed(context, records, batchSize).allSucceeded

    fun insertRecordsDetailed(
        context: Context,
        records: List<Record>,
        batchSize: Int = BATCH_SIZE,
    ): InsertBatchResult {
        if (records.isEmpty()) return InsertBatchResult(insertedCount = 0, allSucceeded = true)
        val manager = context.getSystemService(HealthConnectManager::class.java)
            ?: return InsertBatchResult(insertedCount = 0, allSucceeded = false)
        val stepSize = batchSize.coerceAtLeast(1)
        var allOk = true
        var insertedCount = 0
        var start = 0
        while (start < records.size) {
            val end = minOf(start + stepSize, records.size)
            val batch = records.subList(start, end)
            val latch = CountDownLatch(1)
            var batchOk = false
            runCatching {
                manager.insertRecords(
                    batch,
                    directExecutor,
                    object : OutcomeReceiver<InsertRecordsResponse, HealthConnectException> {
                        override fun onResult(result: InsertRecordsResponse) {
                            batchOk = true
                            latch.countDown()
                        }

                        override fun onError(error: HealthConnectException) {
                            BridgeLog.e("HC insertRecords failed: code=${error.errorCode} type=${error.javaClass.simpleName}")
                            latch.countDown()
                        }
                    },
                )
            }.onFailure {
                BridgeLog.e("HC insertRecords threw: ${it.javaClass.simpleName}")
                latch.countDown()
            }
            if (!latch.await(15, TimeUnit.SECONDS)) {
                BridgeLog.e("HC insertRecords timed out")
                batchOk = false
            }
            if (batchOk) {
                insertedCount += batch.size
            } else {
                allOk = false
            }
            start = end
        }
        return InsertBatchResult(insertedCount = insertedCount, allSucceeded = allOk)
    }

    fun hrvRecord(
        timestampMs: Long,
        zoneOffsetSeconds: Int,
        rmssdMs: Double,
        deviceModel: String?,
    ): Record {
        val time = Instant.ofEpochMilli(timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = "ohealthconnect-hrv-$timestampMs",
            version = timestampMs,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = deviceModel,
        )
        return HeartRateVariabilityRmssdRecord.Builder(meta, time, rmssdMs)
            .setZoneOffset(offset)
            .build()
    }

    fun weightRecord(
        timestampMs: Long,
        zoneOffsetSeconds: Int,
        weightKg: Double,
        deviceModel: String?,
    ): Record {
        val time = Instant.ofEpochMilli(timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = "ohealthconnect-weight-$timestampMs",
            version = timestampMs,
            deviceType = Device.DEVICE_TYPE_SCALE,
            manufacturer = null,
            model = deviceModel,
        )
        return WeightRecord.Builder(meta, time, Mass.fromGrams(weightKg * 1000.0))
            .setZoneOffset(offset)
            .build()
    }

    fun bodyFatRecord(
        timestampMs: Long,
        zoneOffsetSeconds: Int,
        bodyFatPct: Double,
        deviceModel: String?,
    ): Record {
        val time = Instant.ofEpochMilli(timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = "ohealthconnect-bodyfat-$timestampMs",
            version = timestampMs,
            deviceType = Device.DEVICE_TYPE_SCALE,
            manufacturer = null,
            model = deviceModel,
        )
        return BodyFatRecord.Builder(meta, time, Percentage.fromValue(bodyFatPct))
            .setZoneOffset(offset)
            .build()
    }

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
    ): Record {
        val time = Instant.ofEpochMilli(timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = "ohealthconnect-spo2-$timestampMs",
            version = timestampMs,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = deviceModel,
        )
        return OxygenSaturationRecord.Builder(meta, time, Percentage.fromValue(spo2Pct))
            .setZoneOffset(offset)
            .build()
    }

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

    fun leanBodyMassRecord(sample: ExtractedScaleSample): Record {
        val kg = requireNotNull(sample.leanBodyMassKg)
        val time = Instant.ofEpochMilli(sample.timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = "ohealthconnect-lbm-${sample.timestampMs}",
            version = sample.timestampMs,
            deviceType = Device.DEVICE_TYPE_SCALE,
            manufacturer = null,
            model = sample.deviceModel,
        )
        return LeanBodyMassRecord.Builder(meta, time, Mass.fromGrams(kg * 1000.0))
            .setZoneOffset(offset)
            .build()
    }

    fun boneMassRecord(sample: ExtractedScaleSample): Record {
        val kg = requireNotNull(sample.boneMassKg)
        val time = Instant.ofEpochMilli(sample.timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = "ohealthconnect-bone-${sample.timestampMs}",
            version = sample.timestampMs,
            deviceType = Device.DEVICE_TYPE_SCALE,
            manufacturer = null,
            model = sample.deviceModel,
        )
        return BoneMassRecord.Builder(meta, time, Mass.fromGrams(kg * 1000.0))
            .setZoneOffset(offset)
            .build()
    }

    fun bodyWaterMassRecord(sample: ExtractedScaleSample): Record {
        val kg = requireNotNull(sample.bodyWaterMassKg)
        val time = Instant.ofEpochMilli(sample.timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)
        val meta = metadata(
            clientRecordId = "ohealthconnect-water-${sample.timestampMs}",
            version = sample.timestampMs,
            deviceType = Device.DEVICE_TYPE_SCALE,
            manufacturer = null,
            model = sample.deviceModel,
        )
        return BodyWaterMassRecord.Builder(meta, time, Mass.fromGrams(kg * 1000.0))
            .setZoneOffset(offset)
            .build()
    }

    fun basalMetabolicRateRecord(sample: ExtractedScaleSample): Record {
        val kcal = requireNotNull(sample.bmrKcalPerDay)
        val time = Instant.ofEpochMilli(sample.timestampMs)
        val offset = ZoneOffset.ofTotalSeconds(sample.zoneOffsetSeconds)
        val watts = ScaleBodyCompositionExtractor.kcalPerDayToWatts(kcal)
        val meta = metadata(
            clientRecordId = "ohealthconnect-bmr-${sample.timestampMs}",
            version = sample.timestampMs,
            deviceType = Device.DEVICE_TYPE_SCALE,
            manufacturer = null,
            model = sample.deviceModel,
        )
        return BasalMetabolicRateRecord.Builder(meta, time, Power.fromWatts(watts))
            .setZoneOffset(offset)
            .build()
    }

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
