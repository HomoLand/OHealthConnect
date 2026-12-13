package io.github.homoland.ohealthconnect.device.xiaomi

import io.github.homoland.ohealthconnect.device.EightElectrodeMetrics
import io.github.homoland.ohealthconnect.device.MeasurementRecord
import io.github.homoland.ohealthconnect.device.SegmentMetrics
import io.github.homoland.ohealthconnect.device.UserProfile
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

internal object EcoProtoCodec {
    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_BYTES = 2
    private const val WIRE_FIXED32 = 5

    class EcoPacket(
        val type: Int,
        val id: Int,
        val resultCode: Int,
        val authBytes: ByteArray?,
        val scaleBytes: ByteArray?,
    )

    sealed class AppVerifyResponse {
        class Success(val randomDevice: ByteArray, val deviceSign: ByteArray) : AppVerifyResponse()
        class Failure(val errorCode: Int) : AppVerifyResponse()
    }

    class LiveWeighEvent(
        val weightKg: Double,
        val unit: Int,
        val locked: Boolean,
        val matchNum: Int,
    )

    class BodyCompositionEvent(
        val weightKg: Double,
        val unit: Int,
        val conflictFlag: Int,
        val heartRateBpm: Int?,
        val impedances12: IntArray?,
        val onScaleMetrics: EightElectrodeMetrics?,
    )

    class HistoryEvent(
        val timestampEpochSeconds: Long,
        val weightKg: Double,
        val heartRateBpm: Int?,
        val impedances12: IntArray?,
        val onScaleMetrics: EightElectrodeMetrics?,
    )

    // --- Encoders ---

    fun encodeShareAppVerify(userId: String, isOwner: Boolean): ByteArray {
        val rd0 = proto {
            writeString(1, userId)
            writeBool(2, isOwner)
        }
        val wa0 = proto { writeBytes(43, rd0) }
        return encodeTopPacket(type = 1, id = 35) { writeBytes(3, wa0) }
    }

    fun encodeAppVerify(randomApp: ByteArray): ByteArray {
        val cb0 = proto { writeBytes(1, randomApp) }
        val wa0 = proto { writeBytes(30, cb0) }
        return encodeTopPacket(type = 1, id = 26) { writeBytes(3, wa0) }
    }

    fun encodeCompanionDevice(sdkInt: Int, model: String): ByteArray = proto {
        writeInt32(1, 0)
        writeFloat(2, sdkInt.toFloat())
        writeString(3, model)
    }

    fun encodeAppConfirm(signApp: ByteArray, encryptedCompanionDevice: ByteArray): ByteArray {
        val za0 = proto {
            writeBytes(1, signApp)
            writeBytes(2, encryptedCompanionDevice)
        }
        val wa0 = proto { writeBytes(32, za0) }
        return encodeTopPacket(type = 1, id = 27) { writeBytes(3, wa0) }
    }

    fun encodeScalePacket(id: Int, gt8Payload: ByteArray = ByteArray(0)): ByteArray =
        encodeTopPacket(type = 32, id = id) {
            if (gt8Payload.isNotEmpty()) writeBytes(30, gt8Payload)
        }

    fun encodeGetHistoryData(userId: String): ByteArray {
        val miId = userId.trim().toLongOrNull() ?: 0L
        val tt8 = proto { writeUInt64(1, miId) }
        val ut8 = proto { writeUInt64(1, 0L) }
        val emptyMsg = ByteArray(0)
        val lt8 = proto {
            writeBytes(1, tt8)
            writeBytes(2, ut8)
            writeBytes(6, emptyMsg)
            writeBytes(7, emptyMsg)
            writeBytes(8, emptyMsg)
        }
        val gt8 = proto { writeBytes(10, lt8) }
        return encodeScalePacket(id = 10, gt8Payload = gt8)
    }

    fun encodeUpdateMainUser(
        userId: String,
        isOwner: Boolean,
        profile: UserProfile,
        weightKg: Double = profile.targetKg,
    ): ByteArray {
        val miId = userId.trim().toLongOrNull() ?: 0L
        val tt8 = proto { writeUInt64(1, miId) }
        val ut8 = proto { writeUInt64(1, 0L) }
        val userType = if (isOwner) 0 else 2
        val sex = if (profile.male) 1 else 0
        val age = profile.age.coerceIn(1, 120)
        val heightCm = profile.heightCm.roundToInt().coerceIn(50, 250)
        val weightTenths = (weightKg * 10.0).roundToInt().coerceIn(10, 3000)
        val pt8 = proto {
            writeBytes(1, tt8)
            writeBytes(2, ut8)
            writeInt32(3, userType)
            writeInt32(4, sex)
            writeInt32(5, age)
            writeInt32(6, heightCm)
            writeInt32(7, weightTenths)
        }
        val gt8 = proto { writeBytes(1, pt8) }
        return encodeScalePacket(id = 0, gt8Payload = gt8)
    }

