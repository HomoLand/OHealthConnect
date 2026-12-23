package io.github.homoland.ohealthconnect.hook.oppo

import java.security.MessageDigest

internal object OppoAccount {
    fun manager(cl: ClassLoader): Any {
        val gateway = cl.loadClass(OppoHostContract.ACCOUNT_GATEWAY)
        return gateway.getMethod(OppoHostContract.ACCOUNT_GATEWAY_METHOD).invoke(null) ?: error("OPPO account unavailable")
    }

    fun key(cl: ClassLoader): String {
        val manager = manager(cl)
        val id = OppoReflect.call(manager, "getSsoid") as? String
        check(!id.isNullOrBlank()) { "OPPO account is not signed in" }
        return hashSsoid(id)
    }

    fun hashSsoid(ssoid: String): String {
        check(ssoid.isNotBlank()) { "OPPO account is not signed in" }
        return MessageDigest.getInstance("SHA-256")
            .digest(ssoid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
