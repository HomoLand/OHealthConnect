package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Aligns data-source display labels (replacing generic "薄荷健康体脂秤" / raw model IDs)
 * and loads official Xiaomi scale icons into host bound-device views (`download.c.c`).
 */
internal object ScaleDisplayHook {
    private val GENERIC_BOOHEE_NAMES = listOf(
        "薄荷健康体脂秤",
        "薄荷健康體脂磅",
        "薄荷健康體脂計",
        "Boohee Health Smart Bodyfat Scale",
    )
    private const val ICON_TAG_KEY = 0x5A1C3E01
    private const val ICON_GEN_TAG_KEY = 0x5A1C3E02
    private const val MAX_ICON_BYTES = 4 * 1024 * 1024
    private val memoryIcons = LruCache<String, Bitmap>(16)
    private val iconExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "ScaleIconLoader").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tempFileSeq = AtomicLong(0L)
    private val iconGenSeq = AtomicLong(0L)
    private val lastAppliedBindName: MutableMap<Activity, String> =
        Collections.synchronizedMap(WeakHashMap())
    private val selectedBindModel: MutableMap<Activity, String> =
        Collections.synchronizedMap(WeakHashMap())
    private val pendingSetIdImgGen: MutableMap<Any, Long> =
        Collections.synchronizedMap(WeakHashMap())

    fun install(cl: ClassLoader) {
        val mapperClass = XposedApi.findClass(cl, OppoHostContract.BOOHEE_WEIGHT_MAPPER)
        XposedApi.hookAfter(mapperClass, "d") { chain, result ->
            val weightBodyFat = result ?: return@hookAfter result
            val context = OppoReflect.context()
            val bhScaleModel = chain.args.firstOrNull()
            val bhDevice = bhScaleModel?.let { OppoReflect.read(it, "getDeviceModel", "deviceModel") }
            val modelFromBh = bhDevice?.let {
                OppoReflect.readString(it, "getDeviceModel", "deviceModel")
                    ?: OppoReflect.readString(it, "getDeviceId", "deviceId")
            }
            val mac = OppoReflect.readString(weightBodyFat, "getDeviceUniqueId", "deviceUniqueId")
                ?: bhDevice?.let { OppoReflect.readString(it, "getDeviceMac", "deviceMac") }
            val detail = OppoReflect.readString(weightBodyFat, "getBodyCompositionDetail", "bodyCompositionDetail")
            val resolved = displayNameForModel(modelFromBh) ?: resolveDisplayName(
                currentName = null,
                mac = mac,
                bodyDetail = detail,
                boundModelByMac = { m -> boundModel(cl, context, m) },
            )
            if (!resolved.isNullOrBlank()) {
                runCatching { OppoReflect.call(weightBodyFat, "setDeviceName", resolved) }
            }
            weightBodyFat
        }

        val weightBodyFatClass = XposedApi.findClass(cl, OppoHostContract.WEIGHT_BODY_FAT)
        XposedApi.hookAfter(weightBodyFatClass, "getDeviceName") { chain, result ->
            val currentName = result as? String
            if (!needsDisplayNameReplacement(currentName)) return@hookAfter result
            val record = chain.thisObject ?: return@hookAfter result
            val context = OppoReflect.context()
            val mac = runCatching {
                OppoReflect.readString(record, "getDeviceUniqueId", "deviceUniqueId")
            }.getOrNull()
            val detail = runCatching {
                OppoReflect.readString(record, "getBodyCompositionDetail", "bodyCompositionDetail")
            }.getOrNull()
            resolveDisplayName(
                currentName = currentName,
                mac = mac,
                bodyDetail = detail,
                boundModelByMac = { m -> boundModel(cl, context, m) },
            ) ?: result
        }

        val infoActivityClass = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_SCALE_DEVICE_INFO_ACTIVITY)
        XposedApi.hookBefore(infoActivityClass, "onCreate") { chain ->
            val activity = chain.thisObject as? Activity ?: return@hookBefore
            patchDeviceInfoIntent(cl, activity)
        }

        val bindClickClass = XposedApi.findClass(cl, OppoHostContract.SCALE_BIND_ITEM_CLICK)
        XposedApi.hookBefore(bindClickClass, "a") { chain ->
            val listener = chain.thisObject ?: return@hookBefore
            val device = chain.args.firstOrNull() ?: return@hookBefore
            val activity = OppoReflect.readField(listener, "a") as? Activity ?: return@hookBefore
            val model = OppoReflect.readString(device, "getModel", "model")
                ?: OppoReflect.readString(device, "getMac", "mac")
                    ?.let { boundModel(cl, activity.applicationContext, it) }
            if (!model.isNullOrBlank()) {
                selectedBindModel[activity] = model
            }
        }

        val bindActivityClass = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_SCALE_BIND_ACTIVITY)
        XposedApi.hookAfter(bindActivityClass, "onCreate") { chain, result ->
            val activity = chain.thisObject as? Activity
            if (activity != null) patchScaleBindActivity(cl, activity)
            result
        }
        XposedApi.hookAfter(bindActivityClass, "s6") { chain, result ->
            val activity = chain.thisObject as? Activity
            if (activity != null) patchScaleBindActivity(cl, activity)
            result
        }

        val pairGuideClass = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_SCALE_PAIR_GUIDE_ACTIVITY)
        XposedApi.hookAfter(pairGuideClass, "onCreate") { chain, result ->
            val activity = chain.thisObject as? Activity
            if (activity != null) patchScalePairGuideActivity(activity)
            result
        }

        val setIdImgClass = XposedApi.findClass(cl, OppoHostContract.WEIGHT_SCALE_DOWNLOAD_SET_ID_IMG)
        XposedApi.hookAll(setIdImgClass, "invokeSuspend") { chain ->
            val self = chain.thisObject ?: return@hookAll chain.proceed()
            val label = (OppoReflect.readField(self, "label") as? Number)?.toInt() ?: 0
            val imageView = OppoReflect.readField(self, "\$image") as? ImageView
            if (label == 0 && imageView != null) {
                val currentGen = imageView.getTag(ICON_GEN_TAG_KEY) as? Long
                if (currentGen != null) {
                    pendingSetIdImgGen[self] = currentGen
                }
            }
            if (imageView != null && isStaleNativeIconTarget(
                    currentXiaomiTag = imageView.getTag(ICON_TAG_KEY),
                    currentGen = imageView.getTag(ICON_GEN_TAG_KEY) as? Long,
                    expectedGen = pendingSetIdImgGen[self],
                )
            ) {
                return@hookAll runCatching { cl.loadClass("kotlin.Unit").getField("INSTANCE").get(null) }.getOrNull()
            }
            chain.proceed()
        }

        val downloadManagerClass = XposedApi.findClass(cl, OppoHostContract.WEIGHT_SCALE_DOWNLOAD_MANAGER)
        XposedApi.hookAll(downloadManagerClass, "c") { chain ->
            val imageView = chain.args.firstOrNull { it is ImageView } as? ImageView
            val model = chain.args.firstOrNull { arg ->
                arg is String && XiaomiModels.spec(arg)?.iconUrl != null
            } as? String
            val spec = model?.let(XiaomiModels::spec)
            val bigImage = (chain.args.getOrNull(3) as? Boolean) == true
            val iconUrl = if (bigImage) spec?.bigIconUrl ?: spec?.iconUrl else spec?.iconUrl
            if (imageView == null || iconUrl == null) {
                if (imageView != null) {
                    val markNative = {
                        imageView.setTag(ICON_TAG_KEY, null)
                        imageView.setTag(ICON_GEN_TAG_KEY, iconGenSeq.incrementAndGet())
                    }
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        markNative()
                    } else {
                        mainHandler.post(markNative)
                    }
                }
                return@hookAll chain.proceed()
            }
            val hostActivity = chain.args.firstOrNull { it is Context } as? Context
                ?: imageView.context
            bindScaleIconAsync(cl, hostActivity.applicationContext, imageView, iconUrl, bigImage)
            null
        }

        BridgeLog.i("scale display hooks installed (6.11.11)")
    }

    private fun patchDeviceInfoIntent(cl: ClassLoader, activity: Activity) {
        val intent = activity.intent ?: return
        val keys = runCatching { cl.loadClass(OppoHostContract.SCALE_MODEL_KEYS) }.getOrNull()
        val keyName = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_NAME") as? String } ?: "body_fat_device_name"
        val keyModel = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_MODEL") as? String } ?: "body_fat_device_model"
        val keyType = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_TYPE") as? String } ?: "body_fat_device_type"
        val keyMac = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_MAC") as? String } ?: "body_fat_device_mac"

        val currentName = intent.getStringExtra(keyName) ?: intent.getStringExtra("device_name")
        if (!needsDisplayNameReplacement(currentName)) return

        val explicitModel = intent.getStringExtra(keyModel)
            ?: intent.getStringExtra("model")
            ?: intent.getStringExtra(keyType)
        val mac = intent.getStringExtra(keyMac) ?: intent.getStringExtra("mac") ?: intent.getStringExtra("device_mac")
        val resolved = displayNameForModel(explicitModel) ?: resolveDisplayName(
            currentName = currentName,
            mac = mac,
            bodyDetail = null,
            boundModelByMac = { m -> boundModel(cl, activity.applicationContext, m) },
        ) ?: return

        intent.putExtra(keyName, resolved)
    }

    private fun patchScaleBindActivity(cl: ClassLoader, activity: Activity) {
        runCatching {
            val boundDevice = OppoReflect.readField(activity, "G")
            val boundModel = boundDevice?.let { OppoReflect.readString(it, "getModel", "model") }
                ?: boundDevice?.let { OppoReflect.readString(it, "getMac", "mac") }
                    ?.let { boundModel(cl, activity.applicationContext, it) }
            val clickedModel = selectedBindModel[activity]
            val intentModel = OppoReflect.readFieldString(activity, "E")
                ?: activity.intent?.getStringExtra("body_fat_device_type")
            val resolvedModel = resolveBindScaleModel(boundModel, clickedModel, intentModel)
            val actualModel = resolvedModel?.takeIf { displayNameForModel(it) != null }
            val actualDisplayName = displayNameForModel(actualModel)
                ?: if (actualModel != null) {
                    boundDevice?.let { OppoReflect.readString(it, "getDisplayName", "displayName") }
                        ?.takeUnless(::needsDisplayNameReplacement)
                } else {
                    null
                }
                ?: return

            val prevApplied = lastAppliedBindName[activity]
            val extraTokens = if (prevApplied != null && prevApplied != actualDisplayName) {
                listOf(prevApplied)
            } else {
                emptyList()
            }
            val currentH = OppoReflect.readFieldString(activity, "H")
            if (isGenericScaleTitle(currentH) || (prevApplied != null && currentH?.trim() == prevApplied)) {
                OppoReflect.set(activity, "H", actualDisplayName)
            }
            patchToolbarTitle(activity, actualDisplayName, extraTokens)
            patchGenericBooheeTexts(activity.findViewById(android.R.id.content), actualDisplayName, extraTokens)
            lastAppliedBindName[activity] = actualDisplayName

            if (actualModel != null && actualModel != intentModel) {
                val iconUrl = XiaomiModels.spec(actualModel)?.let { it.bigIconUrl ?: it.iconUrl }
                if (iconUrl != null) {
                    for (idName in listOf("iv_pairing_scale", "iv_success_scale", "iv_complete_scale")) {
                        val id = activity.resources.getIdentifier(idName, "id", activity.packageName)
                        val imageView = if (id != 0) activity.findViewById<ImageView>(id) else null
                        if (imageView != null) {
                            bindScaleIconAsync(cl, activity.applicationContext, imageView, iconUrl, bigImage = true)
                        }
                    }
                }
            }
        }
    }

    private fun patchScalePairGuideActivity(activity: Activity) {
        runCatching {
            val model = OppoReflect.readFieldString(activity, "o")
                ?: activity.intent?.getStringExtra("body_fat_device_type")
            val actualDisplayName = displayNameForModel(model) ?: return
            patchToolbarTitle(activity, actualDisplayName)
            patchGenericBooheeTexts(activity.findViewById(android.R.id.content), actualDisplayName)
        }
    }

    private fun patchToolbarTitle(
        activity: Activity,
        actualDisplayName: String,
        extraTokens: List<String> = emptyList(),
    ) {
        val toolbar = OppoReflect.readField(activity, "mToolbar") ?: return
        val title = runCatching { OppoReflect.call(toolbar, "getTitle") as? CharSequence }.getOrNull()?.toString()
        val matchesExtra = extraTokens.any { token -> token.isNotEmpty() && title?.trim() == token }
        if (isGenericScaleTitle(title) || matchesExtra) {
            runCatching { OppoReflect.call(toolbar, "setTitle", actualDisplayName) }
        }
    }

    private fun patchGenericBooheeTexts(
        root: View?,
        actualDisplayName: String,
        extraTokens: List<String> = emptyList(),
    ) {
        if (root == null) return
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val view = stack.removeLast()
            if (view is TextView) {
                replaceGenericBooheeText(view.text?.toString(), actualDisplayName, extraTokens)?.let { replaced ->
                    view.text = replaced
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    stack.addLast(view.getChildAt(i))
                }
            }
        }
    }

    private fun isGenericScaleTitle(title: String?): Boolean {
        val trimmed = title?.trim().orEmpty()
        return trimmed.isEmpty() ||
            trimmed == "体重" ||
            trimmed == "體重" ||
            needsDisplayNameReplacement(trimmed)
    }

    private fun boundModel(cl: ClassLoader, context: Context?, mac: String): String? {
        if (context == null || mac.isBlank()) return null
        val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return null
        return BridgeBindingStore.model(context, account, mac)
    }

    internal fun needsDisplayNameReplacement(currentName: String?): Boolean {
        val trimmed = currentName?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed in GENERIC_BOOHEE_NAMES) return true
        return displayNameForModel(trimmed) != null
    }

    internal fun replaceGenericBooheeText(
        text: String?,
        actualDisplayName: String?,
        extraTokens: List<String> = emptyList(),
    ): String? {
        if (text.isNullOrEmpty()) return null
        val cleanTarget = actualDisplayName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (cleanTarget in GENERIC_BOOHEE_NAMES) return null
        val alreadyHasTarget = text.contains(cleanTarget)
        val tokens = (GENERIC_BOOHEE_NAMES + extraTokens)
            .asSequence()
            .filter { it.isNotEmpty() && it != cleanTarget }
            .distinct()
            .sortedByDescending { it.length }
            .toList()
        for (token in tokens) {
            if (alreadyHasTarget && cleanTarget.contains(token)) continue
            if (text.contains(token)) {
                return text.replace(token, cleanTarget)
            }
        }
        return null
    }

    internal fun displayNameForModel(model: String?): String? {
        val trimmed = model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        XiaomiModels.spec(trimmed)?.let { return it.displayName }
        if (trimmed.equals(BridgeConstants.AFU_MODEL, ignoreCase = true)) {
            return BridgeConstants.AFU_DISPLAY_NAME
        }
        return null
    }

    internal fun extractModelFromDetail(detailJson: String?): String? {
        val raw = detailJson?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        runCatching {
            val json = JSONObject(raw)
            val productModel = json.optJSONObject("recalcRaw")
                ?.optJSONObject("deviceModel")
                ?.optString("productModel")
                ?.takeIf { it.isNotBlank() }
            if (productModel != null && displayNameForModel(productModel) != null) {
                return productModel
            }
        }
        val upper = raw.uppercase(Locale.ROOT)
        for (spec in XiaomiModels.specs.sortedByDescending { it.model.length }) {
            if (upper.contains(spec.model)) return spec.model
        }
        if (upper.contains(BridgeConstants.AFU_MODEL)) return BridgeConstants.AFU_MODEL
        return null
    }

    internal fun resolveDisplayName(
        currentName: String?,
        mac: String?,
        bodyDetail: String?,
        boundModelByMac: (String) -> String?,
    ): String? {
        if (!needsDisplayNameReplacement(currentName)) return null
        displayNameForModel(currentName)?.let { return it }
        mac?.trim()?.takeIf { it.isNotEmpty() }?.let { cleanMac ->
            boundModelByMac(cleanMac)?.let(::displayNameForModel)?.let { return it }
        }
        extractModelFromDetail(bodyDetail)?.let(::displayNameForModel)?.let { return it }
        return null
    }

    internal fun resolveBindScaleModel(
        boundModel: String?,
        clickedModel: String?,
        intentModel: String?,
    ): String? = boundModel?.trim()?.takeIf { it.isNotEmpty() }
        ?: clickedModel?.trim()?.takeIf { it.isNotEmpty() }
        ?: intentModel?.trim()?.takeIf { it.isNotEmpty() }

    internal fun isStaleNativeIconTarget(
        currentXiaomiTag: Any?,
        currentGen: Long?,
        expectedGen: Long?,
    ): Boolean = currentXiaomiTag != null || (expectedGen != null && currentGen != expectedGen)

    private fun clearGlideRequest(cl: ClassLoader, imageView: ImageView) {
        runCatching {
            val glideClass = cl.loadClass("com.bumptech.glide.Glide")
            val requestManager = OppoReflect.callStatic(glideClass, "with", imageView as View) ?: return
            OppoReflect.call(requestManager, "clear", imageView as View)
        }
    }

    private fun bindScaleIconAsync(
        cl: ClassLoader,
        appContext: Context,
        imageView: ImageView,
        url: String,
        bigImage: Boolean,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val viewRef = WeakReference(imageView)
            mainHandler.post {
                val view = viewRef.get() ?: return@post
                bindScaleIconAsync(cl, appContext, view, url, bigImage)
            }
            return
        }
        val gen = iconGenSeq.incrementAndGet()
        imageView.setTag(ICON_GEN_TAG_KEY, gen)
        clearGlideRequest(cl, imageView)

        val density = appContext.resources.displayMetrics.density
        val measuredMax = maxOf(imageView.width, imageView.height)
        val lpMax = imageView.layoutParams?.let { lp ->
            maxOf(lp.width.takeIf { it > 0 } ?: 0, lp.height.takeIf { it > 0 } ?: 0)
        } ?: 0
        val fallbackPx = ((if (bigImage) 220f else 56f) * density).toInt()
        val maxDimPx = (measuredMax.takeIf { it > 0 } ?: lpMax.takeIf { it > 0 } ?: fallbackPx)
            .coerceIn(48, 768)
        val cacheKey = "$url#$maxDimPx"

        val prevTag = imageView.getTag(ICON_TAG_KEY) as? String
        if (prevTag != null && prevTag != cacheKey) {
            imageView.setImageDrawable(null)
        }
        imageView.setTag(ICON_TAG_KEY, cacheKey)
        synchronized(memoryIcons) {
            memoryIcons.get(cacheKey)
        }?.let { cached ->
            imageView.scaleType = ImageView.ScaleType.FIT_CENTER
            imageView.setImageBitmap(cached)
            return
        }

        val viewRef = WeakReference(imageView)
        iconExecutor.execute {
            val bmp = loadOrFetchIcon(appContext, url, maxDimPx) ?: return@execute
            synchronized(memoryIcons) {
                memoryIcons.put(cacheKey, bmp)
            }
            mainHandler.post {
                val target = viewRef.get() ?: return@post
                if (target.getTag(ICON_TAG_KEY) == cacheKey && target.getTag(ICON_GEN_TAG_KEY) == gen) {
                    target.scaleType = ImageView.ScaleType.FIT_CENTER
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun loadOrFetchIcon(appContext: Context, url: String, maxDimPx: Int): Bitmap? {
        val dir = File(appContext.cacheDir, "bridge_scale_icons")
        val fileName = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) } + ".png"
        val cacheFile = File(dir, fileName)
        val decoded = if (cacheFile.isFile && cacheFile.length() in 1L..MAX_ICON_BYTES.toLong()) {
            runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
        } else {
            null
        } ?: runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000
                readTimeout = 4_000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                val buf = ByteArray(8192)
                val out = ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > MAX_ICON_BYTES) return@runCatching null
                        out.write(buf, 0, n)
                    }
                }
                val bytes = out.toByteArray()
                val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
                val tmp = File(dir, "$fileName.${android.os.Process.myPid()}.${tempFileSeq.incrementAndGet()}.tmp")
                runCatching {
                    dir.mkdirs()
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(cacheFile)) {
                        tmp.delete()
                    }
                }.onFailure {
                    runCatching { tmp.delete() }
                }
                raw
            } finally {
                conn.disconnect()
            }
        }.getOrNull() ?: return null

        val maxSide = maxOf(decoded.width, decoded.height)
        val result = if (maxSide > maxDimPx && maxSide > 0) {
            val scale = maxDimPx.toFloat() / maxSide.toFloat()
            val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
            val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (scaled !== decoded) decoded.recycle()
            scaled
        } else {
            decoded
        }
        result.density = appContext.resources.displayMetrics.densityDpi
        return result
    }
}
