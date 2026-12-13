package io.github.homoland.ohealthconnect.healthconnect

import android.content.Context
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.RecordIdFilter
import android.health.connect.datatypes.Device
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.SkinTemperatureRecord
import android.health.connect.datatypes.units.Temperature
import android.health.connect.datatypes.units.TemperatureDelta
import android.os.OutcomeReceiver
import io.github.homoland.ohealthconnect.BridgeLog
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object PlatformSkinTempApi35 {
    private const val DELETE_BATCH_SIZE = 100
    private val directExecutor = Executor { it.run() }

    fun skinTemperatureRecord(session: WristTempSession): Record {
        val start = Instant.ofEpochMilli(session.startTimeMs)
        val effectiveEndMs = maxOf(session.endTimeMs, session.startTimeMs + 1000L)
        val end = Instant.ofEpochMilli(effectiveEndMs)
        val offset = ZoneOffset.ofTotalSeconds(session.zoneOffsetSeconds)
        val baselineC = session.baselineCelsius.coerceIn(0.0, 100.0)
        val meta = PlatformHealthConnectApi34.metadata(
            clientRecordId = "ohealthconnect-skintemp-${session.startTimeMs}",
            version = effectiveEndMs,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = session.deviceModel ?: "OPPO Watch",
        )
        val deltas = session.deltas
            .filter { it.deltaCelsius.isFinite() }
            .map { d ->
                val clampedTs = d.timestampMs.coerceIn(session.startTimeMs, effectiveEndMs - 1L)
                clampedTs to d.deltaCelsius.coerceIn(-30.0, 30.0)
            }
            .sortedBy { it.first }
            .distinctBy { it.first }
            .map { (ts, deltaC) ->
                SkinTemperatureRecord.Delta(
                    TemperatureDelta.fromCelsius(deltaC),
                    Instant.ofEpochMilli(ts),
                )
            }
        require(deltas.isNotEmpty()) { "SkinTemperatureRecord requires at least one valid delta" }
        return SkinTemperatureRecord.Builder(meta, start, end)
            .setStartZoneOffset(offset)
            .setEndZoneOffset(offset)
            .setBaseline(Temperature.fromCelsius(baselineC))
            .setMeasurementLocation(SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST)
            .setDeltas(deltas)
            .build()
    }

    fun deleteSkinTempRecordsByClientIds(context: Context, clientRecordIds: List<String>): Boolean {
        val cleanIds = clientRecordIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        if (cleanIds.isEmpty()) return true
        val manager = context.getSystemService(HealthConnectManager::class.java) ?: return false
        var start = 0
        while (start < cleanIds.size) {
            val end = minOf(start + DELETE_BATCH_SIZE, cleanIds.size)
            val filters = cleanIds.subList(start, end).map { id ->
                RecordIdFilter.fromClientRecordId(SkinTemperatureRecord::class.java, id)
            }
            val latch = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            runCatching {
                manager.deleteRecords(
                    filters,
                    directExecutor,
                    object : OutcomeReceiver<Void, HealthConnectException> {
                        override fun onResult(result: Void?) {
                            ok.set(true)
                            latch.countDown()
                        }

                        override fun onError(error: HealthConnectException) {
                            BridgeLog.e("HC deleteRecords(SkinTemp) failed: code=${error.errorCode} type=${error.javaClass.simpleName}")
                            latch.countDown()
                        }
                    },
                )
            }.onFailure {
                BridgeLog.e("HC deleteRecords(SkinTemp) threw: ${it.javaClass.simpleName}")
                latch.countDown()
            }
            val timedOut = !latch.await(15, TimeUnit.SECONDS)
            if (timedOut || !ok.get()) {
                return false
            }
            start = end
        }
        return true
    }
}
