package io.github.homoland.ohealthconnect.device.xiaomi

import io.github.homoland.ohealthconnect.xiaomi.MiHomeSessionCodec
import org.junit.Assert.*
import org.junit.Test

class XiaomiProtocolTest {
    private val key = ByteArray(16) { it.toByte() }
    private val s800 = MiHomeSessionCodec.hex("4850e25107030a81eee4ec2965c0e50e1501020300133e60")
    @Test fun s800DecryptsIndependentCcmFixtureAndReportsWeightOnly() {
        val frame = MiBeaconProtocol.decode(s800, "AA:BB:CC:DD:EE:FF", key, XiaomiModels.S800)!!
        val record = MiBeaconProtocol.s800(frame.objects.single(), 1000)!!
        assertEquals(72.35, record.weightKg, 0.0001)
        assertNull(record.resistanceOhm); assertNull(record.heartRateBpm)
    }
    @Test fun wrongKeyMacProductAndTamperedTagAreRejected() {
        assertNull(MiBeaconProtocol.decode(s800, "AA:BB:CC:DD:EE:FF", ByteArray(16), XiaomiModels.S800))
        assertNull(MiBeaconProtocol.decode(s800, "AA:BB:CC:DD:EE:00", key, XiaomiModels.S800))
        assertNull(MiBeaconProtocol.decode(s800, "AA:BB:CC:DD:EE:FF", key, XiaomiModels.S400))
        assertNull(MiBeaconProtocol.decode(s800.copyOf().apply { this[lastIndex] = 0 }, "AA:BB:CC:DD:EE:FF", key, XiaomiModels.S800))
        for (n in 0 until 12) assertNull(MiBeaconProtocol.decode(s800.copyOf(n), "AA:BB:CC:DD:EE:FF", key, XiaomiModels.S800))
    }
    private fun part(kg: Double?, resistance: Double?, profile: Int = 1, stamp: Long = 12) = MiBeaconProtocol.S400Part(profile, stamp, kg, resistance, 80)
    @Test fun s400UsesWeightBearing50KhzBandForIcomonAndRetains250KhzSeparately() {
        val flow = S400MeasurementFlow()
        assertNull(flow.receive(part(72.3, 612.0), 100, 1000))
        val record = flow.receive(part(null, 455.0), 300, 1000)!!
        assertEquals(612, record.resistanceOhm)
        assertEquals(455.0, record.resistance250KhzOhm!!, 0.0)
        assertEquals(80, record.heartRateBpm)
        assertNull(flow.poll(7000, 1000))
    }
    @Test fun missingBandAndNextMeasurementNeverReuseEarlierMetrics() {
        val flow = S400MeasurementFlow()
        flow.receive(part(70.0, 600.0), 100, 1000)
        val timedOut = flow.poll(6000, 1000)!!
        assertEquals(600, timedOut.resistanceOhm); assertNull(timedOut.resistance250KhzOhm)
        assertNull(flow.receive(part(null, 450.0), 6100, 1000))
        val weightOnly = flow.receive(part(71.0, null), 7000, 1001)!!
        assertNull(weightOnly.resistanceOhm); assertNull(weightOnly.resistance250KhzOhm)
    }
    @Test fun crossProfileAndCrossWeighInPartialPacketsDoNotMerge() {
        val flow = S400MeasurementFlow()
        flow.receive(part(70.0, 600.0), 100, 1000)
        assertNull(flow.receive(part(null, 450.0, profile = 2), 200, 1000))
        flow.receive(part(70.0, 600.0), 300, 1000)
        assertNull(flow.receive(part(null, 450.0, stamp = 13), 400, 1000))
    }
    @Test fun legacyUnitsImpedanceAndHistoryFragments() {
        // Stable 2026-10-09 12:30:00, 70 kg, 500 ohm, v2.
        val bytes = MiHomeSessionCodec.hex("0022ea070a090c1e00f401b036")
        val reading = MiScaleProtocol.parse(bytes, true, 0)!!
        assertTrue(reading.stable); assertEquals(70.0, reading.record.weightKg, 0.0001); assertEquals(500, reading.record.resistanceOhm)
        assertNull(MiScaleProtocol.parse(bytes.copyOf(5), true, 0))
        val old = MiHomeSessionCodec.hex("20b036ea070a090c1e00")
        val history = MiScaleProtocol.History(false)
        assertTrue(history.feed(old.copyOf(4), 0).isEmpty())
        assertEquals(70.0, history.feed(old.copyOfRange(4, 10), 0).single().record.weightKg, 0.0001)
        history.feed(byteArrayOf(3), 0); assertFalse(history.transferring)
        assertTrue(MiScaleProtocol.parse(old.copyOf().apply { this[0] = 0xa0.toByte() }, false, 0)!!.removed)
    }
    @Test fun s800AndS400AndS200CloudModelsStayExplicit() {
        assertEquals(XiaomiModels.S200, XiaomiModels.cloudModel("yunmai.scales.ms106"))
        assertEquals(XiaomiModels.S200, XiaomiModels.cloudModel("xiaomi.scales.ms113"))
        assertEquals(XiaomiModels.S400, XiaomiModels.cloudModel("yunmai.scales.ms104"))
        assertEquals(XiaomiModels.S400_PRO, XiaomiModels.cloudModel("xiaomi.scales.ms110"))
        assertEquals(XiaomiModels.S800, XiaomiModels.cloudModel("xiaomi.scales.ms116"))
        assertEquals(XiaomiModels.S800, XiaomiModels.cloudModel("xiaomi.scales.ms117"))
        assertEquals(XiaomiModels.MS3001, XiaomiModels.cloudModel("yunmai.scales.ms3001"))
        assertTrue(XiaomiModels.isEightElectrode(XiaomiModels.MS3001))
        assertTrue(XiaomiModels.supportsEcoCloudHistory(XiaomiModels.MS3001))
        assertFalse(XiaomiModels.requiresBeaconKey(XiaomiModels.MS3001))
        assertEquals("yunmai.scales.ms3001", XiaomiModels.ecoCloudModel(XiaomiModels.MS3001))
        assertNotNull(io.github.homoland.ohealthconnect.device.DeviceRegistry.byModel(XiaomiModels.S200))
        assertNotNull(io.github.homoland.ohealthconnect.device.DeviceRegistry.byModel(XiaomiModels.S400_PRO))
        assertNotNull(io.github.homoland.ohealthconnect.device.DeviceRegistry.byModel(XiaomiModels.MS3001))
    }

