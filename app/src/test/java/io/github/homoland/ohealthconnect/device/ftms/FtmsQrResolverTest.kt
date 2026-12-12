package io.github.homoland.ohealthconnect.device.ftms

import org.junit.Assert.assertEquals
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
        assertNull(FtmsQrResolver.resolve("0123456789ABCDEF0123456789ABCDEF"))
        assertNull(FtmsQrResolver.resolve(null))
    }
}
