package io.github.homoland.ohealthconnect.hook.oppo

import org.junit.Assert.assertEquals
import org.junit.Test

class OHealthConnectEntryHookTest {
    @Test
    fun findInsertionIndexPlacesEntryRightAboveHealthConnectOnce() {
        val keys = listOf(
            "DATA_SHARING_AUTHORIZATION",
            "HEALTH_CONNECT",
            "SPORT_DATA_IMPORT",
            "VERSION_UPDATE",
        )
        assertEquals(1, OHealthConnectEntryHook.findInsertionIndex(keys))

        val alreadyInjected = listOf(
            "DATA_SHARING_AUTHORIZATION",
            OHealthConnectEntryHook.INJECTED_ENTRY_KEY,
            "HEALTH_CONNECT",
            "SPORT_DATA_IMPORT",
        )
        assertEquals(-1, OHealthConnectEntryHook.findInsertionIndex(alreadyInjected))

        val noAnchor = listOf("PERSONAL_INFORMATION", "WEARABLE_MALL")
        assertEquals(-1, OHealthConnectEntryHook.findInsertionIndex(noAnchor))
        assertEquals(-1, OHealthConnectEntryHook.findInsertionIndex(emptyList()))
        assertEquals(-1, OHealthConnectEntryHook.findInsertionIndex(listOf(null, null)))
    }

    @Test
    fun injectIntoEntriesListMutatesMutableListAndCopiesUnmodifiableList() {
        val mutable = arrayListOf<Any?>("a", "b", "c")
        val afterMutable = OHealthConnectEntryHook.injectIntoEntriesList(mutable, 1, "X")
        assert(afterMutable === mutable)
        assertEquals(listOf("a", "X", "b", "c"), afterMutable)

        val unmodifiable = java.util.Collections.unmodifiableList(listOf<Any?>("a", "b", "c"))
        val afterCopy = OHealthConnectEntryHook.injectIntoEntriesList(unmodifiable, 1, "X")
        assert(afterCopy !== unmodifiable)
        assertEquals(listOf("a", "X", "b", "c"), afterCopy)
    }
}
