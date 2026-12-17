package io.github.homoland.ohealthconnect

import android.content.Intent
import android.os.Build
import android.os.Parcelable

/**
 * Safe wrapper around `Intent.getParcelableExtra(String, Class)` that defers the typed overload
 * to Android 14+ (API 34) to avoid Android 13 (API 33) framework bugs (AOSP b/240585930),
 * and guards against malformed/mismatched extras from external senders.
 */
internal fun <T : Parcelable> Intent.getParcelableExtraCompat(name: String, clazz: Class<T>): T? =
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            getParcelableExtra(name, clazz)
        } else {
            @Suppress("DEPRECATION")
            val raw = getParcelableExtra<Parcelable>(name)
            if (clazz.isInstance(raw)) clazz.cast(raw) else null
        }
    }.getOrNull()
