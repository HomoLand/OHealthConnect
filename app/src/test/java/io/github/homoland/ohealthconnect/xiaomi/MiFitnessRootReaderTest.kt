package io.github.homoland.ohealthconnect.xiaomi

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MiFitnessRootReaderTest {
    private val sampleToken = "00112233445566778899aabbccddeeff"

    @Test
    fun extractsTokenFromDetailJsonAndNormalizesMac() {
        val detail = """{"token":"$sampleToken","mac":"aa:bb:cc:dd:ee:ff"}"""
        val cred = MiFitnessRootReader.parseEcoDeviceRow(
            did = "did123",
            model = "yunmai.scales.ms3001",
            name = "小米八电极体脂秤",
            identifier = "aa-bb-cc-dd-ee-ff",
            isOwner = true,
            userId = "987654321",
            detailJson = detail,
            extraValuesJson = null,
        )!!
        assertEquals("did123", cred.did)
        assertEquals("AA:BB:CC:DD:EE:FF", cred.mac)
        assertEquals("987654321", cred.userId)
        assertTrue(cred.isOwner)
        assertArrayEquals(MiHomeSessionCodec.hex(sampleToken), cred.token)
    }

    @Test
    fun fallsBackToEncryptKeyAndScaleConnectPreferenceXmlOrMmkv() {
        val fromEncryptKey = MiFitnessRootReader.parseEcoDeviceRow(
            did = "d1",
            model = "yunmai.scales.ms3001",
            name = "",
            identifier = "aabbccddeeff",
            isOwner = false,
            userId = "10001",
            detailJson = """{"encrypt_key":"$sampleToken"}""",
            extraValuesJson = null,
        )!!
        assertEquals("AA:BB:CC:DD:EE:FF", fromEncryptKey.mac)
        assertFalse(fromEncryptKey.isOwner)
        assertArrayEquals(MiHomeSessionCodec.hex(sampleToken), fromEncryptKey.token)

        val prefKey = "scale_auth_key__d2_20002"
        val fromXml = MiFitnessRootReader.parseEcoDeviceRow(
            did = "d2",
            model = "yunmai.scales.ms3001",
            name = "Scale",
            identifier = "AA:BB:CC:DD:EE:01",
            isOwner = true,
            userId = "20002",
            detailJson = null,
            extraValuesJson = null,
            scalePrefsMap = mapOf(prefKey to sampleToken),
        )!!
        assertArrayEquals(MiHomeSessionCodec.hex(sampleToken), fromXml.token)

        val mmkvBody = buildMmkvEntry("scale_auth_key__d3_30003", sampleToken)
        val fromMmkv = MiFitnessRootReader.parseEcoDeviceRow(
            did = "d3",
            model = "yunmai.scales.ms3001",
            name = "Scale",
            identifier = "AA:BB:CC:DD:EE:02",
            isOwner = true,
            userId = "30003",
            detailJson = null,
            extraValuesJson = null,
            scalePrefsMmkv = mmkvBody,
        )!!
        assertArrayEquals(MiHomeSessionCodec.hex(sampleToken), fromMmkv.token)

        val dottedMmkv = buildMmkvEntry("scale_auth_key__blt.3.abc123_40004", sampleToken)
        assertEquals("40004", MiFitnessRootReader.extractAnyScalePrefsUserId(emptyMap(), dottedMmkv))

        val colonMmkv = buildMmkvEntry("scale_auth_key__AA:BB:CC:DD_50005", sampleToken)
        assertEquals("50005", MiFitnessRootReader.extractAnyScalePrefsUserId(emptyMap(), colonMmkv))
    }

    @Test
    fun rejectsMissingInvalidTokenOrMac() {
        assertNull(
            MiFitnessRootReader.parseEcoDeviceRow(
                did = "d1",
                model = "yunmai.scales.ms3001",
                name = "Scale",
                identifier = "invalid-mac",
                isOwner = true,
                userId = "100",
                detailJson = """{"token":"$sampleToken"}""",
                extraValuesJson = null,
            ),
        )
        assertNull(
            MiFitnessRootReader.parseEcoDeviceRow(
                did = "d1",
                model = "yunmai.scales.ms3001",
                name = "Scale",
                identifier = "AA:BB:CC:DD:EE:FF",
                isOwner = true,
                userId = "100",
                detailJson = """{"token":"not-a-32-hex-token"}""",
                extraValuesJson = null,
            ),
        )
    }

    @Test
    fun parseEcoDeviceRowRecoversUserIdFromMmkvPrefersDetailTokenAndCapturesFallback() {
        val mmkvTokenOld = "11111111111111111111111111111111"
        val mmkvTokenNew = "ffeeddccbbaa99887766554433221100"
        val mmkv = buildMmkvEntries(
            "scale_auth_key__123456789_987654321" to mmkvTokenOld,
            "scale_auth_key__123456789_987654321" to mmkvTokenNew,
        )
        val row = MiFitnessRootReader.parseEcoDeviceRow(
            did = "123456789",
            model = "yunmai.scales.ms3001",
            name = "小米八电极体脂秤",
            identifier = "aa:bb:cc:dd:ee:ff",
            isOwner = true,
            userId = null,
            detailJson = """{"mac":"AA:BB:CC:DD:EE:FF","token":"$sampleToken"}""",
            extraValuesJson = null,
            scalePrefsMmkv = mmkv,
        )!!
        assertEquals("987654321", row.userId)
        assertArrayEquals(MiHomeSessionCodec.hex(sampleToken), row.token)
        assertArrayEquals(MiHomeSessionCodec.hex(mmkvTokenNew), row.fallbackToken)

        val noDetailRow = MiFitnessRootReader.parseEcoDeviceRow(
            did = "123456789",
            model = "yunmai.scales.ms3001",
            name = "小米八电极体脂秤",
            identifier = "aa:bb:cc:dd:ee:ff",
            isOwner = true,
            userId = null,
            detailJson = """{"mac":"AA:BB:CC:DD:EE:FF"}""",
            extraValuesJson = null,
            scalePrefsMmkv = mmkv,
        )!!
        assertEquals("987654321", noDetailRow.userId)
        assertArrayEquals(MiHomeSessionCodec.hex(mmkvTokenNew), noDetailRow.token)
        assertNull(noDetailRow.fallbackToken)
    }

    @Test
    fun parseBeaconDeviceRowExtractsKeyForEncryptedXiaomiScales() {
        val beaconKeyHex = "aabbccddeeff00112233445566778899"
        val s400 = MiFitnessRootReader.parseBeaconDeviceRow(
            did = "blt.s400",
            model = "yunmai.scales.ms104",
            name = "我的 S400",
            identifier = "aa:bb:cc:dd:ee:10",
            detailJson = """{"beaconkey":"$beaconKeyHex"}""",
            extraValuesJson = null,
        )!!
        assertEquals("blt.s400", s400.did)
        assertEquals("AA:BB:CC:DD:EE:10", s400.mac)
        assertEquals("我的 S400", s400.name)
        assertEquals("XIAOMI-S400", s400.model)
        assertArrayEquals(MiHomeSessionCodec.hex(beaconKeyHex), s400.beaconKey)
        s400.wipe()
        assertTrue(s400.beaconKey.all { it == 0.toByte() })

        val s800 = MiFitnessRootReader.parseBeaconDeviceRow(
            did = "blt.s800",
            model = "xiaomi.scales.ms116",
            name = "",
            identifier = null,
            detailJson = """{"random_mac":"11-22-33-44-55-66","beaconKey":"$beaconKeyHex"}""",
            extraValuesJson = null,
        )!!
        assertEquals("11:22:33:44:55:66", s800.mac)
        assertEquals("米家八电极体脂秤 S800", s800.name)
        assertEquals("XIAOMI-S800", s800.model)

        assertNull(
            MiFitnessRootReader.parseBeaconDeviceRow(
                did = "blt.bad",
                model = "yunmai.scales.ms104",
                name = "Bad",
                identifier = "AA:BB:CC:DD:EE:10",
                detailJson = """{"beaconkey":"short"}""",
                extraValuesJson = null,
            ),
        )
        assertNull(
            MiFitnessRootReader.parseBeaconDeviceRow(
                did = "blt.unknown",
                model = "unknown.scales.x1",
                name = "Unknown",
                identifier = "AA:BB:CC:DD:EE:10",
                detailJson = """{"beaconkey":"$beaconKeyHex"}""",
                extraValuesJson = null,
            ),
        )
    }

    @Test
    fun parseEcoDeviceRowFallsBackToAnyScalePrefsUserIdAndDetailToken() {
        val mmkv = buildMmkvEntry("scale_auth_key__111111111_987654321", "ffeeddccbbaa99887766554433221100")
        val row = MiFitnessRootReader.parseEcoDeviceRow(
            did = "222222222",
            model = "yunmai.scales.ms3001",
            name = "小米八电极体脂秤",
            identifier = "AA:BB:CC:DD:EE:11",
            isOwner = true,
            userId = null,
            detailJson = """{"token":"$sampleToken"}""",
            extraValuesJson = null,
            scalePrefsMmkv = mmkv,
        )!!
        assertEquals("987654321", row.userId)
        assertArrayEquals(MiHomeSessionCodec.hex(sampleToken), row.token)
    }

    @Test
    fun materializeWalDatabaseAppliesCommittedFramesAndIgnoresUncommittedAndBadSalt() {
        val hdrHex = "377f0682002de2180000100000000000dd4b890717bc7a40dc704ef0d4d2e2ac"
        val hdrBytes = MiHomeSessionCodec.hex(hdrHex)
        val (hdrCk1, hdrCk2) = MiFitnessRootReader.walChecksum(hdrBytes, 0, 24, 0, 0, bigEndian = false)
        val expectedCk1 = ByteBuffer.wrap(hdrBytes, 24, 4).order(ByteOrder.BIG_ENDIAN).int
        val expectedCk2 = ByteBuffer.wrap(hdrBytes, 28, 4).order(ByteOrder.BIG_ENDIAN).int
        assertEquals(expectedCk1, hdrCk1)
        assertEquals(expectedCk2, hdrCk2)

        val pageSize = 4096
        val baseDb = ByteArray(pageSize)
        "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII).copyInto(baseDb)
        baseDb[16] = (pageSize ushr 8).toByte()
        baseDb[17] = pageSize.toByte()
        baseDb[18] = 2
        baseDb[19] = 2
        ByteBuffer.wrap(baseDb, 28, 4).order(ByteOrder.BIG_ENDIAN).putInt(1)
        baseDb[200] = 0x11

        val salt1 = 0x12345678
        val salt2 = 0x09abcdef.toInt()
        val walOut = ByteArrayOutputStream()
        val walHdr = ByteArray(32)
        ByteBuffer.wrap(walHdr).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0x377f0682)
            putInt(3007000)
            putInt(pageSize)
            putInt(0)
            putInt(salt1)
            putInt(salt2)
        }
        val (ws0, ws1) = MiFitnessRootReader.walChecksum(walHdr, 0, 24, 0, 0, bigEndian = false)
        ByteBuffer.wrap(walHdr, 24, 8).order(ByteOrder.BIG_ENDIAN).putInt(ws0).putInt(ws1)
        walOut.write(walHdr)

        var runS0 = ws0
        var runS1 = ws1
        fun appendFrame(pageNo: Int, dbSize: Int, fSalt1: Int, fSalt2: Int, pageData: ByteArray) {
            val frame = ByteArray(24 + pageSize)
            ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(pageNo)
                putInt(dbSize)
                putInt(fSalt1)
                putInt(fSalt2)
            }
            System.arraycopy(pageData, 0, frame, 24, pageSize)
            val c1 = MiFitnessRootReader.walChecksum(frame, 0, 8, runS0, runS1, bigEndian = false)
            val c2 = MiFitnessRootReader.walChecksum(frame, 24, pageSize, c1.first, c1.second, bigEndian = false)
            runS0 = c2.first
            runS1 = c2.second
            ByteBuffer.wrap(frame, 16, 8).order(ByteOrder.BIG_ENDIAN).putInt(runS0).putInt(runS1)
            walOut.write(frame)
        }

        val page1Updated = baseDb.copyOf().apply { this[200] = 0x22 }
        val page2Committed = ByteArray(pageSize).apply { this[0] = 0x5A }
        val page2Uncommitted = ByteArray(pageSize).apply { this[0] = 0x7E }
        val page2BadSalt = ByteArray(pageSize).apply { this[0] = 0x6F }

        appendFrame(1, 0, salt1, salt2, page1Updated)
        appendFrame(2, 2, salt1, salt2, page2Committed)
        appendFrame(2, 0, salt1, salt2, page2Uncommitted)
        appendFrame(2, 2, salt1 + 1, salt2, page2BadSalt)

        val materialized = MiFitnessRootReader.materializeWalDatabase(baseDb, walOut.toByteArray())
        assertEquals(2 * pageSize, materialized.size)
        assertEquals(1.toByte(), materialized[18])
        assertEquals(1.toByte(), materialized[19])
        assertEquals(2, ByteBuffer.wrap(materialized, 28, 4).order(ByteOrder.BIG_ENDIAN).int)
        assertEquals(0x22.toByte(), materialized[200])
        assertEquals(0x5A.toByte(), materialized[pageSize])
    }

    private fun buildMmkvEntry(key: String, value: String): ByteArray = buildMmkvEntries(key to value)

    private fun buildMmkvEntries(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeVarint(v: Int) {
            var x = v
            while (true) {
                if ((x and 0x7F.inv()) == 0) {
                    out.write(x)
                    return
                }
                out.write((x and 0x7F) or 0x80)
                x = x ushr 7
            }
        }
        for ((key, value) in entries) {
            val keyBytes = key.toByteArray(Charsets.UTF_8)
            val valBytes = value.toByteArray(Charsets.US_ASCII)
            writeVarint(keyBytes.size)
            out.write(keyBytes)
            val innerLenSize = if (valBytes.size < 128) 1 else 2
            writeVarint(innerLenSize + valBytes.size)
            writeVarint(valBytes.size)
            out.write(valBytes)
        }

        val body = out.toByteArray()
        return ByteBuffer.allocate(4 + body.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(body.size)
            .put(body)
            .array()
    }
}