    @Test fun s200Object4e16AndS400ProNoWeightMarker0x7ffParseAccurately() {
        val s200Payload = ByteArray(9).apply {
            this[0] = 2 // profile
            // 6235 = 62.35 kg in LE uint32
            this[1] = 0x5B; this[2] = 0x18; this[3] = 0; this[4] = 0
        }
        val s200Rec = MiBeaconProtocol.s200(MiBeaconProtocol.ObjectValue(0x4e16, s200Payload), 1234L)!!
        assertEquals(62.35, s200Rec.weightKg, 0.001)
        assertNull(MiBeaconProtocol.s200(MiBeaconProtocol.ObjectValue(0x4e16, ByteArray(9)), 1234L))

        // S400 Pro secondary impedance-only packet: bits[0..10] == 0x7FF (2047) -> no weight; 455.0 ohm -> (4550 << 18)
        val packed = (4550L shl 18) or 0x7FFL
        val proImpedanceOnly = ByteArray(9).apply {
            this[0] = 1
            this[1] = (packed and 0xFF).toByte()
            this[2] = ((packed ushr 8) and 0xFF).toByte()
            this[3] = ((packed ushr 16) and 0xFF).toByte()
            this[4] = ((packed ushr 24) and 0xFF).toByte()
            this[5] = 42
        }
        val part = MiBeaconProtocol.s400(MiBeaconProtocol.ObjectValue(0x6e16, proImpedanceOnly))!!
        assertNull(part.weight)
        assertEquals(455.0, part.resistance!!, 0.001)
        assertEquals(1, part.profile)
    }
    @Test fun s400EncryptedPacketsWithMacAndExtendedCapabilityDecodeTogether() {
        // Independent PyCryptodome CCM fixtures, including an embedded MAC and capability extension.
        val a = MiHomeSessionCodec.hex("7850d93001ffeeddccbbaa20008a8113c3b16c6df68d8b9d190100001db40105")
        val b = MiHomeSessionCodec.hex("4850d93002da7d7e6cd0433ad59f85b92c01000079b18d4f")
        val first = MiBeaconProtocol.decode(a, "AA:BB:CC:DD:EE:FF", key, XiaomiModels.S400)!!
        val second = MiBeaconProtocol.decode(b, "AA:BB:CC:DD:EE:FF", key, XiaomiModels.S400)!!
        assertEquals(257L, first.counter); assertEquals(258L, second.counter)
        val flow = S400MeasurementFlow()
        assertNull(flow.receive(MiBeaconProtocol.s400(first.objects.single())!!, 100, 1000))
        val result = flow.receive(MiBeaconProtocol.s400(second.objects.single())!!, 200, 1000)!!
        assertEquals(70.0, result.weightKg, 0.0001)
        assertEquals(612, result.resistanceOhm); assertEquals(455.0, result.resistance250KhzOhm!!, 0.0001)
        assertEquals(80, result.heartRateBpm)
        assertNull(MiBeaconProtocol.decode(a, "AA:BB:CC:DD:EE:00", key, XiaomiModels.S400))
    }
    @Test fun ecoScaleCodecAndS800CloudMatchWorkAccurately() {
        val eight = io.github.homoland.ohealthconnect.device.EightElectrodeMetrics(
            bmi = 21.1, bodyFatPercent = 17.2, skeletalMuscleMassKg = 29.0, smi = 7.4,
            leftArm = io.github.homoland.ohealthconnect.device.SegmentMetrics(2.6, 81.0, 1.0, 170.0),
        )
        val rec = io.github.homoland.ohealthconnect.device.MeasurementRecord(1700000050L, 64.25, null, heartRateBpm = 72, eightElectrode = eight)
        val encoded = io.github.homoland.ohealthconnect.xiaomi.EcoScaleCodec.encodeRecords(listOf(rec))
        val decoded = io.github.homoland.ohealthconnect.xiaomi.EcoScaleCodec.decodeRecords(encoded).single()
        assertEquals(64.25, decoded.weightKg, 0.001)
        assertEquals(72, decoded.heartRateBpm)
        assertEquals(2.6, decoded.eightElectrode!!.leftArm.muscleMassKg!!, 0.01)

        val ble = io.github.homoland.ohealthconnect.device.MeasurementRecord(1700000000L, 64.25, null)
        val wrongTime = rec.copy(timestampEpochSeconds = 1700000500L)
        val wrongWeight = rec.copy(weightKg = 68.0)
        assertSame(decoded, XiaomiS800Driver.findEnrichedMatch(listOf(wrongTime, wrongWeight, decoded), ble))
        assertNull(XiaomiS800Driver.findEnrichedMatch(listOf(wrongTime, wrongWeight, ble), ble))
    }

