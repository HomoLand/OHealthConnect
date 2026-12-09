package io.github.homoland.ohealthscalebridge.hook.oppo

import java.security.MessageDigest

internal object OppoAccount {
    fun manager(cl: ClassLoader): Any {
        val gateway = cl.loadClass(OppoHostContract.ACCOUNT_GATEWAY)
        return gateway.getMethod("o").invoke(null) ?: error("OPPO account unavailable")
    }

    fun key(cl: ClassLoader): String {
        val manager = manager(cl)
        val id = OppoReflect.call(manager, "getSsoid") as? String
        check(!id.isNullOrBlank()) { "OPPO account is not signed in" }
        return MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