    private inline fun encodeTopPacket(type: Int, id: Int, crossinline extra: ProtoWriter.() -> Unit): ByteArray =
        proto {
            writeInt32(1, type)
            writeInt32(2, id)
            extra()
        }

    // --- Decoders ---

    fun decodePacket(bytes: ByteArray): EcoPacket {
        var type = 0
        var id = 0
        var resultCode = 0
        var authBytes: ByteArray? = null
        var scaleBytes: ByteArray? = null
        forEachField(bytes) { field, wire, reader ->
            when {
                field == 1 && wire == WIRE_VARINT -> type = reader.readVarint32()
                field == 2 && wire == WIRE_VARINT -> id = reader.readVarint32()
                field == 4 && wire == WIRE_VARINT -> resultCode = reader.readVarint32()
                field == 3 && wire == WIRE_BYTES -> authBytes = reader.readBytes()
                field == 30 && wire == WIRE_BYTES -> scaleBytes = reader.readBytes()
                else -> reader.skip(wire)
            }
        }
        return EcoPacket(type, id, resultCode, authBytes, scaleBytes)
    }

    fun decodeAppVerifyResponse(authBytes: ByteArray?): AppVerifyResponse? {
        if (authBytes == null) return null
        var errorCode: Int? = null
        var ib0Bytes: ByteArray? = null
        forEachField(authBytes) { field, wire, reader ->
            when {
                field == 3 && wire == WIRE_VARINT -> errorCode = reader.readVarint32()
                field == 31 && wire == WIRE_BYTES -> ib0Bytes = reader.readBytes()
                else -> reader.skip(wire)
            }
        }
        errorCode?.let { return AppVerifyResponse.Failure(it) }
        val ib0 = ib0Bytes ?: return null
        var randomDevice: ByteArray? = null
        var deviceSign: ByteArray? = null
        forEachField(ib0) { field, wire, reader ->
            when {
                field == 1 && wire == WIRE_BYTES -> randomDevice = reader.readBytes()
                field == 2 && wire == WIRE_BYTES -> deviceSign = reader.readBytes()
                else -> reader.skip(wire)
            }
        }
        val dev = randomDevice ?: return null
        val sign = deviceSign ?: return null
        return AppVerifyResponse.Success(dev, sign)
    }

    fun decodeAppConfirmResponse(authBytes: ByteArray?): Boolean {
        if (authBytes == null) return false
        var fb0Bytes: ByteArray? = null
        forEachField(authBytes) { field, wire, reader ->
            if (field == 33 && wire == WIRE_BYTES) fb0Bytes = reader.readBytes()
            else reader.skip(wire)
        }
        val fb0 = fb0Bytes ?: return false
        var confirmed = false
        forEachField(fb0) { field, wire, reader ->
            if (field == 1 && wire == WIRE_VARINT) confirmed = reader.readVarint64() != 0L
            else reader.skip(wire)
        }
        return confirmed
    }

    fun decodeLiveWeighEvent(scaleBytes: ByteArray?): LiveWeighEvent? {
        if (scaleBytes == null) return null
        var ft8Bytes: ByteArray? = null
        forEachField(scaleBytes) { field, wire, reader ->
            if (field == 13 && wire == WIRE_BYTES) ft8Bytes = reader.readBytes()
            else reader.skip(wire)
        }
        val ft8 = ft8Bytes ?: return null
        var rawWeight = 0
        var unit = 1
        var lockFlag = 0
        var matchNum = 0
        forEachField(ft8) { field, wire, reader ->
            when {
                field == 1 && wire == WIRE_VARINT -> rawWeight = reader.readVarint32()
                field == 2 && wire == WIRE_VARINT -> unit = reader.readVarint32()
                field == 3 && wire == WIRE_VARINT -> lockFlag = reader.readVarint32()
                field == 4 && wire == WIRE_VARINT -> matchNum = reader.readVarint32()
                else -> reader.skip(wire)
            }
        }
        val weightKg = convertUnitTenthsToKg(rawWeight, unit)
        return LiveWeighEvent(weightKg, unit, lockFlag == 1, matchNum)
    }

