package io.github.homoland.ohealthconnect.store

import android.content.Context
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.device.DeviceRegistry

/** Account-scoped model routing for bridged scales. */
object BridgeBindingStore {
    private const val PREFS = "ohealth_device_bridge"
    private val storeLock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(account: String) = "bridge_bound_v3_$account"

    fun normalize(mac: String): String = BridgeFormat.normalizeMacKey(mac)

    fun devices(context: Context, account: String): Map<String, String> = synchronized(storeLock) {
        val result = linkedMapOf<String, String>()
        prefs(context).getStringSet(key(account), emptySet()).orEmpty().forEach { entry ->
            val parts = entry.split('|')
            if (parts.size == 2) {
                val resolved = DeviceRegistry.byModel(parts[0]) ?: return@forEach
                result[normalize(parts[1])] = resolved.model
            }
        }
        result
    }

    fun model(context: Context, account: String, mac: String?): String? =
        mac?.let { devices(context, account)[normalize(it)] }

    fun contains(context: Context, account: String, mac: String?): Boolean =
        model(context, account, mac) != null

    fun add(context: Context, account: String, mac: String, model: String): Unit = synchronized(storeLock) {
        val driver = requireNotNull(DeviceRegistry.byModel(model))
        val updated = devices(context, account).toMutableMap().apply {
            put(normalize(mac), driver.model)
        }
        prefs(context).edit()
            .putStringSet(key(account), updated.map { "${it.value}|${it.key}" }.toSet())
            .commit()
    }

    fun remove(context: Context, account: String, mac: String): Unit = synchronized(storeLock) {
        val updated = devices(context, account).toMutableMap().apply {
            remove(normalize(mac))
        }
        prefs(context).edit()
            .putStringSet(key(account), updated.map { "${it.value}|${it.key}" }.toSet())
            .commit()
    }
}
