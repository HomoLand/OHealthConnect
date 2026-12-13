package io.github.homoland.ohealthconnect.xiaomi

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.homoland.ohealthconnect.BridgeFormat
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class MiCredential(val device: MiCloudDevice, val key: ByteArray, val identity: String)

internal class MiCredentialStore(context: Context, private val keySource: (() -> SecretKey)? = null) {
    private val prefs = context.getSharedPreferences("xiaomi_credentials", Context.MODE_PRIVATE)
    private fun key(account: String, mac: String): String {
        val normMac = BridgeFormat.normalizeMacKey(mac)
        return MessageDigest.getInstance("SHA-256").digest("$account:$normMac".toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private fun secret(): SecretKey = synchronized(keyLock) {
        keySource?.let { return@synchronized it() }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("xiaomi_ble_keys", null) as? SecretKey)?.let { return@synchronized it }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("xiaomi_ble_keys", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun put(account: String, credential: MiCredential) = synchronized(storeLock) {
        val d = credential.device
        val json = JSONObject().put("did", d.did).put("mac", d.mac).put("name", d.name).put("model", d.model)
            .put("identity", credential.identity).put("key", Base64.getEncoder().encodeToString(credential.key)).toString().toByteArray()
        val storageKey = key(account, d.mac)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()); updateAAD(storageKey.toByteArray()) }
        val encrypted = try { cipher.doFinal(json) } finally { json.fill(0) }
        check(prefs.edit().putString(storageKey, Base64.getEncoder().encodeToString(cipher.iv + encrypted)).commit()) { "无法保存体脂秤凭证" }
    }
    fun get(account: String, mac: String, identity: String): MiCredential? = synchronized(storeLock) {
        val storageKey = key(account, mac)
        val stored = prefs.getString(storageKey, null) ?: return null
        try {
            val data = Base64.getDecoder().decode(stored)
            if (data.size <= 12) {
                remove(account, mac)
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, data.copyOfRange(0, 12))); updateAAD(storageKey.toByteArray())
            }
            val bytes = cipher.doFinal(data.copyOfRange(12, data.size))
            val json = try { JSONObject(String(bytes, Charsets.UTF_8)) } finally { bytes.fill(0) }
            val storedIdentity = json.getString("identity")
            if (storedIdentity != identity) {
                // Never let a Mi Home identity check delete a Mi Fitness credential or vice versa.
                if (storedIdentity != IDENTITY_MI_FITNESS && identity != IDENTITY_MI_FITNESS) {
                    remove(account, mac)
                }
                return null
            }
            return MiCredential(MiCloudDevice(json.getString("did"), json.getString("mac"), json.getString("name"), json.getString("model")), Base64.getDecoder().decode(json.getString("key")), identity)
        } catch (err: Exception) {
            if (isPermanentCryptoError(err)) remove(account, mac)
            return null
        }
    }

    private fun isPermanentCryptoError(err: Throwable): Boolean =
        err is IllegalArgumentException ||
            err is org.json.JSONException ||
            err is javax.crypto.AEADBadTagException ||
            err is javax.crypto.IllegalBlockSizeException ||
            err is javax.crypto.BadPaddingException
    fun invalidateIdentity(identity: String) = synchronized(storeLock) {
        val previous = prefs.getString(KEY_ACTIVE_IDENTITY, null)
        if (previous != null && previous != identity) clearMiHome()
        check(prefs.edit().putString(KEY_ACTIVE_IDENTITY, identity).commit()) { "无法更新体脂秤凭证关联" }
    }
    fun clearMiHome() = synchronized(storeLock) {
        val edit = prefs.edit().remove(KEY_ACTIVE_IDENTITY)
        for ((storageKey, value) in prefs.all) {
            if (storageKey == KEY_ACTIVE_IDENTITY) continue
            val encoded = value as? String
            if (encoded == null) {
                edit.remove(storageKey)
                continue
            }
            try {
                val data = Base64.getDecoder().decode(encoded)
                if (data.size <= 12) {
                    edit.remove(storageKey)
                    continue
                }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
                    updateAAD(storageKey.toByteArray())
                }
                val bytes = cipher.doFinal(data.copyOfRange(12, data.size))
                val storedIdentity = try {
                    JSONObject(String(bytes, Charsets.UTF_8)).optString("identity")
                } finally {
                    bytes.fill(0)
                }
                if (storedIdentity != IDENTITY_MI_FITNESS) {
                    edit.remove(storageKey)
                }
            } catch (err: Exception) {
                if (isPermanentCryptoError(err)) {
                    edit.remove(storageKey)
                }
            }
        }
        check(edit.commit())
    }
    fun clear() = synchronized(storeLock) { check(prefs.edit().clear().commit()) }
    fun remove(account: String, mac: String) = synchronized(storeLock) { check(prefs.edit().remove(key(account, mac)).commit()) }
    companion object {
        const val IDENTITY_MI_FITNESS = "mifitness"
        private const val KEY_ACTIVE_IDENTITY = "active_identity"
        private val keyLock = Any()
        private val storeLock = Any()
    }
}
