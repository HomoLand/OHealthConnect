package io.github.homoland.ohealthconnect.hook.ftms

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsAdvertInfo
import io.github.homoland.ohealthconnect.device.ftms.FtmsAdvertParser
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineType
import io.github.homoland.ohealthconnect.device.ftms.FtmsQrResolver
import io.github.homoland.ohealthconnect.device.ftms.FtmsQrTarget
import io.github.homoland.ohealthconnect.device.ftms.FtmsSampleAggregator
import io.github.homoland.ohealthconnect.device.ftms.FtmsSessionSummary
import io.github.homoland.ohealthconnect.device.ftms.FtmsTreadmillMode
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Coordinates ephemeral scan selections, active FTMS workout aggregators, and post-stop persistence summaries. */
object FtmsSessionRuntime {
    private const val SNAPSHOT_TTL_MS = 5 * 60_000L
    private const val QR_TARGET_TTL_MS = 10 * 60_000L
    private const val DISCOVERY_TTL_MS = 30 * 60_000L
    private const val MAX_PENDING_QR_TARGETS = 32
    private const val MAX_QR_TARGETS = 32
    private const val MAX_DISCOVERED = 128
    private const val QR_SCAN_TIMEOUT_MS = 8_000L
    private const val PENDING_QR_PREFIX = "QR_SCAN_"
    private const val TREADMILL_MODE_PREF = "ohealthconnect_ftms_prefs"
    private const val KEY_TREADMILL_MODE = "treadmill_sport_mode"

    interface QrScanHandle {
        fun cancel()
    }

    private data class SnapshotEntry(val summary: FtmsSessionSummary, val createdAtMs: Long)
    private data class DiscoveryStamp(val seenAtMs: Long, val seq: Long)
    private data class PendingQrEntry(val target: FtmsQrTarget, val createdAtMs: Long, val seq: Long)
    private data class QrTargetEntry(val target: FtmsQrTarget, val createdAtMs: Long, val seq: Long)

    private val entrySequence = AtomicLong(0L)
    private val discovered = ConcurrentHashMap<String, FtmsAdvertInfo>()
    private val discoveredAtMs = ConcurrentHashMap<String, DiscoveryStamp>()
    private val selectedTypes = ConcurrentHashMap<String, FtmsMachineType>()
    private val qrSelectedMacs = ConcurrentHashMap.newKeySet<String>()
    private val qrTargetsByMac = ConcurrentHashMap<String, QrTargetEntry>()
    private val pendingQrTargets = ConcurrentHashMap<String, PendingQrEntry>()
    private val consumedQrFallbackMacs = Collections.synchronizedSet(mutableSetOf<String>())
    private val completedSnapshots = ConcurrentHashMap<String, SnapshotEntry>()
    private val activeQrScanHandle = AtomicReference<QrScanHandle?>(null)

    @Volatile
    private var activeAggregator: FtmsSampleAggregator? = null

    @Volatile
    private var preferredTreadmillMode: FtmsTreadmillMode = FtmsTreadmillMode.INDOOR_RUN

    @Volatile
    private var treadmillModeLoaded = false

    fun loadPreferredTreadmillMode(context: Context?): FtmsTreadmillMode {
        if (!treadmillModeLoaded && context != null) {
            runCatching {
                val modeInt = context.getSharedPreferences(TREADMILL_MODE_PREF, Context.MODE_PRIVATE)
                    .getInt(KEY_TREADMILL_MODE, FtmsUuids.OPPO_INDOOR_RUN_SPORT_MODE)
                preferredTreadmillMode = FtmsTreadmillMode.fromSportMode(modeInt)
                treadmillModeLoaded = true
            }
        }
        return preferredTreadmillMode
    }

    fun selectedTreadmillMode(context: Context? = null): FtmsTreadmillMode =
        if (context != null) loadPreferredTreadmillMode(context) else preferredTreadmillMode

    fun setSelectedTreadmillMode(context: Context?, mode: FtmsTreadmillMode) {
        preferredTreadmillMode = mode
        treadmillModeLoaded = true
        context?.let {
            runCatching {
                it.getSharedPreferences(TREADMILL_MODE_PREF, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_TREADMILL_MODE, mode.sportMode)
                    .apply()
            }
        }
        activeAggregator?.takeIf { it.machineType == FtmsMachineType.TREADMILL }?.setTreadmillMode(mode)
        BridgeLog.i("ftms treadmill mode selected: ${mode.labelZh} (${mode.sportMode})")
    }

