package io.github.homoland.ohealthconnect.healthconnect

import android.health.connect.datatypes.Device
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.SkinTemperatureRecord
import android.health.connect.datatypes.units.Temperature
import android.health.connect.datatypes.units.TemperatureDelta
import java.time.Instant
import java.time.ZoneOffset

internal object PlatformSkinTempApi35 {
    fun skinTemperatureRecord(session: WristTempSession): Record {
        val start = Instant.ofEpochMilli(session.startTimeMs)
        val end = Instant.ofEpochMilli(session.endTimeMs)
        val offset = ZoneOffset.ofTotalSeconds(session.zoneOffsetSeconds)
        val meta = PlatformHealthConnectApi34.metadata(
            clientRecordId = "ohealthconnect-skintemp-${session.startTimeMs}",
            version = session.endTimeMs,
            deviceType = Device.DEVICE_TYPE_WATCH,
            manufacturer = "OPPO",
            model = session.deviceModel ?: "OPPO Watch",
        )
        val deltas = session.deltas.map { d ->
            val clampedTs = d.timestampMs.coerceIn(session.startTimeMs, session.endTimeMs)
            SkinTemperatureRecord.Delta(
                TemperatureDelta.fromCelsius(d.deltaCelsius),
                Instant.ofEpochMilli(clampedTs),
            )
        }
        return SkinTemperatureRecord.Builder(meta, start, end)
            .setStartZoneOffset(offset)
            .setEndZoneOffset(offset)
            .setBaseline(Temperature.fromCelsius(session.baselineCelsius))
            .setMeasurementLocation(SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST)
            .setDeltas(deltas)
            .build()
    }
}