    fun decodeBodyCompositionEvent(scaleBytes: ByteArray?): BodyCompositionEvent? {
        if (scaleBytes == null) return null
        var bt8Bytes: ByteArray? = null
        forEachField(scaleBytes) { field, wire, reader ->
            if (field == 12 && wire == WIRE_BYTES) bt8Bytes = reader.readBytes()
            else reader.skip(wire)
        }
        val bt8 = bt8Bytes ?: return null
        var conflictFlag = 0
        var rawWeight = 0
        var unit = 1
        var lfBytes: ByteArray? = null
        var hfBytes: ByteArray? = null
        var vt8Bytes: ByteArray? = null
        var heartRate = 0
        forEachField(bt8) { field, wire, reader ->
            when {
                field == 3 && wire == WIRE_VARINT -> conflictFlag = reader.readVarint32()
                field == 4 && wire == WIRE_VARINT -> rawWeight = reader.readVarint32()
                field == 5 && wire == WIRE_VARINT -> unit = reader.readVarint32()
                field == 6 && wire == WIRE_BYTES -> lfBytes = reader.readBytes()
                field == 7 && wire == WIRE_BYTES -> hfBytes = reader.readBytes()
                field == 8 && wire == WIRE_BYTES -> vt8Bytes = reader.readBytes()
                field == 9 && wire == WIRE_VARINT -> heartRate = reader.readVarint32()
                else -> reader.skip(wire)
            }
        }
        if (rawWeight <= 0) return null
        // ScaleUtil.saveData and WeightActivity divide bt8.f (weight in 0.1kg) by 10 directly.
        val weightKg = round1(rawWeight / 10.0)
        val lf = lfBytes?.let(::decodeCt8)
        val hf = hfBytes?.let(::decodeCt8)
        val impedances12 = if (lf != null && hf != null && lf.all { it > 0 } && hf.all { it > 0 }) {
            lf + hf
        } else {
            null
        }
        val onScaleMetrics = vt8Bytes?.let { decodeVt8(it, weightKg) }
        return BodyCompositionEvent(
            weightKg = weightKg,
            unit = unit,
            conflictFlag = conflictFlag,
            heartRateBpm = heartRate.takeIf { it in 30..240 },
            impedances12 = impedances12,
            onScaleMetrics = onScaleMetrics,
        )
    }

    fun decodeHistoryRecord(scaleBytes: ByteArray?): MeasurementRecord? {
        val event = decodeHistoryEvent(scaleBytes) ?: return null
        return MeasurementRecord(
            timestampEpochSeconds = event.timestampEpochSeconds,
            weightKg = event.weightKg,
            resistanceOhm = null,
            heartRateBpm = event.heartRateBpm,
            eightElectrode = event.onScaleMetrics,
        )
    }

    fun decodeHistoryEvent(scaleBytes: ByteArray?): HistoryEvent? {
        if (scaleBytes == null) return null
        var lt8Bytes: ByteArray? = null
        forEachField(scaleBytes) { field, wire, reader ->
            if (field == 10 && wire == WIRE_BYTES) lt8Bytes = reader.readBytes()
            else reader.skip(wire)
        }
        val lt8 = lt8Bytes ?: return null
        var rawWeight = 0
        var timestampSec = 0L
        var lfBytes: ByteArray? = null
        var hfBytes: ByteArray? = null
        var vt8Bytes: ByteArray? = null
        var heartRate = 0
        forEachField(lt8) { field, wire, reader ->
            when {
                field == 4 && wire == WIRE_VARINT -> rawWeight = reader.readVarint32()
                field == 5 && wire == WIRE_VARINT -> timestampSec = reader.readVarint64()
                field == 6 && wire == WIRE_BYTES -> lfBytes = reader.readBytes()
                field == 7 && wire == WIRE_BYTES -> hfBytes = reader.readBytes()
                field == 8 && wire == WIRE_BYTES -> vt8Bytes = reader.readBytes()
                field == 10 && wire == WIRE_VARINT -> heartRate = reader.readVarint32()
                else -> reader.skip(wire)
            }
        }
        if (rawWeight <= 0 || timestampSec <= 0L) return null
        val weightKg = round1(rawWeight / 10.0)
        val lf = lfBytes?.let(::decodeCt8)
        val hf = hfBytes?.let(::decodeCt8)
        val impedances12 = if (lf != null && hf != null && lf.all { it > 0 } && hf.all { it > 0 }) {
            lf + hf
        } else {
            null
        }
        return HistoryEvent(
            timestampEpochSeconds = timestampSec,
            weightKg = weightKg,
            heartRateBpm = heartRate.takeIf { it in 30..240 },
            impedances12 = impedances12,
            onScaleMetrics = vt8Bytes?.let { decodeVt8(it, weightKg) },
        )
    }

