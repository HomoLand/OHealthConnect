package io.github.homoland.ohealthconnect.hook.ftms

import android.app.Activity
import android.bluetooth.le.ScanRecord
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

/** Bypasses native treadmill name whitelisting for FTMS (`0x1826`) broadcasts and enables QR direct connect. */
object FtmsScanFilterHook {
    private const val MENU_SCAN_FTMS_QR_ID = 0x5F46544D
    private val hookedViews: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    fun install(cl: ClassLoader) {
        hookDeviceScanFilter(cl)
        hookDeviceListClick(cl)
        hookDeviceListMenu(cl)
        hookCaptureQr(cl)
        BridgeLog.i("ftms scan/qr hook installed")
    }

    @Suppress("UNCHECKED_CAST")
    private fun hookDeviceScanFilter(cl: ClassLoader) {
        val vmClass = XposedApi.findClass(cl, OppoHostContract.DEVICE_LIST_VIEW_MODEL)
        val pairInfoClass = XposedApi.findClass(cl, OppoHostContract.PAIR_DEVICE_INFO)

        XposedApi.hookBefore(vmClass, "r") { chain ->
            val vm = chain.thisObject ?: return@hookBefore
            val wrapper = chain.args.firstOrNull() ?: return@hookBefore

            val mac = OppoReflect.readFieldString(wrapper, "a") ?: return@hookBefore
            val name = OppoReflect.readFieldString(wrapper, "b")
            val scanRecord = OppoReflect.readField(wrapper, "c") as? ScanRecord
            val rssi = (OppoReflect.readField(wrapper, "e") as? Number)?.toInt() ?: -100

            val advert = FtmsAdvertParser.fromScanRecord(mac, name, scanRecord, rssi) ?: return@hookBefore
            FtmsSessionRuntime.onDiscovered(advert)

            val pairInfo = pairInfoClass.getConstructor().newInstance()
            OppoReflect.set(pairInfo, "a", advert.displayName)
            OppoReflect.set(pairInfo, "b", advert.mac)
            OppoReflect.set(pairInfo, "c", 10)

            val lockSet = OppoReflect.readField(vm, "n") ?: return@hookBefore
            val liveSet = OppoReflect.readField(vm, "q") ?: return@hookBefore
            runCatching {
                OppoReflect.call(lockSet, "writeLock")
                try {
                    val collection = lockSet as MutableCollection<Any>
                    collection.removeAll { OppoReflect.readFieldString(it, "b").equals(advert.mac, ignoreCase = true) }
                    collection.add(pairInfo)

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
            val scanResult = chain.args.firstOrNull()
            val rawText = scanResult?.let { OppoReflect.readFieldString(it, "a") }
            val target = FtmsQrResolver.resolve(rawText)
            if (activity != null && target != null) {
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
        return typeList?.any { (it as? Number)?.toInt() == 10 } == true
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
