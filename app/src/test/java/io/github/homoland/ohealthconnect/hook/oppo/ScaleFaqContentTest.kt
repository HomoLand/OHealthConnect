package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScaleFaqContentTest {
    @Test
    fun buildSectionsReturnsEmptyWhenNoDevicesBound() {
        assertTrue(ScaleFaqContent.buildSections(emptyList()).isEmpty())
    }

    @Test
    fun buildSectionsDeduplicatesModelsWithoutUnrelatedSections() {
        val sections = ScaleFaqContent.buildSections(
            listOf(XiaomiModels.MS3001, "xiaomi-ms3001", XiaomiModels.S400_PRO, BridgeConstants.AFU_MODEL),
        )
        assertEquals(3, sections.size)
        assertTrue(sections[0].title.contains("小米八电极体脂秤"))
        assertTrue(sections[1].title.contains("S400 Pro"))
        assertTrue(sections[2].title.contains("薄荷健康 B1"))
        assertFalse(sections.any { it.paragraphs.any { p -> p.contains("Health Connect") } })
    }

    @Test
    fun rewriteNativeFaqTextPatchesStep4AndBooheeLabelWhenXiaomiBound() {
        val step4 = ScaleFaqContent.rewriteNativeFaqText(
            original = "4.在App发起 “上秤测量” 后，再进行称重。",
            hasBridgedScales = true,
            hasXiaomiScales = true,
        )
        assertEquals("4. 打开 OPPO 健康前台后直接上秤，或先在 App 发起“上秤测量”后再称重。", step4)

        val label = ScaleFaqContent.rewriteNativeFaqText(
            original = "若薄荷健康体脂秤无法连接，请检查蓝牙开关。",
            hasBridgedScales = true,
            hasXiaomiScales = true,
        )
        assertEquals("若已绑定的体脂秤无法连接，请检查蓝牙开关。", label)

        assertNull(
            ScaleFaqContent.rewriteNativeFaqText(
                original = "若薄荷健康体脂秤无法连接，请检查蓝牙开关。",
                hasBridgedScales = true,
                hasXiaomiScales = false,
            ),
        )

        assertEquals(
            "Check your paired body fat scale battery.",
            ScaleFaqContent.rewriteNativeFaqText(
                original = "Check Boohee Health Smart Bodyfat Scale battery.",
                hasBridgedScales = true,
                hasXiaomiScales = true,
            ),
        )
    }
}
