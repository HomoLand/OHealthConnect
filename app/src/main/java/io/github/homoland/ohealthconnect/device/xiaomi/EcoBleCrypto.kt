package io.github.homoland.ohealthconnect.device.xiaomi

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Deliberately not a data class so generated toString()/copy() never expose session keys. */
internal class EcoSessionKeys(
    val deviceKey: ByteArray,
    val appKey: ByteArray,
    val deviceIV: ByteArray,
    val appIV: ByteArray,
) {
    fun wipe() {
        deviceKey.fill(0)
        appKey.fill(0)
        deviceIV.fill(0)
        appIV.fill(0)
    }
}

internal object EcoBleCrypto {
    private val AUTH_INFO = "miwear-auth".toByteArray(Charsets.UTF_8)
    private val ZERO_SALT = ByteArray(32)
    private val RNG = SecureRandom()

    fun randomBytes(length: Int = 16): ByteArray = ByteArray(length).also(RNG::nextBytes)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (key.isEmpty()) ZERO_SALT else key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** RFC 5869 HKDF-HMAC-SHA256. */
    fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, outputLen: Int): ByteArray {
        require(outputLen in 1..255 * 32)
        val prk = hmacSha256(if (salt.isEmpty()) ZERO_SALT else salt, ikm)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(outputLen)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < outputLen) {
            mac.reset()
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copy = minOf(t.size, outputLen - offset)
            System.arraycopy(t, 0, out, offset, copy)
            offset += copy
            counter++
        }
        prk.fill(0)
        t.fill(0)
        return out
    }

    fun deriveSessionKeys(token: ByteArray, randomApp: ByteArray, randomDevice: ByteArray): EcoSessionKeys {
        require(token.size == 16 && randomApp.size == 16 && randomDevice.size == 16)
        val salt = randomApp + randomDevice
        val okm = hkdfSha256(salt, token, AUTH_INFO, 64)
        return try {
            EcoSessionKeys(
                deviceKey = okm.copyOfRange(0, 16),
                appKey = okm.copyOfRange(16, 32),
                deviceIV = okm.copyOfRange(32, 36),
                appIV = okm.copyOfRange(36, 40),
            )
        } finally {
            okm.fill(0)
        }
    }

    fun buildNonce(iv4: ByteArray, counter32: Long = 0L): ByteArray {
        require(iv4.size == 4)
        val nonce = ByteArray(12)
        System.arraycopy(iv4, 0, nonce, 0, 4)
        nonce[8] = (counter32 and 0xFF).toByte()
        nonce[9] = ((counter32 ushr 8) and 0xFF).toByte()
        nonce[10] = ((counter32 ushr 16) and 0xFF).toByte()
        nonce[11] = ((counter32 ushr 24) and 0xFF).toByte()
        return nonce
    }

    fun aesCcmEncrypt(key: ByteArray, nonce12: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == 16 && nonce12.size == 12)
        val ccm = CCMBlockCipher.newInstance(AESEngine.newInstance())
        ccm.init(true, AEADParameters(KeyParameter(key), 32, nonce12, null))
        val out = ByteArray(ccm.getOutputSize(plaintext.size))
        val len = ccm.processBytes(plaintext, 0, plaintext.size, out, 0)
        val total = len + ccm.doFinal(out, len)
        return out.copyOf(total)
    }

    fun aesCcmDecrypt(key: ByteArray, nonce12: ByteArray, ciphertextWithTag4: ByteArray): ByteArray? {
        if (key.size != 16 || nonce12.size != 12 || ciphertextWithTag4.size < 4) return null
        return try {
            val ccm = CCMBlockCipher.newInstance(AESEngine.newInstance())
            ccm.init(false, AEADParameters(KeyParameter(key), 32, nonce12, null))
            val out = ByteArray(ccm.getOutputSize(ciphertextWithTag4.size))
            val len = ccm.processBytes(ciphertextWithTag4, 0, ciphertextWithTag4.size, out, 0)
            val total = len + ccm.doFinal(out, len)
            out.copyOf(total)
        } catch (_: Exception) {
            null
        }
    }

    fun encryptDataPacket(keys: EcoSessionKeys, counter32: Long, plaintext: ByteArray): ByteArray {
        val nonce = buildNonce(keys.appIV, counter32)
        val encrypted = aesCcmEncrypt(keys.appKey, nonce, plaintext)
        return byteArrayOf(
            (counter32 and 0xFF).toByte(),
            ((counter32 ushr 8) and 0xFF).toByte(),
        ) + encrypted
    }

    fun decryptDataPacket(keys: EcoSessionKeys, payload: ByteArray): ByteArray? =
        aesCcmDecrypt(keys.deviceKey, buildNonce(keys.deviceIV, 0L), payload)
}
