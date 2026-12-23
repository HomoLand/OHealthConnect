package io.github.homoland.ohealthconnect.hook.ftms

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.view.View
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsAdvertParser
import io.github.homoland.ohealthconnect.device.ftms.FtmsQrResolver
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Bypasses native treadmill name whitelisting for FTMS (`0x1826`) broadcasts and enables QR direct connect. */
object FtmsScanFilterHook {
    private const val MENU_SCAN_FTMS_QR_ID = 0x5F46544D
    private const val UI_POST_THROTTLE_MS = 2_500L
    private const val CLICK_DEBOUNCE_MS = 800L

    private val hookedViews: MutableSet<View> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val originalClickListeners: MutableMap<View, WeakReference<View.OnClickListener>> =
        Collections.synchronizedMap(WeakHashMap())
    private val stoppedForConnect: MutableSet<Activity> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val lastUiPostByVm: MutableMap<Any, Long> = Collections.synchronizedMap(WeakHashMap())
    private val lastPostedKeysByVm: MutableMap<Any, List<String>> = Collections.synchronizedMap(WeakHashMap())
    private val lastScanBtGenByScanner: MutableMap<Any, Long> = Collections.synchronizedMap(WeakHashMap())
    private val btOffGeneration = AtomicLong(0L)
    private val btReceiverRegistered = AtomicBoolean(false)

    @Volatile
    private var lastItemClickElapsedMs: Long = 0L

    fun install(cl: ClassLoader) {
        hookLowLatencyBleScan(cl)
        hookDeviceScanFilter(cl)
        hookViewModelRefreshAndRun(cl)
        hookDeviceListClick(cl)
        hookDeviceListLifecycleAndMenu(cl)
        hookCaptureQr(cl)
        BridgeLog.i("ftms scan/qr hook installed")
    }

