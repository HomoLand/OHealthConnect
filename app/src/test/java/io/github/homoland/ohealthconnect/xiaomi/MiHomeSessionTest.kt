package io.github.homoland.ohealthconnect.xiaomi

import org.junit.Assert.*
import org.junit.Test

class MiHomeSessionTest {
    // Independent PyCryptodome AES-CBC fixture. Contains synthetic account data only.
    private val encrypted = "9XuFIXPq+Xnn6UTo1MfDl8pI6z6ssYHpqejSTkcUVjHGvhBZU6SVOEIdQjwH+Ij9zc/DOPQAigzxnAi0dTcUyLDwgodYmvWRrSQsy/ldL7aSuudgtNlyYoPfKErr4SR+jUtNm06Ub6yBX9cx6Wc1kJcrBDsnsWUurmDgQSKIY3Gfbyk58v34dglmnVB142Wdbwozo/TC8+CnQ397Vl/G3DQ7QHrVtptKlfIus+JM2MNow3lCRtPbo5yCtCH2ay3i3woNsFFx0CReFNTrXcQ57Q=="
    private fun xml(key: String, value: String) = "<map><string name=\"$key\">$value</string></map>".toByteArray()
    @Test fun decryptsWithMiHomeAndroidIdAndParsesStringEncodedToken() {
        val decoded = MiHomeSessionCodec.decrypt(encrypted, "0123456789abcdef")
        val account = org.json.JSONObject(decoded)
        assertEquals("123456789", account.getString("userId"))
        assertEquals("synthetic-test-token", org.json.JSONObject(account.getJSONObject("serviceTokens").getString("mijia")).getString("serviceToken"))
        val session = MiHomeSessionCodec.parse(xml("mi_account_encrypt", encrypted), xml("android_id", "0123456789abcdef"), "<map/>".toByteArray())
        assertEquals("123456789", session.userId)
        assertEquals("synthetic-test-token", session.serviceToken)
        assertEquals("mijia", session.sid)
        assertEquals("https://api.mijia.tech/app", session.api)
        assertFalse(session.toString().contains(session.serviceToken))
    }
    @Test fun wrongAppAndroidIdCannotDecrypt() {
        try { MiHomeSessionCodec.parse(xml("mi_account_encrypt", encrypted), xml("android_id", "fedcba9876543210"), "<map/>".toByteArray()); fail() }
        catch (e: MiHomeFailure) { assertEquals("CACHE_UNSUPPORTED", e.code); assertFalse(e.message!!.contains(encrypted)) }
    }
    @Test fun missingLoginHasActionableError() {
        try { MiHomeSessionCodec.parse("<map/>".toByteArray(), "<map/>".toByteArray(), "<map/>".toByteArray()); fail() }
        catch (e: MiHomeFailure) { assertEquals("NOT_LOGGED_IN", e.code) }
    }
    @Test fun regionPreservesServerMachineCodeAndRejectsUnknownRoutes() {
        assertEquals("de", MiHomeSessionCodec.region(mapOf("server_new" to "{\"countryCode\":\"DE\",\"machineCode\":\"de\"}")))
        assertEquals("sg", MiHomeSessionCodec.region(mapOf("server" to "hk")))
        assertEquals("us", MiHomeSessionCodec.region(mapOf("server" to "us_true")))
        try { MiHomeSessionCodec.region(mapOf("server" to "evil.example")); fail() } catch (_: MiHomeFailure) { }
    }
    @Test fun xmlRejectsEntitiesAndUnboundedInput() {
        for (xml in listOf("<!DOCTYPE map [<!ENTITY secret SYSTEM 'file:///etc/passwd'>]><map/>", "<!ENTITY secret 'x'>")) {
            try { MiHomeSessionCodec.preferences(xml.toByteArray()); fail() } catch (_: IllegalArgumentException) { }
        }
        try { MiHomeSessionCodec.preferences(ByteArray(512 * 1024 + 1)); fail() } catch (_: IllegalArgumentException) { }
    }
    @Test fun providerOnlyAcceptsHostUidInSameAndroidUser() {
        assertTrue(MiHomeCallerPolicy.allowed(10123, 10123, 10456))
        assertFalse(MiHomeCallerPolicy.allowed(10124, 10123, 10456))
        assertFalse(MiHomeCallerPolicy.allowed(110123, 110123, 10456))
        assertFalse(MiHomeCallerPolicy.allowed(0, 10123, 10456))
    }