    private fun decodeCt8(bytes: ByteArray): IntArray {
        val values = IntArray(6)
        forEachField(bytes) { field, wire, reader ->
            if (field in 1..6 && wire == WIRE_VARINT) values[field - 1] = reader.readVarint32()
            else reader.skip(wire)
        }
        return values
    }

    internal fun decodeVt8(bytes: ByteArray, weightKg: Double): EightElectrodeMetrics? {
        val fields = HashMap<Int, Int>(32)
        forEachField(bytes) { field, wire, reader ->
            if (wire == WIRE_VARINT) fields[field] = reader.readVarint32()
            else reader.skip(wire)
        }
        val bfpTenths = fields[1] ?: return null
        if (bfpTenths <= 0 || weightKg <= 0.0) return null

        val bfp = bfpTenths / 10.0
        val slm = fields[2]?.takeIf { it > 0 }?.let { it / 10.0 }
        val bwp = fields[3]?.takeIf { it > 0 }?.let { it / 10.0 }
        val bmc = fields[4]?.takeIf { it > 0 }?.let { it / 10.0 }
        val pmKg = fields[5]?.takeIf { it > 0 }?.let { it / 10.0 }
        val bmr = fields[6]?.takeIf { it > 0 }
        val bwm = fields[7]?.takeIf { it > 0 }?.let { it / 10.0 }
        val bfm = fields[8]?.takeIf { it > 0 }?.let { it / 10.0 }
        val ma = fields[9]?.let { it / 10 }?.takeIf { it > 0 }
        val vfr = fields[10]?.let { (it / 10).toDouble() }?.takeIf { it > 0.0 }
        val smi = fields[11]?.takeIf { it > 0 }?.let { it / 10.0 }
        val sbc = fields[12]?.let { (it / 10).toDouble() }?.takeIf { it > 0.0 }
        val bmi = fields[13]?.takeIf { it > 0 }?.let { it / 10.0 }
        val bt = fields[14]?.let { it / 10 }?.takeIf { it > 0 }
        val whrRaw = fields[17]?.takeIf { it > 0 }?.let { it / 10.0 }
        val whr = whrRaw?.let { if (it > 2.0) round2(it / 10.0) else round2(it) }?.takeIf { it in 0.3..2.0 }

        val muscleRate = slm?.let { round1((it / weightKg) * 100.0) }?.takeIf { it in 5.0..95.0 }
        val proteinPct = pmKg?.let { round1((it / weightKg) * 100.0) }?.takeIf { it in 3.0..40.0 }
        val boneRate = bmc?.let { round2((it / weightKg) * 100.0) }?.takeIf { it in 0.5..15.0 }
        val fatFreeMass = bfm?.let { round2(weightKg - it) }?.takeIf { it > 0.0 }

        return EightElectrodeMetrics(
            bmi = bmi,
            bodyFatPercent = bfp,
            fatMassKg = bfm,
            muscleMassKg = slm,
            muscleRate = muscleRate,
            smi = smi,
            waterPercent = bwp,
            waterMassKg = bwm,
            proteinPercent = proteinPct,
            boneMassKg = bmc,
            boneRate = boneRate,
            visceralFat = vfr,
            bmr = bmr,
            metabolicAge = ma,
            bodyScore = sbc,
            waistHipRatio = whr,
            fatFreeMassKg = fatFreeMass,
            bodyType = bt,
            leftArm = segmentFromVt8(fields[19], fields[29], fields[34], fields[44]),
            rightArm = segmentFromVt8(fields[20], fields[30], fields[35], fields[45]),
            leftLeg = segmentFromVt8(fields[21], fields[31], fields[36], fields[46]),
            rightLeg = segmentFromVt8(fields[22], fields[32], fields[37], fields[47]),
            trunk = segmentFromVt8(fields[23], fields[33], fields[38], fields[48]),
        )
    }