    @SuppressLint("MissingPermission")
    private fun hookLowLatencyBleScan(cl: ClassLoader) {
        val scannerClass = XposedApi.findClass(cl, OppoHostContract.MIX_BLUETOOTH_SCANNER)
        val scanCallbackClass = XposedApi.findClass(cl, OppoHostContract.BLE_SCAN_CALLBACK)

        XposedApi.hookAll(scannerClass, "g") { chain ->
            val scanner = chain.thisObject ?: return@hookAll chain.proceed()
            val vm = OppoReflect.readField(scanner, "j")
            if (vm == null || vm.javaClass.name != OppoHostContract.DEVICE_LIST_VIEW_MODEL || !isTreadmillScanMode(vm)) {
                return@hookAll chain.proceed()
            }
            ensureBtStateReceiverRegistered()
            val started = runCatching {
                val adapter = OppoReflect.context()
                    ?.getSystemService(BluetoothManager::class.java)
                    ?.adapter
                    ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
                val bleScanner = if (adapter != null && adapter.isEnabled) adapter.bluetoothLeScanner else null
                val existingCb = OppoReflect.readField(scanner, "s") as? ScanCallback
                val existingBleScanner = OppoReflect.readField(scanner, "r") as? BluetoothLeScanner
                val currentBtGen = btOffGeneration.get()
                val btToggled = lastScanBtGenByScanner[scanner]?.let { it != currentBtGen } ?: false
                if (existingCb != null && (bleScanner == null || existingBleScanner !== bleScanner || btToggled)) {
                    runCatching { existingBleScanner?.stopScan(existingCb) }
                    OppoReflect.set(scanner, "s", null)
                    OppoReflect.set(scanner, "r", null)
                }
                if (OppoReflect.readField(scanner, "s") == null) {
                    if (bleScanner != null) {
                        val cb = scanCallbackClass.getConstructor(scannerClass).newInstance(scanner) as ScanCallback
                        val settings = ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build()
                        bleScanner.startScan(null, settings, cb)
                        OppoReflect.set(scanner, "s", cb)
                        OppoReflect.set(scanner, "r", bleScanner)
                        lastScanBtGenByScanner[scanner] = currentBtGen
                        BridgeLog.i("ftms scanner started low-latency BLE scan")
                    } else {
                        OppoReflect.set(scanner, "r", null)
                    }
                }
                true
            }.onFailure { err ->
                BridgeLog.e("ftms low-latency BLE scan failed; falling back to host", err)
            }.getOrNull()
            started ?: chain.proceed()
        }

        XposedApi.hookAfter(scannerClass, "k") { chain, res ->
            val scanner = chain.thisObject ?: return@hookAfter res
            OppoReflect.set(scanner, "r", null)
            lastScanBtGenByScanner.remove(scanner)
            res
        }

        XposedApi.hookAfter(scanCallbackClass, "onScanFailed") { chain, res ->
            val cb = chain.thisObject ?: return@hookAfter res
            val errorCode = (chain.args.firstOrNull() as? Number)?.toInt() ?: -1
            val scanner = OppoReflect.readField(cb, "a") ?: return@hookAfter res
            val vm = OppoReflect.readField(scanner, "j") ?: return@hookAfter res
            if (vm.javaClass.name != OppoHostContract.DEVICE_LIST_VIEW_MODEL || !isTreadmillScanMode(vm)) {
                return@hookAfter res
            }
            BridgeLog.i("ftms scanner onScanFailed code=$errorCode; clearing stale callback")
            runCatching {
                val bleScanner = OppoReflect.readField(scanner, "r") as? BluetoothLeScanner
                if (cb is ScanCallback) {
                    runCatching { bleScanner?.stopScan(cb) }
                }
                OppoReflect.set(scanner, "s", null)
                OppoReflect.set(scanner, "r", null)
            }
            res
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun hookDeviceScanFilter(cl: ClassLoader) {
        val scanCallbackClass = XposedApi.findClass(cl, OppoHostContract.BLE_SCAN_CALLBACK)
        val pairInfoClass = XposedApi.findClass(cl, OppoHostContract.PAIR_DEVICE_INFO)

        XposedApi.hookAfter(scanCallbackClass, "onScanResult") { chain, res ->
            val cb = chain.thisObject ?: return@hookAfter res
            val scanResult = chain.args.getOrNull(1) as? ScanResult ?: return@hookAfter res
            val scanner = OppoReflect.readField(cb, "a") ?: return@hookAfter res
            val vm = OppoReflect.readField(scanner, "j") ?: return@hookAfter res
            if (vm.javaClass.name != OppoHostContract.DEVICE_LIST_VIEW_MODEL) return@hookAfter res
            if (!isTreadmillScanMode(vm)) return@hookAfter res

            val mac = scanResult.device?.address ?: return@hookAfter res
            val name = runCatching { scanResult.device?.name }.getOrNull()
            val scanRecord = scanResult.scanRecord
            val rssi = scanResult.rssi

            val advert = FtmsAdvertParser.fromScanRecord(mac, name, scanRecord, rssi) ?: return@hookAfter res
            val firstEverLog = !FtmsSessionRuntime.isDiscovered(advert.mac)
            FtmsSessionRuntime.onDiscovered(advert)

            if (firstEverLog) {
                BridgeLog.i(
                    "ftms scan discovered vendor=${advert.vendor.name} type=${advert.machineType.name} " +
                        "rssi=$rssi mac=${BridgeLog.maskedMac(advert.mac)}",
                )
            }

            val pairInfo = OppoReflect.allocateInstance(pairInfoClass)
            OppoReflect.set(pairInfo, "a", advert.displayName)
            OppoReflect.set(pairInfo, "b", advert.mac)
            OppoReflect.set(pairInfo, "c", FtmsUuids.OPPO_TREADMILL_DEVICE_TYPE)

            val lockSet = OppoReflect.readField(vm, "n") ?: return@hookAfter res
            val liveSet = OppoReflect.readField(vm, "q") ?: return@hookAfter res
            runCatching {
                OppoReflect.call(lockSet, "writeLock")
                val sortedSnapshot: LinkedHashSet<Any>
                val orderedKeys: List<String>
                val wasPresentInVm: Boolean
                val namesChanged: Boolean
                try {
                    val collection = lockSet as MutableCollection<Any>
                    val existingNames = collection.filter {
                        OppoReflect.readFieldString(it, "b").equals(advert.mac, ignoreCase = true)
                    }.mapNotNull { OppoReflect.readFieldString(it, "a") }
                    wasPresentInVm = existingNames.isNotEmpty()
                    namesChanged = existingNames.any { it != advert.displayName }
                    collection.removeAll { OppoReflect.readFieldString(it, "b").equals(advert.mac, ignoreCase = true) }
                    collection.add(pairInfo)

                    val sortedItems = sortByRssi(collection)
                    orderedKeys = buildOrderedKeys(sortedItems)
                    sortedSnapshot = LinkedHashSet(sortedItems)
                } finally {
                    OppoReflect.call(lockSet, "writeUnLock")
                }

                val now = System.currentTimeMillis()
                val prevPost = lastUiPostByVm[vm] ?: 0L
                val orderChanged = lastPostedKeysByVm[vm] != orderedKeys
                val shouldPost = !wasPresentInVm || namesChanged || (now - prevPost >= UI_POST_THROTTLE_MS && orderChanged)
                if (shouldPost) {
                    lastUiPostByVm[vm] = now
                    lastPostedKeysByVm[vm] = orderedKeys
                    OppoReflect.call(liveSet, "postValue", sortedSnapshot)
                }
            }.onFailure { err ->
                BridgeLog.e("ftms inject scan item failed", err)
            }
            res
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun hookViewModelRefreshAndRun(cl: ClassLoader) {
        val vmClass = XposedApi.findClass(cl, OppoHostContract.DEVICE_LIST_VIEW_MODEL)

        XposedApi.hookBefore(vmClass, "p") { chain ->
            val vm = chain.thisObject ?: return@hookBefore
            if (!isTreadmillScanMode(vm)) return@hookBefore
            (OppoReflect.readField(vm, "o") as? MutableCollection<*>)?.clear()
            lastUiPostByVm.remove(vm)
            lastPostedKeysByVm.remove(vm)
        }

        XposedApi.hookAll(vmClass, "run") { chain ->
            val vm = chain.thisObject ?: return@hookAll chain.proceed()
            if (!isTreadmillScanMode(vm)) return@hookAll chain.proceed()

            val lockSet = OppoReflect.readField(vm, "n") ?: return@hookAll chain.proceed()
            val backupSet = OppoReflect.readField(vm, "o") as? Collection<Any>
            val liveSet = OppoReflect.readField(vm, "q") ?: return@hookAll chain.proceed()

            runCatching {
                OppoReflect.call(lockSet, "writeLock")
                val sortedSnapshot: LinkedHashSet<Any>
                val orderedKeys: List<String>
                try {
                    val collection = lockSet as MutableCollection<Any>
                    if (backupSet != null && backupSet.isNotEmpty()) {
                        collection.addAll(backupSet)
                    }
                    val sortedItems = sortByRssi(collection)
                    orderedKeys = buildOrderedKeys(sortedItems)
                    sortedSnapshot = LinkedHashSet(sortedItems)
                } finally {
                    OppoReflect.call(lockSet, "writeUnLock")
                }
                if (sortedSnapshot.isNotEmpty() && lastPostedKeysByVm[vm] != orderedKeys) {
                    lastUiPostByVm[vm] = System.currentTimeMillis()
                    lastPostedKeysByVm[vm] = orderedKeys
                    OppoReflect.call(liveSet, "postValue", sortedSnapshot)
                }
            }.onFailure { err ->
                BridgeLog.e("ftms safe vm.run failed", err)
            }
            null
        }
    }

    private fun sortByRssi(items: Collection<Any>): List<Any> =
        items.sortedByDescending { item ->
            val itemMac = OppoReflect.readFieldString(item, "b")
            FtmsSessionRuntime.advertInfo(itemMac)?.rssi ?: Int.MIN_VALUE
        }

    private fun buildOrderedKeys(items: List<Any>): List<String> =
        items.map { item ->
            "${OppoReflect.readFieldString(item, "b").orEmpty()}|${OppoReflect.readFieldString(item, "a").orEmpty()}"
        }

    private fun hookDeviceListClick(cl: ClassLoader) {
        val adapterClass = XposedApi.findClass(cl, OppoHostContract.DEVICE_LIST_ADAPTER)

        XposedApi.hookAfter(adapterClass, "onBindViewHolder") { chain, res ->
            val adapter = chain.thisObject ?: return@hookAfter res
            val holder = chain.args.getOrNull(0) ?: return@hookAfter res
            val pos = (chain.args.getOrNull(1) as? Number)?.toInt() ?: return@hookAfter res
            val items = OppoReflect.readField(adapter, "i") as? List<*> ?: return@hookAfter res
            val item = items.getOrNull(pos) ?: return@hookAfter res
            val mac = OppoReflect.readFieldString(item, "b") ?: return@hookAfter res
            val itemType = (OppoReflect.readField(item, "c") as? Number)?.toInt()
            val itemView = OppoReflect.readField(holder, "itemView") as? View ?: return@hookAfter res

            val hostActivity = findActivity(itemView.context)
                ?.takeIf { it.javaClass.name == OppoHostContract.DEVICE_LIST_ACTIVITY }
            val hostVm = hostActivity?.let { OppoReflect.readField(it, "z") }
                ?.takeIf { it.javaClass.name == OppoHostContract.DEVICE_LIST_VIEW_MODEL }
            val inTreadmillMode = !isNativeTreadmillModel(hostVm) && (
                (hostActivity != null &&
                    (OppoReflect.readField(hostActivity, "w") as? Number)?.toInt() == FtmsUuids.OPPO_TREADMILL_RUN_MODE) ||
                    (hostVm != null && isTreadmillScanMode(hostVm))
                )
            val info = if (inTreadmillMode && itemType in FtmsUuids.OPPO_TREADMILL_DEVICE_TYPES) {
                FtmsSessionRuntime.advertInfo(mac)
            } else {
                null
            }
            if (info != null) {
                saveOriginalClickListenerIfNeeded(itemView)
                itemView.setOnClickListener { view ->
                    val nowElapsed = SystemClock.elapsedRealtime()
                    if (nowElapsed - lastItemClickElapsedMs < CLICK_DEBOUNCE_MS) return@setOnClickListener
                    lastItemClickElapsedMs = nowElapsed

                    FtmsSessionRuntime.selectDevice(mac, info)
                    findActivity(view.context)?.let { activity ->
                        if (activity.javaClass.name == OppoHostContract.DEVICE_LIST_ACTIVITY) {
                            runCatching {
                                (OppoReflect.readField(activity, "s") as? Handler)?.removeCallbacksAndMessages(null)
                                OppoReflect.readField(activity, "o")?.let { OppoReflect.call(it, "pauseAnimation") }
                                val vm = OppoReflect.readField(activity, "z")
                                    ?.takeIf { it.javaClass.name == OppoHostContract.DEVICE_LIST_VIEW_MODEL }
                                val scanner = vm?.let { OppoReflect.call(it, "o") }
                                if (scanner != null) OppoReflect.call(scanner, "j")
                                stoppedForConnect.add(activity)
                            }
                        }
                        FtmsSessionRuntime.launchTreadmillConnection(activity, mac)
                    } ?: FtmsSessionRuntime.launchTreadmillConnection(view.context, mac)
                }
            } else {
                restoreOriginalClickListenerIfHooked(itemView) {
                    createNativeItemClickListener(adapter, holder, itemView.context)
                }
            }
            res
        }
    }

    internal fun saveOriginalClickListenerIfNeeded(
        itemView: View,
        readExisting: (View) -> View.OnClickListener? = ::readOnClickListener,
    ): Boolean {
        if (!hookedViews.add(itemView)) return false
        readExisting(itemView)?.let { originalClickListeners[itemView] = WeakReference(it) }
        return true
    }

    internal fun restoreOriginalClickListenerIfHooked(
        itemView: View,
        fallbackFactory: () -> View.OnClickListener?,
    ): Boolean {
        if (!hookedViews.contains(itemView)) return false
        val originalListener = originalClickListeners[itemView]?.get()
            ?: runCatching { fallbackFactory() }.getOrNull()
        if (originalListener == null) {
            BridgeLog.e("ftms scan item click listener restore failed; clearing stale listener")
            runCatching { itemView.setOnClickListener(null) }
            originalClickListeners.remove(itemView)
            hookedViews.remove(itemView)
            return false
        }
        val installed = runCatching {
            itemView.setOnClickListener(originalListener)
            true
        }.getOrDefault(false)
        if (!installed) return false
        originalClickListeners.remove(itemView)
        hookedViews.remove(itemView)
        return true
    }

    internal fun clearCachedListenersForTesting() {
        hookedViews.clear()
        originalClickListeners.clear()
    }

    internal fun isViewHookedForTesting(view: View): Boolean = hookedViews.contains(view)

    internal fun cachedOriginalListenerForTesting(view: View): View.OnClickListener? =
        originalClickListeners[view]?.get()

    internal fun putCachedListenerRefForTesting(view: View, ref: WeakReference<View.OnClickListener>) {
        originalClickListeners[view] = ref
    }

    private fun clearListenersForActivity(activity: Activity) {
        synchronized(originalClickListeners) {
            val it = originalClickListeners.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val view = entry.key
                if (entry.value.get() == null || findActivity(view.context) === activity) {
                    it.remove()
                }
            }
        }
        synchronized(hookedViews) {
            val it = hookedViews.iterator()
            while (it.hasNext()) {
                val view = it.next()
                if (findActivity(view.context) === activity) {
                    it.remove()
                }
            }
        }
    }

    private fun readOnClickListener(view: View): View.OnClickListener? = runCatching {
        val getListenerInfo = View::class.java.getDeclaredMethod("getListenerInfo").apply { isAccessible = true }
        val listenerInfo = getListenerInfo.invoke(view) ?: return@runCatching null
        val field = listenerInfo.javaClass.getDeclaredField("mOnClickListener").apply { isAccessible = true }
        field.get(listenerInfo) as? View.OnClickListener
    }.getOrNull()

    /**
     * Reconstructs the adapter ViewHolder's native click listener without depending on R8-merged
     * synthetic listener class names or switch case tags.
     */
    internal fun createNativeItemClickListener(
        adapter: Any,
        holder: Any,
        context: Context,
    ): View.OnClickListener? {
        var captured: View.OnClickListener? = null
        val probeView = object : View(context) {
            override fun setOnClickListener(l: OnClickListener?) {
                captured = l
            }
        }
        val ctor = holder.javaClass.getDeclaredConstructor(adapter.javaClass, View::class.java).apply {
            isAccessible = true
        }
        val probeHolder = ctor.newInstance(adapter, probeView)
        val listener = captured ?: return null
        val holderField = listener.javaClass.declaredFields.firstOrNull { field ->
            field.isAccessible = true
            runCatching { field.get(listener) === probeHolder }.getOrDefault(false)
        } ?: return null
        holderField.set(listener, holder)
        return listener
    }

    private fun hookDeviceListLifecycleAndMenu(cl: ClassLoader) {
        val activityClass = XposedApi.findClass(cl, OppoHostContract.DEVICE_LIST_ACTIVITY)

        XposedApi.hookAfter(activityClass, "onResume") { chain, res ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter res
            if (stoppedForConnect.remove(activity)) {
                runCatching {
                    OppoReflect.readField(activity, "o")?.let { OppoReflect.call(it, "playAnimation") }
                    val vm = OppoReflect.readField(activity, "z")
                        ?.takeIf { it.javaClass.name == OppoHostContract.DEVICE_LIST_VIEW_MODEL }
                    if (vm != null) OppoReflect.call(vm, "p")
                }
            }
            res
        }

        XposedApi.hookAfter(activityClass, "onDestroy") { chain, res ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter res
            stoppedForConnect.remove(activity)
            clearListenersForActivity(activity)
            res
        }

        XposedApi.hookAfter(activityClass, "onCreateOptionsMenu") { chain, res ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter res
            val menu = chain.args.firstOrNull() as? Menu ?: return@hookAfter res
            val runMode = (OppoReflect.readField(activity, "w") as? Number)?.toInt() ?: 0
            val vm = OppoReflect.readField(activity, "z")
            if (!isNativeTreadmillModel(vm) &&
                (runMode == FtmsUuids.OPPO_TREADMILL_RUN_MODE || (vm != null && isTreadmillScanMode(vm))) &&
                menu.findItem(MENU_SCAN_FTMS_QR_ID) == null
            ) {
                menu.add(0, MENU_SCAN_FTMS_QR_ID, Menu.CATEGORY_SECONDARY, "扫码")
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            res
        }

        XposedApi.hookAll(activityClass, "onOptionsItemSelected") { chain ->
            val activity = chain.thisObject as? Activity
            val item = chain.args.firstOrNull() as? MenuItem
            if (activity != null && item != null && item.itemId == MENU_SCAN_FTMS_QR_ID) {
                FtmsSessionRuntime.launchQrScanner(activity)
                true
            } else {
                chain.proceed()
            }
        }
    }

    private fun hookCaptureQr(cl: ClassLoader) {
        val captureClass = XposedApi.findClass(cl, OppoHostContract.CAPTURE_ACTIVITY)
        XposedApi.hookAll(captureClass, OppoHostContract.CAPTURE_QR_HANDLE_METHOD) { chain ->
            val activity = chain.thisObject as? Activity
            if (activity != null && OppoReflect.readField(activity, "s") == true) {
                return@hookAll false
            }
            val scanResult = chain.args.firstOrNull()
            val rawText = scanResult?.let { OppoReflect.readFieldString(it, "a") }
            val target = FtmsQrResolver.resolve(rawText)
            if (activity != null && target != null) {
                runCatching { FtmsCatalogHook.ensureWhitelistExtended(cl) }
                runCatching { OppoReflect.set(activity, "s", true) }
                val targetMac = target.mac
                if (targetMac != null) {
                    BridgeLog.i("ftms qr resolved vendor=${target.vendor.name} mac=${BridgeLog.maskedMac(targetMac)}")
                    FtmsSessionRuntime.selectQrTarget(target)
                    FtmsSessionRuntime.launchTreadmillConnection(activity, targetMac)
                    runCatching { OppoReflect.call(activity, "v6") }.onFailure { activity.finish() }
                } else {
                    BridgeLog.i("ftms qr resolved vendor=${target.vendor.name} uid=${target.consoleIdentifier.orEmpty()} (routing via connection activity)")
                    val pendingKey = FtmsSessionRuntime.registerPendingQrTarget(target)
                    FtmsSessionRuntime.launchTreadmillConnection(activity, pendingKey)
                    runCatching { OppoReflect.call(activity, "v6") }.onFailure { activity.finish() }
                }
                true
            } else {
                chain.proceed()
            }
        }
    }

    private fun ensureBtStateReceiverRegistered() {
        val ctx = OppoReflect.context()?.applicationContext ?: return
        if (!btReceiverRegistered.compareAndSet(false, true)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    btOffGeneration.incrementAndGet()
                }
            }
        }
        runCatching {
            ctx.registerReceiver(
                receiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                Context.RECEIVER_EXPORTED,
            )
        }.onFailure {
            btReceiverRegistered.set(false)
        }
    }

    private fun isNativeTreadmillModel(vm: Any?): Boolean {
        val treadmillType = vm?.let { OppoReflect.readFieldString(it, "l") }
        return !treadmillType.isNullOrBlank() && treadmillType != FtmsUuids.FTMS_GENERIC_MODEL
    }

    private fun isTreadmillScanMode(vm: Any): Boolean {
        val treadmillType = OppoReflect.readFieldString(vm, "l")
        if (!treadmillType.isNullOrBlank()) {
            return treadmillType == FtmsUuids.FTMS_GENERIC_MODEL
        }
        val typeList = OppoReflect.readField(vm, "k") as? List<*>
        return typeList?.any {
            (it as? Number)?.toInt() in FtmsUuids.OPPO_TREADMILL_DEVICE_TYPES
        } == true
    }

    private fun findActivity(ctx: Context?): Activity? {
        var cur = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }
}
