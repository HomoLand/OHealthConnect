package io.github.homoland.ohealthconnect.hook.ftms

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsAdvertInfo
import io.github.homoland.ohealthconnect.device.ftms.FtmsAdvertParser
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineType
import io.github.homoland.ohealthconnect.device.ftms.FtmsQrTarget
import io.github.homoland.ohealthconnect.device.ftms.FtmsSampleAggregator
import io.github.homoland.ohealthconnect.device.ftms.FtmsSessionSummary
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Coordinates ephemeral scan selections, active FTMS workout aggregators, and post-stop persistence summaries. */
object FtmsSessionRuntime {
    private const val SNAPSHOT_TTL_MS = 5 * 60_000L

    private data class SnapshotEntry(val summary: FtmsSessionSummary, val createdAtMs: Long)

    private val discovered = ConcurrentHashMap<String, FtmsAdvertInfo>()
    private val selectedTypes = ConcurrentHashMap<String, FtmsMachineType>()
    private val completedSnapshots = ConcurrentHashMap<String, SnapshotEntry>()

    @Volatile
    private var activeAggregator: FtmsSampleAggregator? = null

    @Volatile
    private var lastSummary: SnapshotEntry? = null

    fun onDiscovered(info: FtmsAdvertInfo) {
        discovered[info.mac] = info
        if (info.machineType != FtmsMachineType.UNKNOWN) {
            selectedTypes[info.mac] = info.machineType
        }
    }

    fun isDiscovered(mac: String?): Boolean {
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: return false
        return discovered.containsKey(norm)
    }

    fun advertInfo(mac: String?): FtmsAdvertInfo? =
        FtmsAdvertParser.normalizeMac(mac)?.let { discovered[it] }

    fun sortedDiscovered(): List<FtmsAdvertInfo> =
        discovered.values.sortedByDescending { it.rssi }

    fun selectDevice(mac: String, info: FtmsAdvertInfo) {
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: return
        discovered[norm] = info
        if (info.machineType != FtmsMachineType.UNKNOWN) {
            selectedTypes[norm] = info.machineType
        }
    }

    fun selectQrTarget(target: FtmsQrTarget) {
        selectedTypes[target.mac] = target.machineTypeHint ?: FtmsMachineType.UNKNOWN
    }

    fun machineTypeHint(mac: String?): FtmsMachineType? =
        FtmsAdvertParser.normalizeMac(mac)?.let { selectedTypes[it] }

    fun isKnownOrActiveFtms(mac: String?): Boolean {
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: return false
        return discovered.containsKey(norm) ||
            selectedTypes.containsKey(norm) ||
            activeAggregator?.mac == norm
    }

    @Synchronized
    fun startSession(mac: String, resolvedType: FtmsMachineType): FtmsSampleAggregator {
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: mac.uppercase(Locale.US)
        val effectiveType = if (resolvedType != FtmsMachineType.UNKNOWN) {
            resolvedType
        } else {
            selectedTypes[norm] ?: FtmsMachineType.TREADMILL
        }
        val aggregator = FtmsSampleAggregator(norm, effectiveType)
        activeAggregator = aggregator
        BridgeLog.i("ftms session started: type=${effectiveType.name} mac=${BridgeLog.maskedMac(norm)}")
        return aggregator
    }

    fun currentAggregator(mac: String? = null): FtmsSampleAggregator? {
        val current = activeAggregator ?: return null
        if (mac.isNullOrBlank()) return current
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: mac.uppercase(Locale.US)
        return if (current.mac == norm) current else null
    }

    @Synchronized
    fun finishAndSnapshot(mac: String?): FtmsSessionSummary? {
        val current = activeAggregator ?: return null
        if (!mac.isNullOrBlank()) {
            val norm = FtmsAdvertParser.normalizeMac(mac) ?: mac.uppercase(Locale.US)
            if (current.mac != norm) {
                BridgeLog.i("ftms snapshot mac mismatch: active=${BridgeLog.maskedMac(current.mac)} stop=${BridgeLog.maskedMac(norm)}")
            }
        }
        val summary = current.snapshotSummary()
        activeAggregator = null
        val entry = SnapshotEntry(summary, System.currentTimeMillis())
        lastSummary = entry
        completedSnapshots[summary.mac] = entry
        completedSnapshots[md5Hex(summary.mac)] = entry
        pruneExpired(entry.createdAtMs)
        return summary
    }

    fun findSnapshot(deviceUniqueIdOrMac: String?): FtmsSessionSummary? {
        val now = System.currentTimeMillis()
        activeAggregator?.let { agg ->
            if (deviceUniqueIdOrMac.isNullOrBlank() ||
                agg.mac.equals(deviceUniqueIdOrMac, ignoreCase = true) ||
                md5Hex(agg.mac).equals(deviceUniqueIdOrMac, ignoreCase = true)
            ) {
                return agg.snapshotSummary()
            }
        }
        if (!deviceUniqueIdOrMac.isNullOrBlank()) {
            completedSnapshots[deviceUniqueIdOrMac]?.takeIf { now - it.createdAtMs <= SNAPSHOT_TTL_MS }?.let {
                return it.summary
            }
            FtmsAdvertParser.normalizeMac(deviceUniqueIdOrMac)?.let { norm ->
                completedSnapshots[norm]?.takeIf { now - it.createdAtMs <= SNAPSHOT_TTL_MS }?.let {
                    return it.summary
                }
            }
        }
        return lastSummary?.takeIf { now - it.createdAtMs <= SNAPSHOT_TTL_MS }?.summary
    }

    fun launchTreadmillConnection(context: Context, mac: String) {
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: mac.uppercase(Locale.US)
        val cl = context.classLoader
        val targetClass = cl.loadClass(OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY)
        val intent = Intent(context, targetClass).apply {
            putExtra("currentMac", norm)
            putExtra("keeprun", true)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        BridgeLog.i("ftms launching connection mac=${BridgeLog.maskedMac(norm)}")
    }

    fun launchQrScanner(activity: Activity) {
        val captureClass = activity.classLoader.loadClass(OppoHostContract.CAPTURE_ACTIVITY)
        val intent = Intent(activity, captureClass).apply {
            putExtra("SPORT_RUN_MODE", 10)
            putExtra("TREADMILL_TYPE", io.github.homoland.ohealthconnect.device.ftms.FtmsUuids.FTMS_GENERIC_MODEL)
            putIntegerArrayListExtra("device_type_list", arrayListOf(6))
        }
        activity.startActivity(intent)
    }

    fun launchFtmsScanner(context: Context) {
        val cl = context.classLoader
        val deviceListClass = cl.loadClass(OppoHostContract.DEVICE_LIST_ACTIVITY)
        val intent = Intent(context, deviceListClass).apply {
            putExtra("SPORT_RUN_MODE", 10)
            putExtra("TREADMILL_TYPE", io.github.homoland.ohealthconnect.device.ftms.FtmsUuids.FTMS_GENERIC_MODEL)
            putIntegerArrayListExtra("device_type_list", arrayListOf(6))
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        BridgeLog.i("ftms launching BLE scanner activity")
    }

    private fun md5Hex(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun pruneExpired(nowMs: Long) {
        val it = completedSnapshots.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.createdAtMs > SNAPSHOT_TTL_MS) {
                it.remove()
            }
        }
    }
}
