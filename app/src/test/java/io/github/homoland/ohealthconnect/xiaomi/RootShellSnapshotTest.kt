package io.github.homoland.ohealthconnect.xiaomi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class RootShellSnapshotTest {
    @Test
    fun decodeSnapshot_handlesMissingValidSymlinkOversizedAndMalformed() {
        val fallback = "<map/>".toByteArray()
        assertNull(RootShellSnapshot.decodeSnapshot(0, listOf("MISSING"), 1024, null, "bad", "unavail"))
        assertArrayEquals(fallback, RootShellSnapshot.decodeSnapshot(0, listOf("MISSING"), 1024, fallback, "bad", "unavail"))

        val data = "eco-db-snapshot".toByteArray()
        val b64 = Base64.getEncoder().encodeToString(data)
        assertArrayEquals(data, RootShellSnapshot.decodeSnapshot(0, listOf(b64), 1024, null, "bad", "unavail"))

        for (code in listOf(2, 3)) {
            try {
                RootShellSnapshot.decodeSnapshot(code, emptyList(), 1024, null, "bad", "unavail")
                fail("Expected CACHE_UNSUPPORTED")
            } catch (e: MiHomeFailure) {
                assertEquals("CACHE_UNSUPPORTED", e.code)
            }
        }
        try {
            RootShellSnapshot.decodeSnapshot(1, emptyList(), 1024, null, "bad", "unavail")
            fail("Expected ROOT_UNAVAILABLE")
        } catch (e: MiHomeFailure) {
            assertEquals("ROOT_UNAVAILABLE", e.code)
        }
        try {
            RootShellSnapshot.decodeSnapshot(0, listOf("!!!not_base64!!!"), 1024, null, "bad", "unavail")
            fail("Expected CACHE_UNSUPPORTED")
        } catch (e: MiHomeFailure) {
            assertEquals("CACHE_UNSUPPORTED", e.code)
        }
        val oversized = Base64.getEncoder().encodeToString(ByteArray(1025))
        try {
            RootShellSnapshot.decodeSnapshot(0, listOf(oversized), 1024, null, "bad", "unavail")
            fail("Expected CACHE_UNSUPPORTED")
        } catch (e: MiHomeFailure) {
            assertEquals("CACHE_UNSUPPORTED", e.code)
        }
    }

    @Test fun isSafePathAndMaterializeWalDatabaseClearWalFlagsWithoutWalFile() {
        assertTrue(RootShellSnapshot.isSafePath("/data/user/0/com.xiaomi.wearable/databases/eco.db"))
        assertFalse(RootShellSnapshot.isSafePath("relative/path.db"))
        assertFalse(RootShellSnapshot.isSafePath("/data/user/0/../etc/passwd"))
        assertFalse(RootShellSnapshot.isSafePath("/data/user/0/'quoted.db"))
        assertFalse(RootShellSnapshot.isSafePath("/data/user/0/bad\nline.db"))
        assertFalse(RootShellSnapshot.isSafePath("/data/user/0/nul\u0000byte.db"))

        val fakeDb = ByteArray(128)
        "SQLite format 3\u0000".encodeToByteArray().copyInto(fakeDb)
        fakeDb[18] = 2
        fakeDb[19] = 2
        fakeDb[100] = 0x5A

        val materialized = MiFitnessRootReader.materializeWalDatabase(fakeDb, null)
        assertEquals(1, materialized[18].toInt())
        assertEquals(1, materialized[19].toInt())
        assertEquals(0x5A.toByte(), materialized[100])
        // Original array remains unmodified
        assertEquals(2, fakeDb[18].toInt())
    }

    @Test fun buildReadCommand_usesIsolatedSubshellAndValidatesSize() {
        val cmd = RootShellSnapshot.buildReadCommand("/data/user/0/com.mi.health/databases/eco.db", 1024)
        assertTrue(cmd.startsWith("(") && cmd.endsWith(")"))
        assertTrue(cmd.contains("case \"\$size\" in ''|*[!0-9]*) exit 4 ;; esac"))
        assertTrue(cmd.contains("set -- \$size; size=\$1"))

        try {
            RootShellSnapshot.buildReadCommand("relative/path.db", 1024)
            fail("Expected unsafe path rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            RootShellSnapshot.buildReadCommand("/data/local/tmp/ok.db", 0)
            fail("Expected non-positive maxBytes rejection")
        } catch (_: IllegalArgumentException) {
        }
    }
}
