package io.github.homoland.ohealthconnect.device.xiaomi

import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.xiaomi.MiHomeSessionCodec
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EcoBleProtocolTest {
    @Test
    fun hkdfSha256MatchesRfc5869TestCase1() {
        val ikm = MiHomeSessionCodec.hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = MiHomeSessionCodec.hex("000102030405060708090a0b0c")
        val info = MiHomeSessionCodec.hex("f0f1f2f3f4f5f6f7f8f9")
        val okm = EcoBleCrypto.hkdfSha256(salt, ikm, info, 42)
        val expected = MiHomeSessionCodec.hex(
            "3cb25f25faacd57a90434f64d0362f2a" +
                "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                "34007208d5b887185865",
        )
        assertArrayEquals(expected, okm)
    }

    @Test
    fun sessionKeysCcmEncryptDecryptAndRejectTamperedTag() {
        val token = ByteArray(16) { (it + 1).toByte() }
        val rApp = ByteArray(16) { (0x10 + it).toByte() }
        val rDev = ByteArray(16) { (0x20 + it).toByte() }
        val keys = EcoBleCrypto.deriveSessionKeys(token, rApp, rDev)

        val plain = "hello-ms3001-payload".toByteArray(Charsets.UTF_8)
        val txWire = EcoBleCrypto.encryptDataPacket(keys, 1L, plain)
        assertEquals(1.toByte(), txWire[0])
        assertEquals(0.toByte(), txWire[1])

        // App-side decrypt of TX packet using appIV + counter=1 (verifies nonce + 4-byte tag + null AAD)
        val appDec = EcoBleCrypto.aesCcmDecrypt(
            keys.appKey,
            EcoBleCrypto.buildNonce(keys.appIV, 1L),
            txWire.copyOfRange(2, txWire.size),
        )
        assertArrayEquals(plain, appDec)

        // Device-side RX packet uses deviceIV, counter=0, NO 2-byte prefix
        val rxWire = EcoBleCrypto.aesCcmEncrypt(keys.deviceKey, EcoBleCrypto.buildNonce(keys.deviceIV, 0L), plain)
        assertArrayEquals(plain, EcoBleCrypto.decryptDataPacket(keys, rxWire))

        val tampered = rxWire.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte() }
        assertNull(EcoBleCrypto.decryptDataPacket(keys, tampered))

        keys.wipe()
        assertTrue(keys.appKey.all { it == 0.toByte() })
        assertTrue(keys.deviceKey.all { it == 0.toByte() })
    }

    @Test
    fun channelFramerHandlesSingleCmdAndMultiFrameWithSelectiveSync() {
        // 1. SINGLE_CMD round-trip
        val acks = mutableListOf<ByteArray>()
        var deliveredType: Byte = -1
        var deliveredBytes: ByteArray? = null
        val rx = EcoRxChannel(
            writeAck = { acks += it },
            onMessage = { type, payload ->
                deliveredType = type
                deliveredBytes = payload
            },
        )
        val txWrites = mutableListOf<ByteArray>()
        var txDone = false
        val tx = EcoTxChannel(
            mtu = 32,
            useSingleCmd = true,
            writeFrame = { txWrites += it },
            onSendResult = { txDone = it },
        )
        val smallPayload = byteArrayOf(1, 2, 3, 4, 5)
        tx.enqueue(2, smallPayload)
        assertEquals(1, txWrites.size)
        rx.onRxNotify(txWrites.single())
        assertEquals(2.toByte(), deliveredType)
        assertArrayEquals(smallPayload, deliveredBytes)
        assertEquals(1, acks.size)
        tx.onTxNotify(acks.single())
        assertTrue(txDone)

        // 2. Multi-frame TX -> RX with packet #2 dropped then recovered via requestMissingSync
        val multiPayload = ByteArray(45) { (it * 3).toByte() }
        val rxAcks = mutableListOf<ByteArray>()
        var rxOut: ByteArray? = null
        val rxMulti = EcoRxChannel(
            writeAck = { rxAcks += it },
            onMessage = { _, payload -> rxOut = payload },
        )
        val txFrames = mutableListOf<ByteArray>()
        var multiSuccess = false
        val txMulti = EcoTxChannel(
            mtu = 23,
            useSingleCmd = false,
            writeFrame = { txFrames += it },
            onSendResult = { multiSuccess = it },
        )
        txMulti.enqueue(1, multiPayload)
        assertEquals(1, txFrames.size) // CMD only first
        rxMulti.onRxNotify(txFrames[0])
        assertEquals(1, rxAcks.size) // ACK(READY)
        txFrames.clear()
        txMulti.onTxNotify(rxAcks.removeAt(0))
        assertEquals(3, txFrames.size) // 45 / (23 - 5 = 18) => 3 frames

        // Deliver frame 1 and frame 3 (skip frame 2)
        rxMulti.onRxNotify(txFrames[0])
        rxMulti.onRxNotify(txFrames[2])
        assertNull(rxOut)

        // Request missing sync -> should request [2]
        rxMulti.requestMissingSync()
        assertEquals(1, rxAcks.size)
        txFrames.clear()
        txMulti.onTxNotify(rxAcks.removeAt(0))
        assertEquals(1, txFrames.size) // retransmitted frame 2

        rxMulti.onRxNotify(txFrames[0])
        assertArrayEquals(multiPayload, rxOut)
        assertEquals(1, rxAcks.size) // ACK(SUCCESS)
        txMulti.onTxNotify(rxAcks.removeAt(0))
        assertTrue(multiSuccess)
    }

    @Test
    fun protoCodecEncodesAuthAndDecodesWeightAndVt8Metrics() {
        val share = EcoProtoCodec.encodeShareAppVerify("123456", isOwner = true)
        val sharePkt = EcoProtoCodec.decodePacket(share)
        assertEquals(1, sharePkt.type)
        assertEquals(35, sharePkt.id)
        assertNotNull(sharePkt.authBytes)

        val rand = ByteArray(16) { 0x5A }
        val appVerify = EcoProtoCodec.encodeAppVerify(rand)
        val avPkt = EcoProtoCodec.decodePacket(appVerify)
        assertEquals(1, avPkt.type)
        assertEquals(26, avPkt.id)

        val companion = EcoProtoCodec.encodeCompanionDevice(36, "PixelTest")
        // Field 1 = 0 (tag 0x08), Field 2 = float fixed32 (tag 0x15), Field 3 = string (tag 0x1A)
        assertTrue(companion.contains(0x15.toByte()))
        val confirm = EcoProtoCodec.encodeAppConfirm(ByteArray(32), companion)
        val confirmPkt = EcoProtoCodec.decodePacket(confirm)
        assertEquals(1, confirmPkt.type)
        assertEquals(27, confirmPkt.id)

        // AppVerify response decoding (ib0 field 31 inside wa0)
        val ib0 = varintBytes(1, byteArrayOf(1, 2)) + varintBytes(2, byteArrayOf(3, 4))
        val wa0Av = varintBytes(31, ib0)
        val avResp = EcoProtoCodec.decodeAppVerifyResponse(wa0Av)
        assertTrue(avResp is EcoProtoCodec.AppVerifyResponse.Success)
        val okResp = avResp as EcoProtoCodec.AppVerifyResponse.Success
        assertArrayEquals(byteArrayOf(1, 2), okResp.randomDevice)
        assertArrayEquals(byteArrayOf(3, 4), okResp.deviceSign)

        // AppVerify error 4 -> not bound
        val wa0Err = varintField(3, 4)
        val errResp = EcoProtoCodec.decodeAppVerifyResponse(wa0Err) as EcoProtoCodec.AppVerifyResponse.Failure
        assertEquals(4, errResp.errorCode)

        // AppConfirm response (fb0 field 33 inside wa0)
        val wa0Confirm = varintBytes(33, varintField(1, 1))
        assertTrue(EcoProtoCodec.decodeAppConfirmResponse(wa0Confirm))

        // Live weigh ft8 (unit=3 jin: 1300 -> 130.0 jin -> 65.0 kg)
        val ft8 = varintField(1, 1300) + varintField(2, 3) + varintField(3, 1) + varintField(4, 1)
        val gt8Live = varintBytes(13, ft8)
        val live = EcoProtoCodec.decodeLiveWeighEvent(gt8Live)!!
        assertEquals(65.0, live.weightKg, 0.001)
        assertTrue(live.locked)
        assertEquals(1, live.matchNum)

        // Locked body composition bt8 with ct8 + vt8
        val ct8Lf = varintField(1, 410) + varintField(2, 420) + varintField(3, 430) +
            varintField(4, 440) + varintField(5, 450) + varintField(6, 460)
        val ct8Hf = varintField(1, 310) + varintField(2, 320) + varintField(3, 330) +
            varintField(4, 340) + varintField(5, 350) + varintField(6, 360)
        val vt8 = varintField(1, 185) + // bfp 18.5
            varintField(2, 500) + // slm 50.0 kg
            varintField(3, 580) + // bwp 58.0%
            varintField(4, 28) + // bmc 2.8 kg
            varintField(5, 117) + // pm 11.7 kg -> 18.0% of 65.0kg
            varintField(6, 1520) + // bmr 1520 (not /10)
            varintField(7, 377) + // bwm 37.7 kg
            varintField(8, 120) + // bfm 12.0 kg
            varintField(9, 270) + // ma 27
            varintField(10, 60) + // vfr 6
            varintField(11, 74) + // smi 7.4
            varintField(12, 850) + // sbc 85
            varintField(13, 215) + // bmi 21.5
            varintField(14, 50) + // bt 5
            varintField(17, 8) + // whr 0.8
            varintField(19, 25) + varintField(20, 26) + varintField(21, 90) + varintField(22, 91) + varintField(23, 240) +
            varintField(34, 6) + varintField(35, 6) + varintField(36, 20) + varintField(37, 21) + varintField(38, 60)

        val bt8 = varintField(3, 0) + varintField(4, 650) + varintField(5, 1) +
            varintBytes(6, ct8Lf) + varintBytes(7, ct8Hf) + varintBytes(8, vt8) + varintField(9, 72)
        val gt8Body = varintBytes(12, bt8)
        val comp = EcoProtoCodec.decodeBodyCompositionEvent(gt8Body)!!
        assertEquals(65.0, comp.weightKg, 0.001)
        assertEquals(72, comp.heartRateBpm)
        assertArrayEquals(intArrayOf(410, 420, 430, 440, 450, 460, 310, 320, 330, 340, 350, 360), comp.impedances12)

        val m = comp.onScaleMetrics!!
        assertEquals(18.5, m.bodyFatPercent!!, 0.001)
        assertEquals(50.0, m.muscleMassKg!!, 0.001)
        assertEquals(58.0, m.waterPercent!!, 0.001)
        assertEquals(2.8, m.boneMassKg!!, 0.001)
        assertEquals(18.0, m.proteinPercent!!, 0.01)
        assertEquals(1520, m.bmr)
        assertEquals(27, m.metabolicAge)
        assertEquals(6.0, m.visceralFat!!, 0.001)
        assertEquals(7.4, m.smi!!, 0.001)
        assertEquals(85.0, m.bodyScore!!, 0.001)
        assertEquals(21.5, m.bmi!!, 0.001)
        assertEquals(5, m.bodyType)
        assertEquals(0.8, m.waistHipRatio!!, 0.001)
        assertEquals(2.5, m.leftArm.muscleMassKg!!, 0.001)
        assertEquals(100.0, m.leftArm.muscleRate!!, 0.001)
        assertEquals(0.6, m.leftArm.fatMassKg!!, 0.001)
        assertEquals(100.0, m.leftArm.fatRate!!, 0.001)
        assertEquals(24.0, m.trunk.muscleMassKg!!, 0.001)
        assertEquals(6.0, m.trunk.fatMassKg!!, 0.001)

        // Segment levels in vt8 fields 29..33 (muscle) & 44..48 (fat): -10, 0, +10
        val vt8WithLevels = vt8 +
            varintField(29, -10) + // LA muscle level -1 -> 70.0
            varintField(33, 10) + // Trunk muscle level +1 -> 125.0
            varintField(44, -10) + // LA fat level -1 -> 70.0
            varintField(48, 10) // Trunk fat level +1 -> 170.0
        val leveled = EcoProtoCodec.decodeVt8(vt8WithLevels, 65.0)!!
        assertEquals(70.0, leveled.leftArm.muscleRate!!, 0.001)
        assertEquals(125.0, leveled.trunk.muscleRate!!, 0.001)
        assertEquals(100.0, leveled.rightArm.muscleRate!!, 0.001)
        assertEquals(70.0, leveled.leftArm.fatRate!!, 0.001)
        assertEquals(170.0, leveled.trunk.fatRate!!, 0.001)
        assertEquals(100.0, leveled.rightArm.fatRate!!, 0.001)
    }

    @Test
    fun protoCodecEncodesUpdateMainUserWithExactFields() {
        val ownerBytes = EcoProtoCodec.encodeUpdateMainUser(
            userId = "987654321",
            isOwner = true,
            profile = UserProfile(age = 31, male = true, targetKg = 65.4, heightCm = 175.6),
        )
        val ownerPkt = EcoProtoCodec.decodePacket(ownerBytes)
        assertEquals(32, ownerPkt.type)
        assertEquals(0, ownerPkt.id)
        val gt8Fields = decodeProtoMap(ownerPkt.scaleBytes!!)
        val pt8Bytes = gt8Fields[1] as ByteArray
        val pt8Fields = decodeProtoMap(pt8Bytes)
        val tt8Fields = decodeProtoMap(pt8Fields[1] as ByteArray)
        val ut8Fields = decodeProtoMap(pt8Fields[2] as ByteArray)
        assertEquals(987654321L, tt8Fields[1] as Long)
        assertEquals(0L, ut8Fields[1] as Long)
        assertEquals(0L, pt8Fields[3] as Long) // owner userType = 0
        assertEquals(1L, pt8Fields[4] as Long) // male = 1
        assertEquals(31L, pt8Fields[5] as Long) // age = 31
        assertEquals(176L, pt8Fields[6] as Long) // rounded cm
        assertEquals(654L, pt8Fields[7] as Long) // tenths of kg

        val sharedBytes = EcoProtoCodec.encodeUpdateMainUser(
            userId = "12345",
            isOwner = false,
            profile = UserProfile(age = 28, male = false, targetKg = 52.3, heightCm = 162.2),
            weightKg = 53.0,
        )
        val sharedPkt = EcoProtoCodec.decodePacket(sharedBytes)
        val sharedPt8 = decodeProtoMap((decodeProtoMap(sharedPkt.scaleBytes!!)[1]) as ByteArray)
        assertEquals(2L, sharedPt8[3] as Long) // shared userType = 2
        assertEquals(0L, sharedPt8[4] as Long) // female = 0
        assertEquals(28L, sharedPt8[5] as Long)
        assertEquals(162L, sharedPt8[6] as Long)
        assertEquals(530L, sharedPt8[7] as Long)
    }

    @Test
    fun rxChannelTracksHasPendingFramesOnlyDuringIncompleteMultiFrameTransfer() {
        val acks = mutableListOf<ByteArray>()
        val messages = mutableListOf<Pair<Byte, ByteArray>>()
        val rx = EcoRxChannel(
            writeAck = { acks += it },
            onMessage = { type, payload -> messages += type to payload },
        )
        assertFalse(rx.hasPendingFrames)

        // Single command stays complete with no pending frames
        rx.onRxNotify(EcoChannelFrame.encodeSingleCmd(1, byteArrayOf(0x11, 0x22)))
        assertFalse(rx.hasPendingFrames)
        assertEquals(1, messages.size)

        // Multi-frame CMD(2 frames) sets hasPendingFrames = true until frame 2 arrives
        rx.onRxNotify(EcoChannelFrame.encodeCmd(2, 2))
        assertTrue(rx.hasPendingFrames)
        rx.onRxNotify(EcoChannelFrame.encodeData(1, byteArrayOf(1, 2, 3, 4), 0, 2))
        assertTrue(rx.hasPendingFrames)
        rx.onRxNotify(EcoChannelFrame.encodeData(2, byteArrayOf(1, 2, 3, 4), 2, 4))
        assertFalse(rx.hasPendingFrames)
        assertEquals(2, messages.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), messages[1].second)
    }

    private fun decodeProtoMap(bytes: ByteArray): Map<Int, Any> {
        val result = linkedMapOf<Int, Any>()
        var pos = 0
        fun readVarint(): Long {
            var v = 0L
            var shift = 0
            while (pos < bytes.size && shift < 64) {
                val b = bytes[pos++].toInt() and 0xFF
                v = v or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return v
                shift += 7
            }
            return v
        }
        while (pos < bytes.size) {
            val tag = readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            when (wire) {
                0 -> result[field] = readVarint()
                2 -> {
                    val len = readVarint().toInt()
                    result[field] = bytes.copyOfRange(pos, pos + len)
                    pos += len
                }
                else -> error("Unexpected wire type $wire")
            }
        }
        return result
    }

    private fun varintField(field: Int, value: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, (field shl 3) or 0)
        writeVarint(out, value)
        return out.toByteArray()
    }

    private fun varintBytes(field: Int, bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, (field shl 3) or 2)
        writeVarint(out, bytes.size)
        out.write(bytes)
        return out.toByteArray()
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) {
                out.write(v)
                return
            }
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }
}