    @Test fun chooseCredentialErrorPreservesMiHomeRootAndLoginErrors() {
        val miHomeNotLoggedIn = MiHomeFailure("NOT_LOGGED_IN", "please login")
        val miHomeRootDenied = MiHomeFailure("ROOT_DENIED", "no root")
        val miHomeNotInstalled = MiHomeFailure("NOT_INSTALLED", "no mi home")
        val mfNotInstalled = MiHomeFailure("MI_FITNESS_NOT_INSTALLED", "no mi fitness")
        val mfNoDb = MiHomeFailure("ECO_CREDENTIAL_UNAVAILABLE", "no eco db")
        val mfRootDenied = MiHomeFailure("ROOT_DENIED", "no root")

        assertSame(miHomeNotLoggedIn, MiHomeProvider.chooseCredentialError(miHomeNotLoggedIn, mfNotInstalled))
        assertSame(miHomeRootDenied, MiHomeProvider.chooseCredentialError(miHomeRootDenied, mfNoDb))
        assertSame(mfNoDb, MiHomeProvider.chooseCredentialError(miHomeNotInstalled, mfNoDb))
        assertSame(mfRootDenied, MiHomeProvider.chooseCredentialError(miHomeNotLoggedIn, mfRootDenied))
        assertSame(mfNotInstalled, MiHomeProvider.chooseCredentialError(null, mfNotInstalled))
    }

    private fun mmkvRecord(key: String, value: String): ByteArray {
        val keyBytes = key.toByteArray(Charsets.US_ASCII)
        val valBytes = value.toByteArray(Charsets.US_ASCII)
        require(keyBytes.size < 128 && valBytes.size < 127)
        val out = java.io.ByteArrayOutputStream()
        out.write(keyBytes.size)
        out.write(keyBytes)
        out.write(1 + valBytes.size)
        out.write(valBytes.size)
        out.write(valBytes)
        return out.toByteArray()
    }

