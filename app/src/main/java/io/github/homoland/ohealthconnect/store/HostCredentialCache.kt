package io.github.homoland.ohealthconnect.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.xiaomi.EcoCredentialResult
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted host-local cache inside OPPO Health for both Mi Fitness Eco BLE credentials
 * and Mi Home MiBeacon bind keys. Prevents ColorOS AppStartupManager background ContentProvider
 * startup blocks from breaking measurement on bridged Xiaomi scales.
 */
internal class HostCredentialCache(
    context: Context,
    private val keySource: (() -> SecretKey)? = null,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun storageKey(kind: String, account: String, mac: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$kind:$account:${BridgeFormat.normalizeMacKey(mac)}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun secret(): SecretKey = synchronized(keyLock) {
        keySource?.let { return@synchronized it() }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    private fun encryptAndPut(key: String, payloadObj: JSONObject) {
        val plaintext = payloadObj.toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, secret())
            updateAAD(key.toByteArray(Charsets.UTF_8))
        }
        val encrypted = try {
            cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        check(
            prefs.edit()
                .putString(key, Base64.getEncoder().encodeToString(cipher.iv + encrypted))
                .commit(),
        ) { "无法保存本地体脂秤凭证" }
    }

    private fun getAndDecrypt(key: String): JSONObject? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            val data = Base64.getDecoder().decode(stored)
            if (data.size <= 12) {
                prefs.edit().remove(key).commit()
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
                updateAAD(key.toByteArray(Charsets.UTF_8))
            }
            val bytes = cipher.doFinal(data.copyOfRange(12, data.size))
            try {
                JSONObject(String(bytes, Charsets.UTF_8))
            } finally {
                bytes.fill(0)
            }
        } catch (err: Exception) {
            if (isPermanentCryptoError(err)) {
                prefs.edit().remove(key).commit()
            }
            null
        }
    }

    private fun isPermanentCryptoError(err: Throwable): Boolean =
        err is IllegalArgumentException ||
            err is org.json.JSONException ||
            err is javax.crypto.AEADBadTagException ||
            err is javax.crypto.IllegalBlockSizeException ||
            err is javax.crypto.BadPaddingException

    fun putEco(account: String, mac: String, credential: EcoCredentialResult) = synchronized(storeLock) {
        val obj = JSONObject()
            .put("token", Base64.getEncoder().encodeToString(credential.token))
            .put("userId", credential.userId)
            .put("isOwner", credential.isOwner)
            .put("did", credential.did)
        credential.fallbackToken?.takeIf { it.isNotEmpty() }?.let {
            obj.put("fallbackToken", Base64.getEncoder().encodeToString(it))
        }
        credential.chipseaLibPath?.takeIf { it.isNotEmpty() }?.let {
            obj.put("chipseaLibPath", it)
        }
        encryptAndPut(storageKey(KIND_ECO, account, mac), obj)
    }

    fun getEco(account: String, mac: String): EcoCredentialResult? = synchronized(storeLock) {
        val key = storageKey(KIND_ECO, account, mac)
        val json = getAndDecrypt(key) ?: return null
        return try {
            val token = Base64.getDecoder().decode(json.optString("token"))
            val userId = json.optString("userId")
            val did = json.optString("did")
            if (token.isEmpty() || userId.isEmpty() || did.isEmpty()) {
                token.fill(0)
                prefs.edit().remove(key).commit()
                return null
            }
            val isOwner = json.optBoolean("isOwner", true)
            val chipseaLibPath = json.optString("chipseaLibPath").takeIf { it.isNotEmpty() }
            val fallbackToken = json.optString("fallbackToken").takeIf { it.isNotEmpty() }?.let {
                runCatching { Base64.getDecoder().decode(it) }.getOrNull()?.takeIf { b -> b.size == 16 }
            }
            EcoCredentialResult(token.copyOf(), userId, isOwner, did, chipseaLibPath, fallbackToken).also {
                token.fill(0)
            }
        } catch (err: Exception) {
            if (isPermanentCryptoError(err)) {
                prefs.edit().remove(key).commit()
            }
            null
        }
    }

    fun putBeaconKey(account: String, mac: String, model: String, keyBytes: ByteArray) = synchronized(storeLock) {
        require(keyBytes.size == 16)
        val obj = JSONObject()
            .put("model", model)
            .put("key", Base64.getEncoder().encodeToString(keyBytes))
        encryptAndPut(storageKey(KIND_BEACON, account, mac), obj)
    }

    fun getBeaconKey(account: String, mac: String, model: String): ByteArray? = synchronized(storeLock) {
        val storageKey = storageKey(KIND_BEACON, account, mac)
        val json = getAndDecrypt(storageKey) ?: return null
        return try {
            if (json.optString("model") != model) return null
            val keyBytes = Base64.getDecoder().decode(json.optString("key"))
            if (keyBytes.size != 16) {
                keyBytes.fill(0)
                prefs.edit().remove(storageKey).commit()
                return null
            }
            keyBytes
        } catch (err: Exception) {
            if (isPermanentCryptoError(err)) {
                prefs.edit().remove(storageKey).commit()
            }
            null
        }
    }

    fun remove(account: String, mac: String) = synchronized(storeLock) {
        prefs.edit()
            .remove(storageKey(KIND_ECO, account, mac))
            .remove(storageKey(KIND_BEACON, account, mac))
            .commit()
    }

    companion object {
        private const val PREFS_NAME = "ohealth_scale_credentials"
        private const val KEYSTORE_ALIAS = "ohealth_scale_bridge_keys"
        private const val KIND_ECO = "eco"
        private const val KIND_BEACON = "beacon"
        private val keyLock = Any()
        private val storeLock = Any()

        fun putEco(context: Context, account: String, mac: String, credential: EcoCredentialResult) =
            HostCredentialCache(context).putEco(account, mac, credential)

        fun getEco(context: Context, account: String, mac: String): EcoCredentialResult? =
            HostCredentialCache(context).getEco(account, mac)

        fun putBeaconKey(context: Context, account: String, mac: String, model: String, key: ByteArray) =
            HostCredentialCache(context).putBeaconKey(account, mac, model, key)

        fun getBeaconKey(context: Context, account: String, mac: String, model: String): ByteArray? =
            HostCredentialCache(context).getBeaconKey(account, mac, model)

        fun remove(context: Context, account: String, mac: String) =
            HostCredentialCache(context).remove(account, mac)
    }
}
