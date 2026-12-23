package io.github.homoland.ohealthconnect.hook.ftms

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.Menu
import android.view.MenuItem
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Registers the generic FTMS entry in OPPO Health's product catalog and exposes a QR scan shortcut. */
object FtmsCatalogHook {
    private val nativeTreadmillModels = setOf("41E2FB", "537CFB", "140171", "73FA98")
    private const val MENU_GUIDE_SCAN_QR_ID = 0x5F46544E
    private const val FTMS_ICON_SIZE_DP = 36f
    private val whitelistExtended = AtomicBoolean(false)

    internal fun ftmsIconSizePx(density: Float): Int {
        if (!density.isFinite() || density <= 0f) return 1
        return (FTMS_ICON_SIZE_DP * density).roundToInt().coerceAtLeast(1)
    }

    fun install(cl: ClassLoader) {
        hookProductCatalog(cl)
        hookTreadmillGuideToolbar(cl)
        BridgeLog.i("ftms catalog hook installed")
    }

    @Suppress("UNCHECKED_CAST")
    internal fun ensureWhitelistExtended(cl: ClassLoader) {
        if (whitelistExtended.get()) return
        val constantsClass = XposedApi.findClass(cl, OppoHostContract.DEVICE_TYPE_CONSTANTS)
        val limitBeanClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_BLE_LIMIT_BEAN)

        val beans = OppoReflect.readStatic(constantsClass, "TREADMILL_BLE_LIMIT_BEANS") as? MutableList<Any>
        if (beans != null && beans.none { OppoReflect.read(it, "getModel", "model") == FtmsUuids.FTMS_GENERIC_MODEL }) {
            val bean = limitBeanClass.getConstructor(String::class.java, String::class.java)
                .newInstance(FtmsUuids.FTMS_GENERIC_MODEL, FtmsUuids.FTMS_GENERIC_MODEL)
            beans.add(bean)
        }

        val types = OppoReflect.readStatic(constantsClass, "TREADMILL_TYPES") as? MutableList<String>
        if (types != null && FtmsUuids.FTMS_GENERIC_MODEL !in types) {
            types.add(FtmsUuids.FTMS_GENERIC_MODEL)
        }