    fun onDiscovered(info: FtmsAdvertInfo) {
        val now = System.currentTimeMillis()
        discovered[info.mac] = info
        discoveredAtMs[info.mac] = DiscoveryStamp(now, entrySequence.incrementAndGet())
        if (info.machineType != FtmsMachineType.UNKNOWN) {
            selectedTypes[info.mac] = info.machineType
        }
        pruneDiscoveryMaps(now)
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
        val now = System.currentTimeMillis()
        discovered[norm] = info
        discoveredAtMs[norm] = DiscoveryStamp(now, entrySequence.incrementAndGet())
        if (info.machineType != FtmsMachineType.UNKNOWN) {
            selectedTypes[norm] = info.machineType
        }
        pruneDiscoveryMaps(now)
    }

    fun selectQrTarget(target: FtmsQrTarget) {
        val rawMac = target.mac ?: return
        val norm = FtmsAdvertParser.normalizeMac(rawMac) ?: rawMac.uppercase(Locale.US)
        val now = System.currentTimeMillis()
        qrSelectedMacs.add(norm)
        qrTargetsByMac[norm] = QrTargetEntry(target, now, entrySequence.incrementAndGet())
        consumedQrFallbackMacs.remove(norm)
        val hint = target.machineTypeHint
        if (hint != null && hint != FtmsMachineType.UNKNOWN) {
            selectedTypes[norm] = hint
        }
        pruneDiscoveryMaps(now)
    }

    fun registerPendingQrTarget(target: FtmsQrTarget): String {
        val now = System.currentTimeMillis()
        prunePendingQrTargets(now)
        val key = PENDING_QR_PREFIX + UUID.randomUUID().toString().replace("-", "").take(12).uppercase(Locale.US)
        pendingQrTargets[key] = PendingQrEntry(target, now, entrySequence.incrementAndGet())
        prunePendingQrTargets(now)
        return key
    }

    fun consumePendingQrTarget(key: String?): FtmsQrTarget? {
        val trimmed = key?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val now = System.currentTimeMillis()
        val entry = pendingQrTargets.remove(trimmed)
        prunePendingQrTargets(now)
        return entry?.takeIf { now - it.createdAtMs <= QR_TARGET_TTL_MS }?.target
    }

    fun hasPendingQrTarget(key: String?): Boolean {
        val trimmed = key?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val now = System.currentTimeMillis()
        prunePendingQrTargets(now)
        return pendingQrTargets[trimmed]?.let { now - it.createdAtMs <= QR_TARGET_TTL_MS } == true
    }

    fun isPendingQrToken(mac: String?): Boolean =
        mac?.trim()?.startsWith(PENDING_QR_PREFIX) == true

    /** Returns a valid resolved MAC from [managerMac] when [currentMac] is blank, a QR_SCAN token, or stale. */
    fun resolveEffectiveMac(currentMac: String?, managerMac: String?): String? {
        val normManager = FtmsAdvertParser.normalizeMac(managerMac)
        if (normManager != null && (
                currentMac.isNullOrBlank() ||
                    isPendingQrToken(currentMac) ||
                    !currentMac.equals(normManager, ignoreCase = true)
                )
        ) {
            return normManager
        }
        return currentMac
    }

    fun cancelActiveQrScan() {
        activeQrScanHandle.getAndSet(null)?.cancel()
    }

    fun consumeQrFallbackTarget(mac: String?): FtmsQrTarget? {
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: mac?.uppercase(Locale.US) ?: return null
        val now = System.currentTimeMillis()
        pruneDiscoveryMaps(now)
        val entry = qrTargetsByMac[norm] ?: return null
        if (now - entry.createdAtMs > DISCOVERY_TTL_MS) {
            qrTargetsByMac.remove(norm, entry)
            return null
        }
        if (!consumedQrFallbackMacs.add(norm)) return null
        return entry.target
    }

