package io.github.homoland.ohealthscalebridge.hook.oppo

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import io.github.homoland.ohealthscalebridge.BridgeConstants
import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthscalebridge.hook.XposedApi
import io.github.homoland.ohealthscalebridge.store.BridgeBindingStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Aligns data-source display labels (replacing generic "薄荷健康体脂秤" / raw model IDs)
 * and loads official Xiaomi scale icons into host bound-device views (`download.c.c`).
 */
internal object ScaleDisplayHook {
    private const val GENERIC_BOOHEE_NAME = "薄荷健康体脂秤"
    private const val ICON_TAG_KEY = 0x5A1C3E01
    private const val MAX_ICON_BYTES = 4 * 1024 * 1024
    private val memoryIcons = LruCache<String, Bitmap>(16)
    private val iconExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "ScaleIconLoader").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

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

        val downloadManagerClass = XposedApi.findClass(cl, OppoHostContract.WEIGHT_SCALE_DOWNLOAD_MANAGER)
        XposedApi.hookAll(downloadManagerClass, "c") { chain ->
            val model = chain.args.firstOrNull { arg ->
                arg is String && XiaomiModels.spec(arg)?.iconUrl != null
            } as? String ?: return@hookAll chain.proceed()
            val bigImage = (chain.args.getOrNull(3) as? Boolean) == true
            val spec = XiaomiModels.spec(model)
            val iconUrl = (if (bigImage) spec?.bigIconUrl ?: spec?.iconUrl else spec?.iconUrl)
                ?: return@hookAll chain.proceed()
            val imageView = chain.args.firstOrNull { it is ImageView } as? ImageView
                ?: return@hookAll chain.proceed()
            val hostActivity = chain.args.firstOrNull { it is Context } as? Context
                ?: imageView.context
            bindScaleIconAsync(hostActivity.applicationContext, imageView, iconUrl, bigImage)
            null
        }

        BridgeLog.i("scale display hooks installed (6.11.11)")
    }

    private fun patchDeviceInfoIntent(cl: ClassLoader, activity: Activity) {
        val intent = activity.intent ?: return
        val keys = runCatching { cl.loadClass(OppoHostContract.SCALE_MODEL_KEYS) }.getOrNull()
        val keyName = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_NAME") as? String } ?: "body_fat_device_name"
        val keyModel = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_MODEL") as? String } ?: "body_fat_device_model"
        val keyMac = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_MAC") as? String } ?: "body_fat_device_mac"

        val currentName = intent.getStringExtra(keyName) ?: intent.getStringExtra("device_name")
        if (!needsDisplayNameReplacement(currentName)) return

        val explicitModel = intent.getStringExtra(keyModel) ?: intent.getStringExtra("model")
        val mac = intent.getStringExtra(keyMac) ?: intent.getStringExtra("mac") ?: intent.getStringExtra("device_mac")
        val resolved = displayNameForModel(explicitModel) ?: resolveDisplayName(
            currentName = currentName,
            mac = mac,
            bodyDetail = null,
            boundModelByMac = { m -> boundModel(cl, activity.applicationContext, m) },
        ) ?: return

        intent.putExtra(keyName, resolved)
    }

    private fun boundModel(cl: ClassLoader, context: Context?, mac: String): String? {
        if (context == null || mac.isBlank()) return null
        val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return null
        return BridgeBindingStore.model(context, account, mac)
    }

    internal fun needsDisplayNameReplacement(currentName: String?): Boolean {
        val trimmed = currentName?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == GENERIC_BOOHEE_NAME) return true
        return displayNameForModel(trimmed) != null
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
        for (spec in XiaomiModels.specs) {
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

    private fun bindScaleIconAsync(
        appContext: Context,
        imageView: ImageView,
        url: String,
        bigImage: Boolean,
    ) {
        val density = appContext.resources.displayMetrics.density
        val measuredMax = maxOf(imageView.width, imageView.height)
        val lpMax = imageView.layoutParams?.let { lp ->
            maxOf(lp.width.takeIf { it > 0 } ?: 0, lp.height.takeIf { it > 0 } ?: 0)
        } ?: 0
        val fallbackPx = ((if (bigImage) 220f else 56f) * density).toInt()
        val maxDimPx = (measuredMax.takeIf { it > 0 } ?: lpMax.takeIf { it > 0 } ?: fallbackPx)
            .coerceIn(48, 768)
        val cacheKey = "$url#$maxDimPx"

        imageView.setTag(ICON_TAG_KEY, cacheKey)
        synchronized(memoryIcons) {
            memoryIcons.get(cacheKey)
        }?.let { cached ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                imageView.scaleType = ImageView.ScaleType.FIT_CENTER
                imageView.setImageBitmap(cached)
            } else {
                mainHandler.post {
                    if (imageView.getTag(ICON_TAG_KEY) == cacheKey) {
                        imageView.scaleType = ImageView.ScaleType.FIT_CENTER
                        imageView.setImageBitmap(cached)
                    }
                }
            }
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
                if (target.getTag(ICON_TAG_KEY) == cacheKey) {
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
                runCatching {
                    dir.mkdirs()
                    cacheFile.writeBytes(bytes)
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
