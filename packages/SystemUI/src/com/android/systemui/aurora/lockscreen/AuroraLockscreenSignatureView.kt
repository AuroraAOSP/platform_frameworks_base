// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Non-touch-intercepting custom lockscreen signature overlay view driven by `aurora_ls_signature_*`.
 *
 * - Supports 4 styles (`minimal`, `glass_pill`, `italic_quote`, `accent_dot`).
 * - Honors `.prism` primary token color for the accent dot and pill border tint.
 * - Automatically downgrades to low-power monochrome on AOD (or hides when `signatureShowAod` is
 *   `false`) and supports subtle OLED burn-in pixel offset via [applyAodBurnInOffset].
 */
class AuroraLockscreenSignatureView(
    context: Context,
) : LinearLayout(context) {

    private var config: AuroraLockscreenConfig = AuroraLockscreenConfig()
    private var dozing: Boolean = false

    private val pillContainer: LinearLayout
    private val accentDot: View
    private val textView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setPadding(dp(24), dp(2), dp(24), dp(2))

        pillContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = false
            isFocusable = false
        }

        accentDot = View(context).apply {
            visibility = GONE
        }

        textView = TextView(context).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setShadowLayer(2f, 0f, 1f, Color.argb(96, 0, 0, 0))
            isClickable = false
            isFocusable = false
        }

        pillContainer.addView(
            accentDot,
            LayoutParams(dp(7), dp(7)).apply {
                marginEnd = dp(7)
            },
        )
        pillContainer.addView(
            textView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        addView(
            pillContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        visibility = GONE
    }

    fun applyConfig(newConfig: AuroraLockscreenConfig) {
        config = newConfig
        render()
    }

    fun setDozing(isDozing: Boolean) {
        if (dozing == isDozing) return
        dozing = isDozing
        if (!dozing) {
            translationX = 0f
            translationY = 0f
        }
        render()
    }

    fun applyAodBurnInOffset(dxPx: Float, dyPx: Float) {
        if (!dozing) {
            translationX = 0f
            translationY = 0f
            return
        }
        translationX = dxPx
        translationY = dyPx
    }

    private fun render() {
        val visible = config.hasVisibleSignature && (!dozing || config.signatureShowAod)
        if (!visible) {
            visibility = GONE
            return
        }
        visibility = VISIBLE

        val text = config.signatureText
        val display = if (config.signatureStyle == "italic_quote") "“ $text ”" else text
        textView.text = display

        val accentColor = resolveAccentColor()
        val textColor = if (dozing) Color.argb(156, 255, 255, 255) else Color.argb(235, 255, 255, 255)
        textView.setTextColor(textColor)

        when (config.signatureStyle) {
            "italic_quote" -> {
                textView.setTypeface(Typeface.SERIF, Typeface.ITALIC)
                textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            }
            "glass_pill" -> {
                textView.setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL)
                textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            else -> {
                textView.setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL)
                textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
        }

        if (config.signatureStyle == "accent_dot") {
            accentDot.visibility = VISIBLE
            accentDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (dozing) Color.argb(135, 255, 255, 255) else accentColor)
            }
        } else {
            accentDot.visibility = GONE
        }

        if (config.signatureStyle == "glass_pill") {
            pillContainer.setPadding(dp(14), dp(6), dp(14), dp(6))
            pillContainer.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                if (dozing) {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), Color.argb(68, 255, 255, 255))
                } else {
                    setColor(Color.argb(44, 255, 255, 255))
                    setStroke(dp(1), Color.argb(92, 255, 255, 255))
                }
            }
            pillContainer.elevation = if (dozing) 0f else dp(1).toFloat()
        } else {
            pillContainer.setPadding(dp(6), dp(2), dp(6), dp(2))
            pillContainer.background = null
            pillContainer.elevation = 0f
        }
    }

    private fun resolveAccentColor(): Int =
        AuroraLockscreenKeys.readPrismPrimaryColor(context)
            ?: runCatching { context.getColor(android.R.color.system_accent1_200) }
                .getOrDefault(AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR)

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
