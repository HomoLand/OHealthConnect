package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Activity
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore

/**
 * Injects bound bridged-scale usage tips into OPPO Health's scale FAQ page
 * and adjusts inaccurate native bullet wording.
 */
internal object ScaleFaqHook {
    private const val TAG_INJECTED = 0x4F484651 // "OHFQ"

    fun install(cl: ClassLoader) {
        val activityClass = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_FAQ_ACTIVITY)
        XposedApi.hookAfter(activityClass, "onCreate") { chain, _ ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter Unit
            activity.window?.decorView?.post {
                runCatching { enhanceFaq(cl, activity) }
                    .onFailure { BridgeLog.e("scale FAQ enhance failed", it) }
            }
            Unit
        }
        BridgeLog.i("scale FAQ hook installed (${OppoHostContract.current.profileId})")
    }

    private fun enhanceFaq(cl: ClassLoader, activity: Activity) {
        val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return
        val boundModels = BridgeBindingStore.devices(activity.applicationContext, account).values.toList()
        if (boundModels.isEmpty()) return

        val container = findFaqContainer(activity.window?.decorView) ?: return
        if (container.getTag(TAG_INJECTED) == true) return
        container.setTag(TAG_INJECTED, true)

        val hasXiaomi = boundModels.any { !it.equals(BridgeConstants.AFU_MODEL, ignoreCase = true) }
        val (titleColor, bodyColor) = extractColors(container)
        rewriteExistingTexts(container, hasXiaomi)

        val sections = ScaleFaqContent.buildSections(boundModels)
        if (sections.isEmpty()) return

        val density = activity.resources.displayMetrics.density
        val dp4 = (4f * density).toInt()
        val dp6 = (6f * density).toInt()
        val dp12 = (12f * density).toInt()
        val dp26 = (26f * density).toInt()

        // Push the original top title down to keep consistent section spacing.
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            val lp = child.layoutParams as? LinearLayout.LayoutParams
            if (lp != null) {
                lp.topMargin = dp26
                child.layoutParams = lp
            }
            break
        }

        val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        var insertIndex = 0
        sections.forEachIndexed { sectionIndex, section ->
            val titleView = TextView(activity).apply {
                text = section.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(titleColor)
                typeface = mediumTypeface
                setLineSpacing(dp4.toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = if (sectionIndex == 0) dp12 else dp26
                }
            }
            container.addView(titleView, insertIndex++)

            section.paragraphs.forEachIndexed { paragraphIndex, body ->
                val bodyView = TextView(activity).apply {
                    text = body
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(bodyColor)
                    setLineSpacing(dp4.toFloat(), 1f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = if (paragraphIndex == 0) dp6 else dp4
                    }
                }
                container.addView(bodyView, insertIndex++)
            }
        }
    }

    private fun findFaqContainer(root: View?): LinearLayout? {
        val scrollView = findNestedScrollView(root) ?: return null
        for (i in 0 until scrollView.childCount) {
            val child = scrollView.getChildAt(i)
            if (child is LinearLayout && child.orientation == LinearLayout.VERTICAL) {
                return child
            }
        }
        return null
    }

    private fun findNestedScrollView(view: View?): ViewGroup? {
        if (view !is ViewGroup) return null
        if (view.javaClass.name.endsWith("NestedScrollView")) return view
        for (i in 0 until view.childCount) {
            findNestedScrollView(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun extractColors(container: LinearLayout): Pair<Int, Int> {
        val thresholdPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            13.5f,
            container.resources.displayMetrics,
        )
        var titleColor: Int? = null
        var bodyColor: Int? = null
        for (i in 0 until container.childCount) {
            val tv = container.getChildAt(i) as? TextView ?: continue
            if (tv.textSize >= thresholdPx && titleColor == null) {
                titleColor = tv.currentTextColor
            } else if (tv.textSize < thresholdPx && bodyColor == null) {
                bodyColor = tv.currentTextColor
            }
            if (titleColor != null && bodyColor != null) break
        }
        val resolvedTitle = titleColor ?: 0xFF000000.toInt()
        val resolvedBody = bodyColor ?: 0x99000000.toInt()
        return resolvedTitle to resolvedBody
    }

    private fun rewriteExistingTexts(container: LinearLayout, hasXiaomi: Boolean) {
        for (i in 0 until container.childCount) {
            val tv = container.getChildAt(i) as? TextView ?: continue
            val current = tv.text?.toString() ?: continue
            val rewritten = ScaleFaqContent.rewriteNativeFaqText(
                original = current,
                hasBridgedScales = true,
                hasXiaomiScales = hasXiaomi,
            )
            if (rewritten != null) {
                tv.text = rewritten
            }
        }
    }
}