        val modelIds = OppoReflect.readStatic(constantsClass, "TREADMILL_MODELIDS") as? MutableList<String>
        if (modelIds != null && FtmsUuids.FTMS_GENERIC_MODEL !in modelIds) {
            modelIds.add(FtmsUuids.FTMS_GENERIC_MODEL)
        }
        if (beans != null && types != null && modelIds != null) {
            whitelistExtended.set(true)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun hookProductCatalog(cl: ClassLoader) {
        val fragmentClass = XposedApi.findClass(cl, OppoHostContract.PRODUCT_CATEGORY_FRAGMENT)
        val categoryClass = cl.loadClass(OppoHostContract.PRODUCT_CATEGORY)
        val productClass = cl.loadClass(OppoHostContract.PRODUCT)
        val prefGroupClass = cl.loadClass(OppoHostContract.PREFERENCE_GROUP)
        val clickListenerIface = cl.loadClass(OppoHostContract.PREFERENCE_CLICK_LISTENER)

        XposedApi.hookAll(fragmentClass, "b0") { chain ->
            val fragment = chain.thisObject
            val prefScreen = chain.args.firstOrNull()
            if (fragment != null) {
                runCatching {
                    ensureWhitelistExtended(cl)
                    injectCategoryOrProduct(fragment, categoryClass, productClass)
                }.onFailure { err ->
                    BridgeLog.e("ftms catalog inject failed", err)
                }
            }

            val res = chain.proceed()

            if (fragment != null && prefScreen != null) {
                runCatching {
                    bindFtmsPreference(cl, fragment, prefScreen, prefGroupClass, clickListenerIface)
                }.onFailure { err ->
                    BridgeLog.e("ftms catalog bind click failed", err)
                }
            }
            res
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectCategoryOrProduct(
        fragment: Any,
        categoryClass: Class<*>,
        productClass: Class<*>,
    ) {
        val showType = (runCatching { OppoReflect.call(fragment, "requireActivity") as? Activity }.getOrNull())
            ?.intent?.getStringExtra("show_type").orEmpty()
        if (showType.isNotBlank() &&
            showType != FtmsUuids.OPPO_TREADMILL_DEVICE_TYPE.toString() &&
            showType != FtmsUuids.OPPO_TREADMILL_RUN_MODE.toString()
        ) {
            return
        }
        val vm = OppoReflect.call(fragment, "U") ?: return
        val rsp = OppoReflect.call(vm, OppoHostContract.BASIC_STATE_VM_DATA_METHOD) ?: return
        val modelsList = OppoReflect.readField(rsp, "modelsList") as? List<*> ?: return

        val alreadyExists = modelsList.filterNotNull().any { cat ->
            val products = OppoReflect.readField(cat, "modelList") as? List<*>
            products?.filterNotNull()?.any { modelOf(it) == FtmsUuids.FTMS_GENERIC_MODEL } == true
        }
        if (alreadyExists) return

        val ftmsProduct = productClass.getConstructor().newInstance()
        OppoReflect.set(ftmsProduct, "deviceType", FtmsUuids.OPPO_TREADMILL_DEVICE_TYPE)
        OppoReflect.set(ftmsProduct, "deviceName", FtmsUuids.FTMS_GENERIC_NAME)
        OppoReflect.set(ftmsProduct, "model", FtmsUuids.FTMS_GENERIC_MODEL)
        OppoReflect.set(ftmsProduct, "thirdPartyModel", FtmsUuids.FTMS_GENERIC_MODEL)
        OppoReflect.set(ftmsProduct, "slogan", "蓝牙扫描或扫码直连跑步机、椭圆机、划船机、动感单车、爬楼机")
        OppoReflect.set(ftmsProduct, "imageUrl", "")
        runCatching { OppoReflect.set(ftmsProduct, "imageList", emptyList<Any>()) }

        val targetCategory = modelsList.filterNotNull().firstOrNull { cat ->
            val typeName = OppoReflect.readFieldString(cat, "deviceTypeName").orEmpty()
            val products = (OppoReflect.readField(cat, "modelList") as? List<*>)?.filterNotNull().orEmpty()
            products.any { prod ->
                modelOf(prod) in nativeTreadmillModels ||
                    (OppoReflect.read(prod, "getDeviceType", "deviceType") as? Number)?.toInt() in FtmsUuids.OPPO_TREADMILL_DEVICE_TYPES
            } || "跑步" in typeName || "有氧" in typeName || "健身" in typeName
        }

        if (targetCategory != null) {
            val existing = (OppoReflect.readField(targetCategory, "modelList") as? List<*>)?.filterNotNull().orEmpty()
            val updated = ArrayList<Any>(existing.size + 1)
            updated.addAll(existing)
            updated.add(ftmsProduct)
            OppoReflect.set(targetCategory, "modelList", updated)
            BridgeLog.i("ftms catalog injected virtual product into existing category")
        } else {
            val newCategory = categoryClass.getConstructor().newInstance()
            OppoReflect.set(newCategory, "deviceTypeName", "有氧器材")
            OppoReflect.set(newCategory, "modelList", arrayListOf(ftmsProduct))
            val updatedCategories = ArrayList<Any>(modelsList.filterNotNull().size + 1)
            updatedCategories.addAll(modelsList.filterNotNull())
            updatedCategories.add(newCategory)
            OppoReflect.set(rsp, "modelsList", updatedCategories)
            BridgeLog.i("ftms catalog injected virtual cardio category/product")
        }
    }

    private fun bindFtmsPreference(
        cl: ClassLoader,
        fragment: Any,
        prefScreen: Any,
        prefGroupClass: Class<*>,
        clickListenerIface: Class<*>,
    ) {
        val ftmsPref = findPreferenceByTitle(prefScreen, prefGroupClass, FtmsUuids.FTMS_GENERIC_NAME) ?: return
        val launchCtx = (runCatching { OppoReflect.call(fragment, "requireActivity") as? Context }.getOrNull())
            ?: (runCatching { OppoReflect.call(fragment, "requireContext") as? Context }.getOrNull())
            ?: return

        val iconId = resolveTreadmillIconId(launchCtx)
        if (iconId != 0) {
            // Render the 108dp vector into a 36dp BitmapDrawable so wrap_content icon views match sibling product rows
            // without setting HCOUIJumpPreference.k on recycled ViewHolders.
            val sizedIcon = runCatching { createSizedTreadmillIcon(launchCtx, iconId) }.getOrNull()
            if (sizedIcon != null) {
                runCatching { OppoReflect.call(ftmsPref, "setIcon", sizedIcon) }
            } else {
                runCatching { OppoReflect.call(ftmsPref, "setIcon", iconId) }
                runCatching {
                    OppoReflect.set(ftmsPref, "k", ftmsIconSizePx(launchCtx.resources.displayMetrics.density))
                }
            }
        }
        runCatching { OppoReflect.set(ftmsPref, "j", null) }

        val listenerProxy = OppoReflect.newProxy(cl, clickListenerIface) { method, _ ->
            if (method.name == "onPreferenceClick") {
                FtmsSessionRuntime.launchFtmsScanner(launchCtx)
                true
            } else {
                false
            }
        }
        OppoReflect.call(ftmsPref, "setOnPreferenceClickListener", listenerProxy)
    }

    private fun findPreferenceByTitle(root: Any, prefGroupClass: Class<*>, targetTitle: String): Any? {
        val title = runCatching { OppoReflect.call(root, "getTitle")?.toString() }.getOrNull()
        if (title == targetTitle) return root
        if (!prefGroupClass.isInstance(root)) return null
        val count = (OppoReflect.call(root, "getPreferenceCount") as? Number)?.toInt() ?: 0
        for (i in 0 until count) {
            val child = OppoReflect.call(root, "getPreference", i) ?: continue
            findPreferenceByTitle(child, prefGroupClass, targetTitle)?.let { return it }
        }
        return null
    }

    private fun createSizedTreadmillIcon(context: Context, iconId: Int): Drawable? {
        val drawable = context.getDrawable(iconId)?.mutate() ?: return null
        val sizePx = ftmsIconSizePx(context.resources.displayMetrics.density)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        bitmap.density = context.resources.displayMetrics.densityDpi
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return BitmapDrawable(context.resources, bitmap).apply {
            setBounds(0, 0, sizePx, sizePx)
        }
    }

    private fun resolveTreadmillIconId(context: Context): Int {
        val pkg = context.packageName
        for (name in listOf("sports_mode_ic_treadmill_climb", "sports_record_5km_relax_run_indoor")) {
            val id = context.resources.getIdentifier(name, "drawable", pkg)
            if (id != 0) return id
        }
        return 0
    }

    private fun hookTreadmillGuideToolbar(cl: ClassLoader) {
        val guideClass = XposedApi.findClass(cl, OppoHostContract.TREADMILL_GUIDE_ACTIVITY)
        XposedApi.hookAfter(guideClass, "onCreate") { _, res ->
            runCatching { ensureWhitelistExtended(cl) }
            res
        }

        val baseActivityClass = XposedApi.findClass(cl, OppoHostContract.BASE_ACTIVITY)
        XposedApi.hookAfter(baseActivityClass, "onCreateOptionsMenu") { chain, res ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter res
            if (activity.javaClass.name != OppoHostContract.TREADMILL_GUIDE_ACTIVITY) {
                return@hookAfter res
            }
            val menu = chain.args.firstOrNull() as? Menu ?: return@hookAfter res
            if (menu.findItem(MENU_GUIDE_SCAN_QR_ID) == null) {
                menu.add(0, MENU_GUIDE_SCAN_QR_ID, Menu.CATEGORY_SECONDARY, "扫码")
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            true
        }

        XposedApi.hookAll(baseActivityClass, "onOptionsItemSelected") { chain ->
            val activity = chain.thisObject as? Activity
            val item = chain.args.firstOrNull() as? MenuItem
            if (activity != null &&
                activity.javaClass.name == OppoHostContract.TREADMILL_GUIDE_ACTIVITY &&
                item?.itemId == MENU_GUIDE_SCAN_QR_ID
            ) {
                FtmsSessionRuntime.launchQrScanner(activity)
                true
            } else {
                chain.proceed()
            }
        }
    }

    private fun modelOf(product: Any): String? = OppoReflect.readString(product, "getModel", "model")
}
