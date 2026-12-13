package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeConstants
import org.junit.Assert.assertEquals
import org.junit.Test

class HookProcessPolicyTest {
    @Test
    fun classifiesOppoHealthProcessesAccurately() {
        assertEquals(
            HookProcessPolicy.ProcessRole.MAIN,
            HookProcessPolicy.classify(BridgeConstants.TARGET_PACKAGE),
        )
        assertEquals(
            HookProcessPolicy.ProcessRole.MAIN,
            HookProcessPolicy.classify(null),
        )
        assertEquals(
            HookProcessPolicy.ProcessRole.MAIN,
            HookProcessPolicy.classify(""),
        )
        assertEquals(
            HookProcessPolicy.ProcessRole.SPORT_DAEMON,
            HookProcessPolicy.classify("${BridgeConstants.TARGET_PACKAGE}:SportDaemonService"),
        )
        assertEquals(
            HookProcessPolicy.ProcessRole.TRANSPORT,
            HookProcessPolicy.classify("${BridgeConstants.TARGET_PACKAGE}:transport"),
        )
        assertEquals(
            HookProcessPolicy.ProcessRole.AUXILIARY,
            HookProcessPolicy.classify("${BridgeConstants.TARGET_PACKAGE}:once"),
        )
        assertEquals(
            HookProcessPolicy.ProcessRole.AUXILIARY,
            HookProcessPolicy.classify("${BridgeConstants.TARGET_PACKAGE}:pushservice"),
        )
    }
}
