package io.github.homoland.ohealthconnect.hook.ftms

import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class WatchHrBridgeTest {
    @Before
    fun setUp() {
        WatchHrBridge.resetForTest()
    }

    @Test
    fun sportCastTakesPrecedenceOverPassiveStoreUntilExpired() {
        val baseMs = 1_000_000L
        WatchHrBridge.onRemoteWatchHr(118, baseMs, WatchHrBridge.SOURCE_PASSIVE_STORE)
        assertEquals(118, WatchHrBridge.latestHrBpm(baseMs + 200_000L))

        WatchHrBridge.onRemoteWatchHr(142, baseMs + 201_000L, WatchHrBridge.SOURCE_SPORT_CAST)
        assertEquals(142, WatchHrBridge.latestHrBpm(baseMs + 205_000L))

        // After 15s Sport Cast TTL expires, falls back to passive store within 5-minute TTL
        assertEquals(118, WatchHrBridge.latestHrBpm(baseMs + 220_000L))

        // After 5-minute passive store TTL expires, returns null
        assertNull(WatchHrBridge.latestHrBpm(baseMs + 305_000L))
    }

    @Test
    fun invalidHeartRateReadingsAreIgnored() {
        val now = 2_000_000L
        WatchHrBridge.onRemoteWatchHr(20, now, WatchHrBridge.SOURCE_SPORT_CAST)
        WatchHrBridge.onRemoteWatchHr(250, now, WatchHrBridge.SOURCE_PASSIVE_STORE)
        assertNull(WatchHrBridge.latestHrBpm(now))
    }
}