    fun findDiscoveredMatchForQr(target: FtmsQrTarget, excludeMac: String? = null): FtmsAdvertInfo? {
        val normExclude = FtmsAdvertParser.normalizeMac(excludeMac) ?: excludeMac?.uppercase(Locale.US)
        return sortedDiscovered().firstOrNull { advert ->
            if (normExclude != null && advert.mac.equals(normExclude, ignoreCase = true)) {
                return@firstOrNull false
            }
            (target.mac != null && advert.mac.equals(target.mac, ignoreCase = true)) ||
                FtmsQrResolver.matchesDeviceName(advert.rawName, target)
        }
    }

    @SuppressLint("MissingPermission")
    fun scanAndConnectQrTarget(
        context: Context,
        target: FtmsQrTarget,
        skipCache: Boolean = false,
        excludeMac: String? = null,
        onFoundMac: ((String) -> Unit)? = null,
        onNotFound: (() -> Unit)? = null,
    ): QrScanHandle {
        cancelActiveQrScan()
        val mainHandler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        val normExclude = FtmsAdvertParser.normalizeMac(excludeMac) ?: excludeMac?.uppercase(Locale.US)

        if (!skipCache) {
            val cachedMatch = findDiscoveredMatchForQr(target, normExclude)
            if (cachedMatch != null) {
                selectQrResolvedAdvert(cachedMatch, target)
                val cachedHandle = object : QrScanHandle {
                    override fun cancel() {
                        finished.set(true)
                    }
                }
                activeQrScanHandle.set(cachedHandle)
                mainHandler.post {
                    if (finished.compareAndSet(false, true)) {
                        activeQrScanHandle.compareAndSet(cachedHandle, null)
                        if (onFoundMac != null) {
                            onFoundMac(cachedMatch.mac)
                        } else {
                            launchTreadmillConnection(context, cachedMatch.mac)
                        }
                    }
                }
                return cachedHandle
            }
        }

        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
        val scanner = if (adapter != null && adapter.isEnabled) adapter.bluetoothLeScanner else null
        if (scanner == null) {
            BridgeLog.i("ftms qr ble scan fallback unavailable (bt off or no scanner)")
            val noopHandle = object : QrScanHandle {
                override fun cancel() {
                    finished.set(true)
                }
            }
            mainHandler.post {
                if (finished.compareAndSet(false, true)) {
                    onNotFound?.invoke()
                }
            }
            return noopHandle
        }

        lateinit var callback: ScanCallback
        lateinit var handle: QrScanHandle
        val timeoutRunnable = Runnable {
            if (finished.compareAndSet(false, true)) {
                activeQrScanHandle.compareAndSet(handle, null)
                runCatching { scanner.stopScan(callback) }
                BridgeLog.i("ftms qr ble scan fallback timed out")
                onNotFound?.invoke()
            }
        }
        callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val scanResult = result ?: return
                val mac = scanResult.device?.address ?: return
                val normMac = FtmsAdvertParser.normalizeMac(mac) ?: mac.uppercase(Locale.US)
                if (normExclude != null && normMac.equals(normExclude, ignoreCase = true)) return
                val rawName = runCatching { scanResult.device?.name }.getOrNull() ?: scanResult.scanRecord?.deviceName
                if (!FtmsQrResolver.matchesDeviceName(rawName, target)) return
                val advert = FtmsAdvertParser.fromScanRecord(mac, rawName, scanResult.scanRecord, scanResult.rssi)
                    ?: FtmsAdvertParser.parse(
                        mac = mac,
                        name = rawName,
                        serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
                        ftmsServiceData = null,
                        rssi = scanResult.rssi,
                    )
                    ?: return
                if (!finished.compareAndSet(false, true)) return
                activeQrScanHandle.compareAndSet(handle, null)
                mainHandler.removeCallbacks(timeoutRunnable)
                runCatching { scanner.stopScan(this) }
                selectQrResolvedAdvert(advert, target)
                BridgeLog.i("ftms qr ble scan matched name=${rawName.orEmpty()} mac=${BridgeLog.maskedMac(advert.mac)}")
                mainHandler.post {
                    if (onFoundMac != null) {
                        onFoundMac(advert.mac)
                    } else {
                        launchTreadmillConnection(context, advert.mac)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!finished.compareAndSet(false, true)) return
                activeQrScanHandle.compareAndSet(handle, null)
                mainHandler.removeCallbacks(timeoutRunnable)
                BridgeLog.i("ftms qr ble scan fallback failed code=$errorCode")
                mainHandler.post { onNotFound?.invoke() }
            }
        }
        handle = object : QrScanHandle {
            override fun cancel() {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    runCatching { scanner.stopScan(callback) }
                }
                activeQrScanHandle.compareAndSet(this, null)
            }
        }
        activeQrScanHandle.set(handle)

        val started = runCatching {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, callback)
            mainHandler.postDelayed(timeoutRunnable, QR_SCAN_TIMEOUT_MS)
            true
        }.onFailure { err ->
            BridgeLog.e("ftms qr ble scan fallback start failed", err)
        }.getOrDefault(false)

        if (!started && finished.compareAndSet(false, true)) {
            activeQrScanHandle.compareAndSet(handle, null)
            mainHandler.post { onNotFound?.invoke() }
        }
        return handle
    }

    private fun selectQrResolvedAdvert(advert: FtmsAdvertInfo, target: FtmsQrTarget) {
        selectDevice(advert.mac, advert)
        qrSelectedMacs.add(advert.mac)
        if (advert.machineType == FtmsMachineType.UNKNOWN) {
            target.machineTypeHint?.takeIf { it != FtmsMachineType.UNKNOWN }?.let {
                selectedTypes[advert.mac] = it
            }
        }
    }

    fun machineTypeHint(mac: String?): FtmsMachineType? =
        FtmsAdvertParser.normalizeMac(mac)?.let { selectedTypes[it] }

    fun isKnownOrActiveFtms(mac: String?): Boolean {
        if (isPendingQrToken(mac) || hasPendingQrTarget(mac)) return true
        val norm = FtmsAdvertParser.normalizeMac(mac) ?: return false
        return discovered.containsKey(norm) ||
            selectedTypes.containsKey(norm) ||
            qrSelectedMacs.contains(norm) ||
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
        val initialMode = if (effectiveType == FtmsMachineType.TREADMILL) {
            loadPreferredTreadmillMode(OppoReflect.context())
        } else {
            null
        }
        val aggregator = FtmsSampleAggregator(norm, effectiveType, initialTreadmillMode = initialMode)
        activeAggregator = aggregator
        BridgeLog.i("ftms session started: type=${effectiveType.name} mode=${aggregator.effectiveSportMode()} mac=${BridgeLog.maskedMac(norm)}")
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
                BridgeLog.i("ftms snapshot mac mismatch (keeping active): active=${BridgeLog.maskedMac(current.mac)} stop=${BridgeLog.maskedMac(norm)}")
                return null
            }
        }
        val summary = current.snapshotSummary()
        activeAggregator = null
        val entry = SnapshotEntry(summary, System.currentTimeMillis())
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
        if (deviceUniqueIdOrMac.isNullOrBlank()) {
            return null
        }
        val lowerId = deviceUniqueIdOrMac.trim().lowercase(Locale.US)
        completedSnapshots[lowerId]?.takeIf { now - it.createdAtMs <= SNAPSHOT_TTL_MS }?.let {
            return it.summary
        }
        FtmsAdvertParser.normalizeMac(deviceUniqueIdOrMac)?.let { norm ->
            completedSnapshots[norm]?.takeIf { now - it.createdAtMs <= SNAPSHOT_TTL_MS }?.let {
                return it.summary
            }
            completedSnapshots[md5Hex(norm)]?.takeIf { now - it.createdAtMs <= SNAPSHOT_TTL_MS }?.let {
                return it.summary
            }
        }
        return null
    }

    fun launchTreadmillConnection(context: Context, mac: String) {
        runCatching {
            val norm = if (isPendingQrToken(mac) || hasPendingQrTarget(mac)) {
                mac.trim()
            } else {
                FtmsAdvertParser.normalizeMac(mac) ?: mac.uppercase(Locale.US)
            }
            val cl = context.classLoader
            val targetClass = cl.loadClass(OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY)
            val intent = Intent(context, targetClass).apply {
                putExtra("currentMac", norm)
                putExtra("keeprun", true)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            BridgeLog.i("ftms launching connection mac=${BridgeLog.maskedMac(norm)}")
        }.onFailure { err ->
            BridgeLog.e("ftms launchTreadmillConnection failed", err)
        }
    }

    fun launchQrScanner(activity: Activity) {
        runCatching {
            val captureClass = activity.classLoader.loadClass(OppoHostContract.CAPTURE_ACTIVITY)
            val intent = Intent(activity, captureClass).apply {
                putExtra("SPORT_RUN_MODE", FtmsUuids.OPPO_TREADMILL_RUN_MODE)
                putExtra("TREADMILL_TYPE", FtmsUuids.FTMS_GENERIC_MODEL)
                putIntegerArrayListExtra("device_type_list", arrayListOf(FtmsUuids.OPPO_TREADMILL_DEVICE_TYPE))
            }
            activity.startActivity(intent)
        }.onFailure { err ->
            BridgeLog.e("ftms launchQrScanner failed", err)
        }
    }

    fun launchFtmsScanner(context: Context) {
        runCatching {
            val cl = context.classLoader
            val deviceListClass = cl.loadClass(OppoHostContract.DEVICE_LIST_ACTIVITY)
            val intent = Intent(context, deviceListClass).apply {
                putExtra("SPORT_RUN_MODE", FtmsUuids.OPPO_TREADMILL_RUN_MODE)
                putExtra("TREADMILL_TYPE", FtmsUuids.FTMS_GENERIC_MODEL)
                putIntegerArrayListExtra("device_type_list", arrayListOf(FtmsUuids.OPPO_TREADMILL_DEVICE_TYPE))
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            BridgeLog.i("ftms launching BLE scanner activity")
        }.onFailure { err ->
            BridgeLog.e("ftms launchFtmsScanner failed", err)
        }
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

    private fun prunePendingQrTargets(nowMs: Long) {
        val it = pendingQrTargets.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.createdAtMs > QR_TARGET_TTL_MS) {
                it.remove()
            }
        }
        while (pendingQrTargets.size > MAX_PENDING_QR_TARGETS) {
            val oldestKey = pendingQrTargets.entries
                .minWithOrNull(compareBy<Map.Entry<String, PendingQrEntry>> { it.value.createdAtMs }.thenBy { it.value.seq })
                ?.key ?: break
            pendingQrTargets.remove(oldestKey)
        }
    }

    private fun pruneDiscoveryMaps(nowMs: Long) {
        val activeMac = activeAggregator?.mac
        val discIt = discoveredAtMs.entries.iterator()
        while (discIt.hasNext()) {
            val entry = discIt.next()
            if (entry.key != activeMac && nowMs - entry.value.seenAtMs > DISCOVERY_TTL_MS) {
                discIt.remove()
                discovered.remove(entry.key)
                if (!qrTargetsByMac.containsKey(entry.key)) {
                    selectedTypes.remove(entry.key)
                }
            }
        }
        while (discovered.size > MAX_DISCOVERED) {
            val oldest = discoveredAtMs.entries
                .filter { it.key != activeMac }
                .minWithOrNull(compareBy<Map.Entry<String, DiscoveryStamp>> { it.value.seenAtMs }.thenBy { it.value.seq })
                ?.key ?: break
            discoveredAtMs.remove(oldest)
            discovered.remove(oldest)
            if (!qrTargetsByMac.containsKey(oldest)) {
                selectedTypes.remove(oldest)
            }
        }

        val qrIt = qrTargetsByMac.entries.iterator()
        while (qrIt.hasNext()) {
            val entry = qrIt.next()
            if (entry.key != activeMac && nowMs - entry.value.createdAtMs > DISCOVERY_TTL_MS) {
                qrIt.remove()
                qrSelectedMacs.remove(entry.key)
                consumedQrFallbackMacs.remove(entry.key)
                if (!discovered.containsKey(entry.key)) {
                    selectedTypes.remove(entry.key)
                }
            }
        }
        while (qrTargetsByMac.size > MAX_QR_TARGETS) {
            val oldest = qrTargetsByMac.entries
                .filter { it.key != activeMac }
                .minWithOrNull(compareBy<Map.Entry<String, QrTargetEntry>> { it.value.createdAtMs }.thenBy { it.value.seq })
                ?.key ?: break
            qrTargetsByMac.remove(oldest)
            qrSelectedMacs.remove(oldest)
            consumedQrFallbackMacs.remove(oldest)
            if (!discovered.containsKey(oldest)) {
                selectedTypes.remove(oldest)
            }
        }
    }
}
