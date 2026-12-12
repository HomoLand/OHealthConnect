package io.github.homoland.ohealthconnect.hook.ftms

import android.app.Activity
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.ContextWrapper
import android.view.Menu
import android.view.MenuItem
import android.view.View
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsAdvertParser
import io.github.homoland.ohealthconnect.device.ftms.FtmsQrResolver
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** Bypasses native treadmill name whitelisting for FTMS (`0x1826`) broadcasts and enables QR direct connect. */
object FtmsScanFilterHook {
    private const val MENU_SCAN_FTMS_QR_ID = 0x5F46544D
    private const val UI_POST_THROTTLE_MS = 1500L
    private val hookedViews: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    private val lastUiPostByMac = ConcurrentHashMap<String, Long>()

    fun install(cl: ClassLoader) {
        hookDeviceScanFilter(cl)
        hookDeviceListClick(cl)
        hookDeviceListMenu(cl)
        hookCaptureQr(cl)
        BridgeLog.i("ftms scan/qr hook installed")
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
            val isNew = !FtmsSessionRuntime.isDiscovered(advert.mac)
            FtmsSessionRuntime.onDiscovered(advert)

            val now = System.currentTimeMillis()
            val prevPost = lastUiPostByMac[advert.mac] ?: 0L
            if (!isNew && now - prevPost < UI_POST_THROTTLE_MS) {
                return@hookAfter res
            }
            lastUiPostByMac[advert.mac] = now

            if (isNew) {
                BridgeLog.i(
                    "ftms scan discovered vendor=${advert.vendor.name} type=${advert.machineType.name} " +
                        "rssi=$rssi mac=${BridgeLog.maskedMac(advert.mac)}",
                )
            }

            val pairInfo = OppoReflect.allocateInstance(pairInfoClass)
            OppoReflect.set(pairInfo, "a", advert.displayName)
            OppoReflect.set(pairInfo, "b", advert.mac)
            OppoReflect.set(pairInfo, "c", 6)

            val lockSet = OppoReflect.readField(vm, "n") ?: return@hookAfter res
            val backupSet = OppoReflect.readField(vm, "o") as? MutableCollection<Any>
            val liveSet = OppoReflect.readField(vm, "q") ?: return@hookAfter res
            runCatching {
                OppoReflect.call(lockSet, "writeLock")
                try {
                    val collection = lockSet as MutableCollection<Any>
                    collection.removeAll { OppoReflect.readFieldString(it, "b").equals(advert.mac, ignoreCase = true) }
                    collection.add(pairInfo)

                    if (backupSet != null) {
                        backupSet.removeAll { OppoReflect.readFieldString(it, "b").equals(advert.mac, ignoreCase = true) }
                        backupSet.add(pairInfo)
                    }

                    val sorted = LinkedHashSet<Any>(
                        collection.sortedByDescending { item ->
                            val itemMac = OppoReflect.readFieldString(item, "b")
                            FtmsSessionRuntime.advertInfo(itemMac)?.rssi ?: Int.MIN_VALUE
                        },
                    )
                    OppoReflect.call(liveSet, "postValue", sorted)
                } finally {
                    OppoReflect.call(lockSet, "writeUnLock")
                }
            }.onFailure { err ->
                BridgeLog.e("ftms inject scan item failed", err)
            }
            res
        }
    }

    private fun hookDeviceListClick(cl: ClassLoader) {
        val adapterClass = XposedApi.findClass(cl, OppoHostContract.DEVICE_LIST_ADAPTER)
        val clickClass = cl.loadClass(OppoHostContract.DEVICE_LIST_CLICK_LISTENER)

        XposedApi.hookAfter(adapterClass, "onBindViewHolder") { chain, res ->
            val adapter = chain.thisObject ?: return@hookAfter res
            val holder = chain.args.getOrNull(0) ?: return@hookAfter res
            val pos = (chain.args.getOrNull(1) as? Number)?.toInt() ?: return@hookAfter res
            val items = OppoReflect.readField(adapter, "i") as? List<*> ?: return@hookAfter res
            val item = items.getOrNull(pos) ?: return@hookAfter res
            val mac = OppoReflect.readFieldString(item, "b") ?: return@hookAfter res
            val itemView = OppoReflect.readField(holder, "itemView") as? View ?: return@hookAfter res

            val info = FtmsSessionRuntime.advertInfo(mac)
            if (info != null) {
                hookedViews.add(itemView)
                itemView.setOnClickListener { view ->
                    FtmsSessionRuntime.selectDevice(mac, info)
                    findActivity(view.context)?.let { activity ->
                        runCatching {
                            val vm = OppoReflect.readField(activity, "y")
                            val scanner = vm?.let { OppoReflect.call(it, "p") }
                            if (scanner != null) OppoReflect.call(scanner, "j")
                        }
                        FtmsSessionRuntime.launchTreadmillConnection(activity, mac)
                    } ?: FtmsSessionRuntime.launchTreadmillConnection(view.context, mac)
                }
            } else if (hookedViews.remove(itemView)) {
                runCatching {
                    val originalListener = clickClass.getConstructor(Any::class.java, Int::class.javaPrimitiveType)
                        .newInstance(holder, 14) as View.OnClickListener
                    itemView.setOnClickListener(originalListener)
                }
            }
            res
        }
    }

    private fun hookDeviceListMenu(cl: ClassLoader) {
        val activityClass = XposedApi.findClass(cl, OppoHostContract.DEVICE_LIST_ACTIVITY)

        XposedApi.hookAfter(activityClass, "onCreateOptionsMenu") { chain, res ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter res
            val menu = chain.args.firstOrNull() as? Menu ?: return@hookAfter res
            val runMode = (OppoReflect.readField(activity, "v") as? Number)?.toInt() ?: 0
            val vm = OppoReflect.readField(activity, "y")
            if ((runMode == 10 || (vm != null && isTreadmillScanMode(vm))) && menu.findItem(MENU_SCAN_FTMS_QR_ID) == null) {
                menu.add(0, MENU_SCAN_FTMS_QR_ID, 0, "扫码直连")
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
        XposedApi.hookAll(captureClass, "B3") { chain ->
            val activity = chain.thisObject as? Activity
            if (activity != null && OppoReflect.readField(activity, "s") == true) {
                return@hookAll false
            }
            val scanResult = chain.args.firstOrNull()
            val rawText = scanResult?.let { OppoReflect.readFieldString(it, "a") }
            val target = FtmsQrResolver.resolve(rawText)
            if (activity != null && target != null) {
                runCatching { OppoReflect.set(activity, "s", true) }
                BridgeLog.i("ftms qr resolved vendor=${target.vendor.name} mac=${BridgeLog.maskedMac(target.mac)}")
                FtmsSessionRuntime.selectQrTarget(target)
                FtmsSessionRuntime.launchTreadmillConnection(activity, target.mac)
                activity.finish()
                true
            } else {
                chain.proceed()
            }
        }
    }

    private fun isTreadmillScanMode(vm: Any): Boolean {
        val treadmillType = OppoReflect.readFieldString(vm, "l")
        if (!treadmillType.isNullOrBlank()) return true
        val typeList = OppoReflect.readField(vm, "k") as? List<*>
        return typeList?.any {
            val t = (it as? Number)?.toInt()
            t == 6 || t == 10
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
