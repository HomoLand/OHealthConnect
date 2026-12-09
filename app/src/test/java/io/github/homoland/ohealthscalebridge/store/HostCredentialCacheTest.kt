package io.github.homoland.ohealthscalebridge.store

import android.content.ContextWrapper
import android.content.SharedPreferences
import io.github.homoland.ohealthscalebridge.BridgeConstants
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthscalebridge.xiaomi.EcoCredentialResult
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import javax.crypto.spec.SecretKeySpec

class HostCredentialCacheTest {
    private val values = mutableMapOf<String, String>()
    private val context = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
                when (method.name) {
                    "putString" -> {
                        values[args!![0] as String] = args[1] as String
                        editor
                    }
                    "remove" -> {
                        values.remove(args!![0])
                        editor
                    }
                    "clear" -> {
                        values.clear()
                        editor
                    }
                    "commit" -> true
                    else -> editor
                }
            } as SharedPreferences.Editor
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "edit" -> editor
                    "getString" -> values[args!![0]] ?: args[1]
                    else -> null
                }
            } as SharedPreferences
        }
    }

    private fun cache() = HostCredentialCache(context) {
        SecretKeySpec(ByteArray(16) { (it + 7).toByte() }, "AES")
    }

    private val token = ByteArray(16) { (it * 3 + 1).toByte() }
    private val beaconKey = ByteArray(16) { (it * 5 + 3).toByte() }
    private val mac = "AA:BB:CC:DD:EE:FF"

    @Test
    fun ecoAndBeaconRoundTripWithAccountIsolation() {
        val eco = EcoCredentialResult(
            token = token.copyOf(),
            userId = "user-123",
            isOwner = false,
            did = "did-456",
            chipseaLibPath = "/data/app/com.mi.health/lib/arm64/libchipsea_bias_v432.so",
        )
        cache().putEco("oppo-A", mac, eco)
        cache().putBeaconKey("oppo-A", mac, XiaomiModels.S400_PRO, beaconKey)
        assertFalse(values.values.any { it.contains("user-123") || it.contains("did-456") })

        val loadedEco = cache().getEco("oppo-A", mac.lowercase())!!
        assertArrayEquals(token, loadedEco.token)
        assertEquals("user-123", loadedEco.userId)
        assertFalse(loadedEco.isOwner)
        assertEquals("did-456", loadedEco.did)

        val loadedBeacon = cache().getBeaconKey("oppo-A", mac.lowercase(), XiaomiModels.S400_PRO)!!
        assertArrayEquals(beaconKey, loadedBeacon)
        assertNull(cache().getBeaconKey("oppo-A", mac, XiaomiModels.S400))
        assertNull(cache().getEco("oppo-B", mac))

        cache().remove("oppo-A", mac)
        assertNull(cache().getEco("oppo-A", mac))
        assertNull(cache().getBeaconKey("oppo-A", mac, XiaomiModels.S400_PRO))
    }

    @Test
    fun tamperedCiphertextEvictsEntry() {
        cache().putEco("oppo-A", mac, EcoCredentialResult(token.copyOf(), "user-123", true, "did-456", null))
        val entryKey = values.keys.single()
        values[entryKey] = values.getValue(entryKey).dropLast(5) + "AAAAA"
        assertNull(cache().getEco("oppo-A", mac))
        assertTrue(values.isEmpty())
    }

    @Test
    fun bridgeBindingStoreNormalizesAccountsAndModels() {
        val setValues = mutableMapOf<String, Set<String>>()
        lateinit var prefs: SharedPreferences
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putStringSet" -> {
                    @Suppress("UNCHECKED_CAST")
                    setValues[args!![0] as String] = (args[1] as Set<String>).toSet()
                    editor
                }
                "apply" -> null
                "commit" -> true
                else -> editor
            }
        } as SharedPreferences.Editor
        prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getStringSet" -> setValues[args!![0]] ?: args[1]
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
        val ctx = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }
        val second = "AA:BB:CC:DD:EE:00"
        BridgeBindingStore.add(ctx, "account-A", mac.lowercase(), BridgeConstants.AFU_MODEL)
        BridgeBindingStore.add(ctx, "account-A", second, XiaomiModels.S400_PRO.lowercase())
        assertEquals(BridgeConstants.AFU_MODEL, BridgeBindingStore.model(ctx, "account-A", mac))
        assertEquals(XiaomiModels.S400_PRO, BridgeBindingStore.model(ctx, "account-A", second))
        assertNull(BridgeBindingStore.model(ctx, "account-B", second))
        BridgeBindingStore.remove(ctx, "account-A", mac)
        assertFalse(BridgeBindingStore.contains(ctx, "account-A", mac))
        assertEquals(XiaomiModels.S400_PRO, BridgeBindingStore.model(ctx, "account-A", second))
    }
}
