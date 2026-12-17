package io.github.homoland.ohealthconnect.xiaomi

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.R
import io.github.homoland.ohealthconnect.getParcelableExtraCompat
import io.github.homoland.ohealthconnect.device.xiaomi.AuthSource
import io.github.homoland.ohealthconnect.device.xiaomi.ScaleSpec
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MiHomeAuthorizeActivity : Activity() {
    private var request: MiHomeSync.Request? = null
    private var spec: ScaleSpec? = null
    private lateinit var sheetLayout: LinearLayout
    private var headerIconView: ImageView? = null
    @Volatile
    private var loadedIconBitmap: Bitmap? = null
    private var notesExpanded = false
    private val main = Handler(Looper.getMainLooper())
    private val imageExecutor = Executors.newSingleThreadExecutor()
    private var readyReceiver: ResultReceiver? = null
    private var readySent = false
    private var rendered = ""

    private val refresh = object : Runnable {
        override fun run() {
            val r = request ?: return
            val state = "${r.active}:${r.state}:${r.busy}:${r.sourcePreference}:${r.activeSource}:${r.message}:${r.discovered.size}:$notesExpanded"
            if (state != rendered) {
                rendered = state
                render()
            }
            if (!isFinishing) main.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val proof = intent.getParcelableExtraCompat("caller", PendingIntent::class.java)
        val hostUid = try {
            packageManager.getApplicationInfo(BridgeConstants.TARGET_PACKAGE, 0).uid
        } catch (_: Exception) {
            finish()
            return
        }
        val actualCallerValid = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            launchedFromUid == hostUid
        } else {
            true
        }
        if (!actualCallerValid ||
            proof?.creatorUid != hostUid ||
            proof.creatorPackage != BridgeConstants.TARGET_PACKAGE ||
            hostUid / 100000 != applicationInfo.uid / 100000
        ) {
            finish()
            return
        }
        val id = intent.getStringExtra("request").orEmpty()
        val account = intent.getStringExtra("account").orEmpty()
        val model = intent.getStringExtra("model").orEmpty()
        if (!id.matches(Regex("[0-9a-f-]{36}")) || account.length !in 1..256 || !XiaomiModels.needsKey(model)) {
            finish()
            return
        }
        spec = XiaomiModels.spec(model)
        request = MiHomeSync.find(id)?.takeIf { it.account == account && it.model == model }
            ?: MiHomeSync.begin(account, model, id)

        // Persistable grant gives package visibility for optional provider queries;
        // selected credentials are also delivered synchronously via ResultReceiver.
        val uri = Uri.parse("content://$packageName.mihome")
        grantUriPermission(
            BridgeConstants.TARGET_PACKAGE,
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
        )
        val receiver = intent.getParcelableExtraCompat("ready", ResultReceiver::class.java)
        readyReceiver = receiver
        receiver?.send(0, Bundle())

        val p = palette()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { cancelAndFinish() }
        }
        sheetLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = roundedRect(p.sheetBg, dp(24).toFloat(), strokeColor = p.sheetStroke, strokeWidth = dp(1))
            setPadding(dp(18), dp(18), dp(18), dp(18))
            elevation = dp(12).toFloat()
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(12), dp(24), dp(12), dp(12))
            setOnApplyWindowInsetsListener { view, insets ->
                val bottomInset = insets.getInsets(WindowInsets.Type.systemBars()).bottom
                view.setPadding(dp(12), dp(24), dp(12), dp(12) + bottomInset)
                insets
            }
            addView(sheetLayout, MATCH_PARENT, WRAP_CONTENT)
        }
        scrim.addView(
            scroll,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
            },
        )
        setContentView(scrim)
        loadProductIconAsync(spec?.iconUrl)
        render()
    }

    private fun cancelAndFinish() {
        request?.let { r ->
            if (r.state != "READY") MiHomeSync.cancel(r.id)
        }
        finish()
    }

    private fun loadProductIconAsync(url: String?) {
        if (url.isNullOrBlank()) return
        imageExecutor.execute {
            val bmp = runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4_000
                    readTimeout = 4_000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode == 200) {
                        conn.inputStream.use { BitmapFactory.decodeStream(it) }
                    } else {
                        null
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: return@execute
            main.post {
                if (!isFinishing && !isDestroyed) {
                    loadedIconBitmap = bmp
                    headerIconView?.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val r = request ?: return
        if (r.state == "READY") {
            if (!readySent) {
                readySent = true
                readyReceiver?.send(1, MiHomeSync.status(r))
            }
            finish()
            return
        }

        val p = palette()
        val s = spec
        sheetLayout.background = roundedRect(p.sheetBg, dp(24).toFloat(), strokeColor = p.sheetStroke, strokeWidth = dp(1))
        sheetLayout.removeAllViews()

        // 1. Compact Dialog Header (Product Icon + Title/Subtitle)
        sheetLayout.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val iconBox = LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    background = roundedRect(p.softSurface, dp(14).toFloat())
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                        marginEnd = dp(12)
                    }
                }
                val icon = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val bmp = loadedIconBitmap
                    if (bmp != null) setImageBitmap(bmp) else setImageResource(R.drawable.ic_scale_modern)
                    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                }
                headerIconView = icon
                iconBox.addView(icon)
                addView(iconBox)

                val titleCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                }
                titleCol.addView(
                    TextView(context).apply {
                        text = s?.displayName ?: "导入小米体脂秤"
                        setTextColor(p.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                )
                titleCol.addView(
                    TextView(context).apply {
                        text = compactHeaderSubtitle(s)
                        setTextColor(p.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = dp(2)
                        }
                    },
                )
                addView(titleCol)
            },
        )

        // 2.5 Source Switcher (for multi-source scales)
        if (s != null && s.supportedSources.size > 1) {
            val options = listOf(
                MiHomeSync.SourcePreference.AUTO to "自动",
                MiHomeSync.SourcePreference.MI_FITNESS to "小米运动健康",
                MiHomeSync.SourcePreference.MI_HOME to "米家",
            )
            sheetLayout.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    }
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        background = roundedRect(p.softSurface, dp(12).toFloat())
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                    }
                    options.forEach { (pref, label) ->
                        val selected = r.sourcePreference == pref
                        row.addView(
                            TextView(context).apply {
                                text = label
                                gravity = Gravity.CENTER
                                setTextColor(if (selected) p.accent else p.textSecondary)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                                background = if (selected) roundedRect(p.pillSelected, dp(9).toFloat()) else null
                                setPadding(dp(4), dp(7), dp(4), dp(7))
                                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                                setOnClickListener {
                                    if (!r.busy && r.sourcePreference != pref) {
                                        MiHomeSync.setSourcePreference(r, pref)
                                        render()
                                    }
                                }
                            },
                        )
                    }
                    addView(row)
                    addView(
                        TextView(context).apply {
                            text = sourceCapabilityHint(s, r.sourcePreference)
                            setTextColor(p.textSecondary)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            setPadding(dp(2), dp(5), dp(2), 0)
                        },
                    )
                },
            )
        }

        // 3. Compact Inline Status Strip
        val (statusBg, statusFg) = when (r.state) {
            "RUNNING", "LISTED" -> p.accentSoft to p.accent
            "ERROR", "CANCELLED" -> p.errorSoft to p.error
            else -> p.softSurface to p.textSecondary
        }
        sheetLayout.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedRect(statusBg, dp(12).toFloat())
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
                if (r.busy) {
                    addView(
                        ProgressBar(context).apply {
                            isIndeterminate = true
                            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                                marginEnd = dp(8)
                            }
                        },
                    )
                }
                addView(
                    TextView(context).apply {
                        text = r.message
                        setTextColor(statusFg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    },
                )
            },
        )

        // 4. Discovered Device List (only when LISTED)
        if (r.state == "LISTED") {
            val items = r.discovered.ifEmpty {
                val fallbackSource = r.activeSource ?: s?.authSource ?: AuthSource.MI_HOME
                r.devices.map { MiHomeSync.DiscoveredDevice(it, fallbackSource) }
            }
            sheetLayout.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedRect(p.softSurface, dp(14).toFloat())
                    setPadding(dp(14), dp(4), dp(14), dp(4))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(10)
                    }
                    if (items.isEmpty()) {
                        addView(
                            TextView(context).apply {
                                text = "未发现匹配设备，请确认已在对应小米客户端登录绑定。"
                                setTextColor(p.textSecondary)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                                setPadding(0, dp(10), 0, dp(10))
                            },
                        )
                    } else {
                        items.forEachIndexed { idx, item ->
                            val device = item.device
                            val sourceTag = when (item.source) {
                                AuthSource.MI_FITNESS -> "小米运动健康"
                                AuthSource.MI_HOME -> "米家"
                                AuthSource.NONE -> "蓝牙直连"
                            }
                            if (idx > 0) {
                                addView(
                                    View(context).apply {
                                        setBackgroundColor(p.divider)
                                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1)
                                    },
                                )
                            }
                            addView(
                                LinearLayout(context).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    setPadding(0, dp(11), 0, dp(11))
                                    isClickable = !r.busy
                                    setOnClickListener {
                                        if (r.busy) return@setOnClickListener
                                        MiHomeSync.select(applicationContext, r, item) {
                                            runOnUiThread { render() }
                                        }
                                        render()
                                    }
                                    addView(
                                        LinearLayout(context).apply {
                                            orientation = LinearLayout.VERTICAL
                                            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                                            addView(
                                                TextView(context).apply {
                                                    text = device.name
                                                    setTextColor(p.textPrimary)
                                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                                                    typeface = Typeface.DEFAULT_BOLD
                                                },
                                            )
                                            addView(
                                                TextView(context).apply {
                                                    text = "${BridgeLog.maskedMac(device.mac)}，$sourceTag，${device.model}"
                                                    setTextColor(p.textSecondary)
                                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                                    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                                                        topMargin = dp(2)
                                                    }
                                                },
                                            )
                                        },
                                    )
                                    addView(
                                        TextView(context).apply {
                                            text = "绑定"
                                            setTextColor(p.accent)
                                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                            typeface = Typeface.DEFAULT_BOLD
                                            setPadding(dp(10), dp(4), 0, dp(4))
                                        },
                                    )
                                },
                            )
                        }
                    }
                },
            )
        }

        // 5. Collapsible Usage Steps & Limitations Footnote (collapsed by default)
        if (s != null && (s.usageSteps.isNotEmpty() || s.limitations.isNotEmpty())) {
            sheetLayout.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(2), dp(8), dp(2), dp(4))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    }
                    setOnClickListener {
                        notesExpanded = !notesExpanded
                        render()
                    }
                    addView(
                        TextView(context).apply {
                            text = "使用说明与注意事项"
                            setTextColor(p.textSecondary)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                        },
                    )
                    addView(
                        TextView(context).apply {
                            text = if (notesExpanded) "收起 ⌃" else "展开 ⌄"
                            setTextColor(p.textHint)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        },
                    )
                },
            )
            if (notesExpanded) {
                sheetLayout.addView(
                    LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = roundedRect(p.softSurface, dp(12).toFloat())
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = dp(4)
                        }
                        if (s.usageSteps.isNotEmpty()) {
                            addView(noteHeader("使用步骤", p))
                            s.usageSteps.forEachIndexed { idx, step ->
                                addView(noteLine("${idx + 1}. $step", p.textPrimary))
                            }
                        }
                        if (s.limitations.isNotEmpty()) {
                            addView(
                                noteHeader("注意事项", p).apply {
                                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                                        if (s.usageSteps.isNotEmpty()) topMargin = dp(8)
                                    }
                                },
                            )
                            s.limitations.forEach { note ->
                                addView(noteLine("• $note", p.textSecondary))
                            }
                        }
                    },
                )
            }
        }

        // 6. Side-by-Side COUI Pill Action Bar
        sheetLayout.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(14)
                }
                if (!r.active) {
                    addView(
                        primaryPill("返回 OPPO 健康", p) { finish() }.apply {
                            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(44))
                        },
                    )
                    return@apply
                }
                addView(
                    secondaryPill("取消", p) { cancelAndFinish() }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                    },
                )
                if (!r.busy) {
                    addView(
                        primaryPill(if (r.state == "WAITING") "授权并读取" else "重新读取", p) {
                            MiHomeSync.list(applicationContext, r) { runOnUiThread { render() } }
                            render()
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1.4f).apply {
                                marginStart = dp(10)
                            }
                        },
                    )
                }
            },
        )
    }

    private fun compactHeaderSubtitle(spec: ScaleSpec?): String {
        if (spec == null) return "需 root 读取本地设备凭证"
        val source = when {
            spec.supportedSources.size > 1 -> "支持小米运动健康 / 米家"
            spec.authSource == AuthSource.MI_FITNESS -> "从小米运动健康导入"
            spec.authSource == AuthSource.MI_HOME -> "从米家导入"
            else -> "蓝牙直连"
        }
        return "${spec.badge}，$source"
    }

    private fun sourceCapabilityHint(spec: ScaleSpec, preference: MiHomeSync.SourcePreference): String =
        when (spec.model) {
            XiaomiModels.MS3001 -> when (preference) {
                MiHomeSync.SourcePreference.AUTO -> "优先小米运动健康（蓝牙直连），无设备时回退米家"
                MiHomeSync.SourcePreference.MI_FITNESS -> "支持蓝牙直连，上秤自动弹窗，本地算脂与历史同步"
                MiHomeSync.SourcePreference.MI_HOME -> "仅同步米家云端八电极报告（不支持蓝牙直连与上秤自启）"
            }
            XiaomiModels.S800 -> when (preference) {
                MiHomeSync.SourcePreference.AUTO -> "优先米家（支持蓝牙称重 + 云端八电极），回退小米运动健康"
                MiHomeSync.SourcePreference.MI_HOME -> "支持蓝牙称重 + 云端八电极报告同步"
                MiHomeSync.SourcePreference.MI_FITNESS -> "可离线获取蓝牙密钥称重，完整八电极报告仍需米家登录态"
            }
            else -> when (preference) {
                MiHomeSync.SourcePreference.AUTO -> "优先从小米运动健康离线读取，无设备时回退米家云"
                MiHomeSync.SourcePreference.MI_FITNESS -> "从本地数据库离线读取密钥，无需登录米家"
                MiHomeSync.SourcePreference.MI_HOME -> "通过已登录的米家会话拉取密钥"
            }
        }

    private fun noteHeader(title: String, p: Palette) = TextView(this).apply {
        text = title
        setTextColor(p.textPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 0, 0, dp(2))
    }

    private fun noteLine(line: String, color: Int) = TextView(this).apply {
        text = line
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setLineSpacing(dp(2).toFloat(), 1.0f)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(3)
        }
    }

    private fun primaryPill(label: String, p: Palette, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        background = roundedRect(p.accent, dp(22).toFloat())
        stateListAnimator = null
        setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { action() }
    }

    private fun secondaryPill(label: String, p: Palette, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(p.textPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        background = roundedRect(p.softSurface, dp(22).toFloat())
        stateListAnimator = null
        setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { action() }
    }

    private fun roundedRect(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int? = null,
        strokeWidth: Int = 0,
    ) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeColor != null && strokeWidth > 0) setStroke(strokeWidth, strokeColor)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private class Palette(
        val sheetBg: Int,
        val sheetStroke: Int,
        val softSurface: Int,
        val pillSelected: Int,
        val divider: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textHint: Int,
        val accent: Int,
        val accentSoft: Int,
        val error: Int,
        val errorSoft: Int,
    )

    private fun palette(): Palette {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (night) {
            Palette(
                sheetBg = Color.parseColor("#1E1E1E"),
                sheetStroke = Color.parseColor("#1FFFFFFF"),
                softSurface = Color.parseColor("#2C2C2E"),
                pillSelected = Color.parseColor("#3A3A3E"),
                divider = Color.parseColor("#1FFFFFFF"),
                textPrimary = Color.parseColor("#E6FFFFFF"),
                textSecondary = Color.parseColor("#8AFFFFFF"),
                textHint = Color.parseColor("#4DFFFFFF"),
                accent = Color.parseColor("#1A8CFF"),
                accentSoft = Color.parseColor("#261A8CFF"),
                error = Color.parseColor("#FF6C61"),
                errorSoft = Color.parseColor("#24FF6C61"),
            )
        } else {
            Palette(
                sheetBg = Color.parseColor("#FFFFFF"),
                sheetStroke = Color.parseColor("#14000000"),
                softSurface = Color.parseColor("#F2F3F5"),
                pillSelected = Color.parseColor("#FFFFFF"),
                divider = Color.parseColor("#14000000"),
                textPrimary = Color.parseColor("#E6000000"),
                textSecondary = Color.parseColor("#8A000000"),
                textHint = Color.parseColor("#4D000000"),
                accent = Color.parseColor("#0080FF"),
                accentSoft = Color.parseColor("#1A0080FF"),
                error = Color.parseColor("#DB382C"),
                errorSoft = Color.parseColor("#14DB382C"),
            )
        }
    }

    override fun onDestroy() {
        imageExecutor.shutdownNow()
        if (isFinishing) {
            request?.let { r ->
                if (r.state != "READY") MiHomeSync.cancel(r.id)
                else main.postDelayed({ MiHomeSync.clearSecrets(r.id) }, 1_500L)
            }
        }
        super.onDestroy()
    }
}
