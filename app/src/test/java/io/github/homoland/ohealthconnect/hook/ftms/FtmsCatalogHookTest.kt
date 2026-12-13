package io.github.homoland.ohealthconnect.hook.ftms

import org.junit.Assert.assertEquals
import org.junit.Test

class FtmsCatalogHookTest {
    @Test
    fun ftmsIconSizePxScales36dpAndClampsZeroDensity() {
        assertEquals(36, FtmsCatalogHook.ftmsIconSizePx(1.0f))
        assertEquals(72, FtmsCatalogHook.ftmsIconSizePx(2.0f))
        assertEquals(108, FtmsCatalogHook.ftmsIconSizePx(3.0f))
        assertEquals(126, FtmsCatalogHook.ftmsIconSizePx(3.5f))
        assertEquals(1, FtmsCatalogHook.ftmsIconSizePx(0f))
        assertEquals(1, FtmsCatalogHook.ftmsIconSizePx(-2f))
        assertEquals(1, FtmsCatalogHook.ftmsIconSizePx(Float.NaN))
        assertEquals(1, FtmsCatalogHook.ftmsIconSizePx(Float.POSITIVE_INFINITY))
    }
}