    private fun mmkvBlob(vararg records: ByteArray, tailGarbage: ByteArray = ByteArray(0)): ByteArray {
        val payload = java.io.ByteArrayOutputStream()
        records.forEach { payload.write(it) }
        val payloadBytes = payload.toByteArray()
        val len = payloadBytes.size
        val out = java.io.ByteArrayOutputStream()
        out.write(len and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 24) and 0xFF)
        out.write(payloadBytes)
        out.write(tailGarbage)
        return out.toByteArray()
    }

    @Test fun extractMmkvAndroidIdHandlesSingleAppendOnlyAndMalformedEntries() {
        val single = mmkvBlob(mmkvRecord("cache_android_id", "0123456789abcdef"))
        assertEquals("0123456789abcdef", MiHomeSessionCodec.extractMmkvAndroidId(single))

        val appended = mmkvBlob(
            mmkvRecord("other_key", "9999999999999999"),
            mmkvRecord("cache_android_id", "aaaa1111bbbb2222"),
            mmkvRecord("cache_android_id", "0123456789abcdef"),
            tailGarbage = mmkvRecord("cache_android_id", "ffffffffffffffff"),
        )
        assertEquals("0123456789abcdef", MiHomeSessionCodec.extractMmkvAndroidId(appended))

        assertNull(MiHomeSessionCodec.extractMmkvAndroidId(mmkvBlob(mmkvRecord("unrelated", "0123456789abcdef"))))
        assertNull(MiHomeSessionCodec.extractMmkvAndroidId(mmkvBlob(mmkvRecord("cache_android_id", "0123456"))))
        assertNull(MiHomeSessionCodec.extractMmkvAndroidId(mmkvBlob(mmkvRecord("cache_android_id", "not_hex_value_12"))))
        try {
            MiHomeSessionCodec.extractMmkvAndroidId(ByteArray(512 * 1024 + 1))
            fail("Expected IllegalArgumentException for oversized MMKV buffer")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun parseFallsBackToMmkvAndroidIdWhenXmlAndroidIdIsStale() {
        val mmkv = mmkvBlob(mmkvRecord("cache_android_id", "0123456789abcdef"))
        val session = MiHomeSessionCodec.parse(
            xml("mi_account_encrypt", encrypted),
            xml("android_id", "fedcba9876543210"),
            "<map/>".toByteArray(),
            mmkv,
        )
        assertEquals("123456789", session.userId)
        assertEquals("synthetic-test-token", session.serviceToken)
    }

    @Test fun oddLengthHexMmkvAndroidIdIsAccepted() {
        val oddAndroidId = "123456789abcdef"
        val iv = byteArrayOf(100, 23, 84, 114, 72, 0, 4, 97, 73, 97, 2, 52, 84, 102, 18, 32)
        val key = MiHomeSessionCodec.hex(buildString { repeat(32) { append(oddAndroidId[it % oddAndroidId.length]) } })
        val plain = """{"userId":"123456789","serviceTokens":{"mijia":"{\"serviceToken\":\"odd-len-token\",\"ssecurity\":\"MDEyMzQ1Njc4OWFiY2RlZg==\"}"}}"""
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        }
        val encryptedOdd = java.util.Base64.getEncoder().encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
        val mmkv = mmkvBlob(mmkvRecord("cache_android_id", oddAndroidId))
        assertEquals(oddAndroidId, MiHomeSessionCodec.extractMmkvAndroidId(mmkv))
        val session = MiHomeSessionCodec.parse(
            xml("mi_account_encrypt", encryptedOdd),
            "<map/>".toByteArray(),
            "<map/>".toByteArray(),
            mmkv,
        )
        assertEquals("123456789", session.userId)
        assertEquals("odd-len-token", session.serviceToken)
    }

    @Test fun decodeShellSnapshotHandlesMissingValidAndErrorStates() {
        val defaultBytes = "<map/>".toByteArray()
        assertNull(MiHomeRootReader.decodeShellSnapshot(0, listOf("MISSING"), null))
        assertArrayEquals(defaultBytes, MiHomeRootReader.decodeShellSnapshot(0, listOf("MISSING"), defaultBytes))

        val payload = "hello-mijia".toByteArray()
        val encoded = java.util.Base64.getEncoder().encodeToString(payload)
        assertArrayEquals(payload, MiHomeRootReader.decodeShellSnapshot(0, listOf(encoded), null))

        for (code in listOf(2, 3)) {
            try {
                MiHomeRootReader.decodeShellSnapshot(code, emptyList(), null)
                fail("Expected CACHE_UNSUPPORTED for exit code $code")
            } catch (e: MiHomeFailure) {
                assertEquals("CACHE_UNSUPPORTED", e.code)
            }
        }
        try {
            MiHomeRootReader.decodeShellSnapshot(1, emptyList(), null)
            fail("Expected ROOT_UNAVAILABLE for exit code 1")
        } catch (e: MiHomeFailure) {
            assertEquals("ROOT_UNAVAILABLE", e.code)
        }
        val oversized = java.util.Base64.getEncoder().encodeToString(ByteArray(512 * 1024 + 1))
        try {
            MiHomeRootReader.decodeShellSnapshot(0, listOf(oversized), null)
            fail("Expected CACHE_UNSUPPORTED for oversized payload")
        } catch (e: MiHomeFailure) {
            assertEquals("CACHE_UNSUPPORTED", e.code)
        }
    }
}
