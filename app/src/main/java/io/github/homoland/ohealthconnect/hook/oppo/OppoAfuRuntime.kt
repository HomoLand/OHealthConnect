package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** One OPPO manager owns the bridge transport; tickets reject callbacks after cancel/account change. */
internal object OppoAfuRuntime {
    class Ticket(val account: String, val mac: String? = null, val model: String = BridgeConstants.AFU_MODEL) {
        @Volatile var active = true
        @Volatile var preparing = false
        @Volatile var cancelScan: (() -> Unit)? = null
        @Volatile var gaveUp = false
        fun valid(cl: ClassLoader): Boolean {
            if (!active) return false
            val matches = try { OppoAccount.key(cl) == account } catch (_: Exception) { false }
            if (!matches) cancel()
            return matches
        }
        fun cancel() {
            active = false
            cancelScan?.invoke()
            cancelScan = null
            mac?.let { DeviceRegistry.byModel(model)?.disconnect(it) }
        }
    }

    val scans: MutableMap<Any, Ticket> = Collections.synchronizedMap(WeakHashMap())
    @Volatile var bind: Ticket? = null
    @Volatile var measure: Ticket? = null
    @Volatile var background: Ticket? = null
    val backgrounds = ConcurrentHashMap<String, Ticket>()

    fun backgroundTicket(mac: String): Ticket? =
        backgrounds[BridgeFormat.normalizeMacKey(mac)]
            ?: background?.takeIf { it.mac.equals(mac, ignoreCase = true) }

    fun allBackgroundTickets(): List<Ticket> {
        val list = LinkedHashMap<Ticket, Unit>()
        background?.let { list[it] = Unit }
        backgrounds.values.forEach { list[it] = Unit }
        return list.keys.toList()
    }

    fun pruneStaleMeasure() {
        val current = measure ?: return
        if (current.preparing) return
        val hasSession = current.mac?.let { DeviceRegistry.byModel(current.model)?.hasSession(it) } == true
        if (!hasSession) {
            current.active = false
            measure = null
        }
    }

    fun hasActiveForegroundFlow(): Boolean {
        pruneStaleMeasure()
        val anyScanActive = synchronized(scans) { scans.values.any { it.active } }
        return measure?.active == true || bind?.active == true || anyScanActive
    }

    fun resolveBhDeviceManager(cl: ClassLoader): Any? = runCatching {
        val managerClass = cl.loadClass(OppoHostContract.BH_DEVICE_MANAGER)
        val companion = managerClass.getField("Companion").get(null) ?: return null
        OppoReflect.call(companion, "a")
    }.getOrNull()

    fun stopBind() { bind?.cancel(); bind = null }
    fun stopMeasure() { measure?.cancel(); measure = null }
    fun stopBackground() {
        val snapshot = allBackgroundTickets()
        backgrounds.clear()
        background = null
        snapshot.forEach(Ticket::cancel)
    }
    fun stopAll() {
        val snapshot = synchronized(scans) {
            val list = scans.values.toList()
            scans.clear()
            list
        }
        snapshot.forEach(Ticket::cancel)
        stopBind(); stopMeasure(); stopBackground()
    }
}