    @Test fun ecoProtoCodecEncodesGetHistoryAndDecodesOfflineHistoryEvent() {
        val requestBytes = EcoProtoCodec.encodeGetHistoryData("123456789")
        val reqPacket = EcoProtoCodec.decodePacket(requestBytes)
        assertEquals(32, reqPacket.type)
        assertEquals(10, reqPacket.id)
        assertNotNull(reqPacket.scaleBytes)

        fun varint(value: Long): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var v = value
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    out.write(v.toInt())
                    return out.toByteArray()
                }
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }

        fun fieldVarint(field: Int, value: Long) = varint(((field shl 3) or 0).toLong()) + varint(value)
        fun fieldBytes(field: Int, payload: ByteArray) = varint(((field shl 3) or 2).toLong()) + varint(payload.size.toLong()) + payload
        fun ct8(values: IntArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            values.forEachIndexed { idx, v -> out.write(fieldVarint(idx + 1, v.toLong())) }
            return out.toByteArray()
        }

        val vt8 = fieldVarint(1, 185L) + fieldVarint(2, 512L) + fieldVarint(6, 1520L)
        val lt8 = fieldVarint(4, 685L) +
            fieldVarint(5, 1733712345L) +
            fieldBytes(6, ct8(intArrayOf(610, 320, 315, 290, 285, 500))) +
            fieldBytes(7, ct8(intArrayOf(510, 270, 265, 240, 235, 420))) +
            fieldBytes(8, vt8) +
            fieldVarint(10, 74L)
        val gt8 = fieldBytes(10, lt8)
        val packet = EcoProtoCodec.decodePacket(EcoProtoCodec.encodeScalePacket(10, gt8))
        assertEquals(32, packet.type)
        assertEquals(10, packet.id)

        val event = EcoProtoCodec.decodeHistoryEvent(packet.scaleBytes)!!
        assertEquals(1733712345L, event.timestampEpochSeconds)
        assertEquals(68.5, event.weightKg, 0.001)
        assertEquals(74, event.heartRateBpm)
        assertNotNull(event.impedances12)
        assertEquals(12, event.impedances12!!.size)
        assertEquals(610, event.impedances12!![0])
        assertEquals(420, event.impedances12!![11])
        assertEquals(18.5, event.onScaleMetrics!!.bodyFatPercent!!, 0.01)

        val rec = EcoProtoCodec.decodeHistoryRecord(packet.scaleBytes)!!
        assertEquals(1733712345L, rec.timestampEpochSeconds)
        assertEquals(68.5, rec.weightKg, 0.001)
        assertEquals(74, rec.heartRateBpm)
    }

    @Test fun v2HistoryDecodesThirtyNineByteThreeRecordPacketAndMalformedHugeVarintDoesNotOverflow() {
        val single = MiHomeSessionCodec.hex("0022ea070a090c1e00f401b036")
        val threeRecords = single + single + single
        val history = MiScaleProtocol.History(true)
        val parsed = history.feed(threeRecords, 0L)
        assertEquals(3, parsed.size)
        parsed.forEach {
            assertTrue(it.stable)
            assertEquals(70.0, it.record.weightKg, 0.0001)
            assertEquals(500, it.record.resistanceOhm)
        }

        // Field 10 wireType 2 (tag 0x52), varint length = 0x7FFFFFFF (FF FF FF FF 07) + 2 trailing bytes
        val malformed = byteArrayOf(0x52, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07, 0x01, 0x02)
        assertNull(EcoProtoCodec.decodeHistoryEvent(malformed))
        assertNull(EcoProtoCodec.decodeHistoryRecord(malformed))
    }
}
