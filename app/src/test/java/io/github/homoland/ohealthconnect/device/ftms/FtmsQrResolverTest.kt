package io.github.homoland.ohealthconnect.device.ftms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FtmsQrResolverTest {
    @Test
    fun resolveLifeFitnessHaloUrl() {
        val target = FtmsQrResolver.resolve(
            "https://halo.fitness/q?t=c&l=00000000-0000-4000-8000-000000000001&x=100&c=0&a=02AABBCC0008",
        )!!
        assertEquals("02:AA:BB:CC:00:08", target.mac)
        assertEquals(FtmsVendor.LIFE_FITNESS, target.vendor)
    }

    @Test
    fun resolveLifeFitnessLfConnectUrls() {
        val apex = FtmsQrResolver.resolve(
            "https://lfconnect.com/q?t=c&a=02AABBCC0009",
        )!!
        assertEquals("02:AA:BB:CC:00:09", apex.mac)
        assertEquals(FtmsVendor.LIFE_FITNESS, apex.vendor)

        val www = FtmsQrResolver.resolve(
            "https://www.lfconnect.com/q?t=c&a=02-AA-BB-CC-00-0A",
        )!!
        assertEquals("02:AA:BB:CC:00:0A", www.mac)
        assertEquals(FtmsVendor.LIFE_FITNESS, www.vendor)
    }

    @Test
    fun resolveGenericFtmsScheme() {
        val target = FtmsQrResolver.resolve("ohealth-ftms://connect?mac=aa-bb-cc-11-22-33&type=elliptical")!!
        assertEquals("AA:BB:CC:11:22:33", target.mac)
        assertEquals(FtmsVendor.GENERIC, target.vendor)
        assertEquals(FtmsMachineType.CROSS_TRAINER, target.machineTypeHint)
    }

    @Test
    fun nonFtmsUrls_returnNull() {
        assertNull(FtmsQrResolver.resolve("https://example.com/q?a=02AABBCC0008"))
        assertNull(FtmsQrResolver.resolve("https://halo.fitness/q?t=c"))
        assertNull(FtmsQrResolver.resolve("https://lfconnect.com/q?t=s&m=s360br"))
        assertNull(FtmsQrResolver.resolve("https://lfconnect.com/q?t=s&a=02AABBCC0008"))
        assertNull(FtmsQrResolver.resolve("https://halo.fitness/q?t=t&a=02AABBCC0008"))
        assertNull(FtmsQrResolver.resolve("0123456789ABCDEF0123456789ABCDEF"))
        assertNull(FtmsQrResolver.resolve(null))
    }

    @Test
    fun malformedPercentEncodingIsIgnoredAndFtmsDeepLinkResolvesMac() {
        assertNull(FtmsQrResolver.resolve("https://lfconnect.com/q?t=c&mac=%ZZ%E0&a=02AABBCC0008"))

        val percentEncoded = FtmsQrResolver.resolve("https://lfconnect.com/q?t=c&note=100%25&a=02AABBCC0008")
        assertNotNull(percentEncoded)
        assertEquals("02:AA:BB:CC:00:08", percentEncoded!!.mac)

        val deepLink = FtmsQrResolver.resolve("ftms://aa:bb:cc:dd:ee:ff")
        assertNotNull(deepLink)
        assertEquals("AA:BB:CC:DD:EE:FF", deepLink!!.mac)
    }

    @Test
    fun lifeFitnessConsoleIdentifierU_resolvesAndMatchesDeviceName() {
        val uOnly = FtmsQrResolver.resolve("https://halo.fitness/q?t=c&u=CONSOLE9981")!!
        assertNull(uOnly.mac)
        assertEquals(FtmsVendor.LIFE_FITNESS, uOnly.vendor)
        assertEquals("CONSOLE9981", uOnly.consoleIdentifier)
        org.junit.Assert.assertTrue(FtmsQrResolver.matchesDeviceName("LF0011223344CONSOLE9981094", uOnly))
        org.junit.Assert.assertFalse(FtmsQrResolver.matchesDeviceName("LF0011223344OTHER094", uOnly))

        val both = FtmsQrResolver.resolve("https://halo.fitness/q?t=c&a=02AABBCC0008&u=UID77")!!
        assertEquals("02:AA:BB:CC:00:08", both.mac)
        assertEquals("02AABBCC0008", both.rawBluetoothClassicMac)
        assertEquals("UID77", both.consoleIdentifier)
        org.junit.Assert.assertTrue(FtmsQrResolver.matchesDeviceName("LF002AABBCC0008094", both))
        org.junit.Assert.assertTrue(FtmsQrResolver.matchesDeviceName("LF_UID77_094", both))
    }

    @Test
    fun blankFallbackCaseInsensitiveKeysLifeFitnessDomainsAndSpacesWork() {
        val blankFallback = FtmsQrResolver.resolve("https://halo.fitness/q?a=&mac=bc25f0196ef2&TYPE=treadmill")
        assertNotNull(blankFallback)
        assertEquals("BC:25:F0:19:6E:F2", blankFallback!!.mac)
        assertEquals(FtmsMachineType.TREADMILL, blankFallback.machineTypeHint)

        val lfDomain = FtmsQrResolver.resolve("https://connect.lifefitness.com/q?MAC=BC-25-F0-19-6E-F2&note=Gym 1")
        assertNotNull(lfDomain)
        assertEquals("BC:25:F0:19:6E:F2", lfDomain!!.mac)
        assertEquals(FtmsVendor.LIFE_FITNESS, lfDomain.vendor)

        assertNull(FtmsQrResolver.resolve("https://www.lifefitness.com/en-us/catalog"))
    }
}