    private fun segmentFromVt8(
        muscleTenths: Int?,
        muscleLevelRaw: Int?,
        fatTenths: Int?,
        fatLevelRaw: Int?,
    ): SegmentMetrics {
        val muscleMass = muscleTenths?.takeIf { it > 0 }?.let { it / 10.0 }
        val fatMass = fatTenths?.takeIf { it > 0 }?.let { it / 10.0 }
        val muscleRate = muscleMass?.let {
            val level = (muscleLevelRaw ?: 0).toShort().toInt() / 10
            SegmentLevelMapper.muscleRateFromLevel(level)
        }
        val fatRate = fatMass?.let {
            val level = (fatLevelRaw ?: 0).toShort().toInt() / 10
            SegmentLevelMapper.fatRateFromLevel(level)
        }
        return SegmentMetrics(
            muscleMassKg = muscleMass,
            muscleRate = muscleRate,
            fatMassKg = fatMass,
            fatRate = fatRate,
        )
    }

    internal fun convertUnitTenthsToKg(rawTenths: Int, unit: Int): Double {
        if (rawTenths <= 0) return 0.0
        val value = rawTenths / 10.0
        val kg = when (unit) {
            2 -> value * 0.454
            3 -> value * 0.5
            else -> value
        }
        return round1(kg)
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    // --- Minimal Protobuf Wire Engine ---

    private inline fun proto(block: ProtoWriter.() -> Unit): ByteArray =
        ProtoWriter().apply(block).toByteArray()

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeInt32(field: Int, value: Int) {
            writeTag(field, WIRE_VARINT)
            writeVarint64(value.toLong() and 0xFFFF_FFFFL)
        }

        fun writeUInt64(field: Int, value: Long) {
            writeTag(field, WIRE_VARINT)
            writeVarint64(value)
        }

        fun writeBool(field: Int, value: Boolean) {
            writeTag(field, WIRE_VARINT)
            writeVarint64(if (value) 1L else 0L)
        }

        fun writeFloat(field: Int, value: Float) {
            writeTag(field, WIRE_FIXED32)
            val bits = java.lang.Float.floatToRawIntBits(value)
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bits).array()
            out.write(b)
        }

        fun writeBytes(field: Int, bytes: ByteArray) {
            writeTag(field, WIRE_BYTES)
            writeVarint64(bytes.size.toLong())
            out.write(bytes)
        }

        fun writeString(field: Int, value: String) {
            writeBytes(field, value.toByteArray(Charsets.UTF_8))
        }

        private fun writeTag(field: Int, wireType: Int) {
            writeVarint64(((field shl 3) or wireType).toLong())
        }

        private fun writeVarint64(v: Long) {
            var x = v
            while (true) {
                if ((x and 0x7FL.inv()) == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x.toInt() and 0x7F) or 0x80))
                x = x ushr 7
            }
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private inline fun forEachField(
        bytes: ByteArray,
        consumer: (field: Int, wireType: Int, reader: ProtoReader) -> Unit,
    ) {
        val reader = ProtoReader(bytes)
        while (reader.hasRemaining()) {
            val tag = reader.readVarint32()
            if (tag == 0) break
            val field = tag ushr 3
            val wireType = tag and 7
            consumer(field, wireType, reader)
        }
    }

    private class ProtoReader(private val data: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < data.size

        fun readVarint32(): Int = readVarint64().toInt()

        fun readVarint64(): Long {
            var result = 0L
            var shift = 0
            while (pos < data.size && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }

        fun readBytes(): ByteArray {
            val rawLen = readVarint32()
            val avail = (data.size - pos).coerceAtLeast(0)
            val len = rawLen.coerceIn(0, avail)
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun skip(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint64()
                WIRE_FIXED64 -> pos += minOf(8, (data.size - pos).coerceAtLeast(0))
                WIRE_BYTES -> {
                    val rawLen = readVarint32()
                    val rem = (data.size - pos).coerceAtLeast(0)
                    pos += rawLen.coerceIn(0, rem)
                }
                WIRE_FIXED32 -> pos += minOf(4, (data.size - pos).coerceAtLeast(0))
                else -> pos = data.size
            }
        }
    }
}
