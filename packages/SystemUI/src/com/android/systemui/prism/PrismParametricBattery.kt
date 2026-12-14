// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.statusbar.pipeline.battery.shared.ui.BatteryColors
import kotlin.math.max
import kotlin.math.min

@Composable
fun PrismParametricBattery(
    level: Int,
    isCharging: Boolean,
    isPowerSave: Boolean,
    colors: BatteryColors,
    spec: PrismSystemTheme.StatusBarBattery,
    modifier: Modifier = Modifier,
) {
    if (spec.style == "hidden") return

    val clampedLevel = level.coerceIn(0, 100)
    val foreground = colors.fill
    val activeFillColor =
        when {
            isCharging && spec.chargingColor != null -> Color(spec.chargingColor)
            isPowerSave && spec.powerSaveColor != null -> Color(spec.powerSaveColor)
            clampedLevel <= spec.lowThreshold && spec.lowColor != null -> Color(spec.lowColor)
            else -> foreground
        }
    val percentText = if (spec.showPercentSign) "$clampedLevel%" else "$clampedLevel"
    val percentWeight = FontWeight(spec.percentFontWeight.coerceIn(300, 800))

    if (spec.style == "text_only") {
        Text(
            text = percentText,
            color = activeFillColor,
            fontSize = spec.percentTextSizeSp.sp,
            fontWeight = percentWeight,
            fontFeatureSettings = "tnum",
            modifier = modifier,
        )
        return
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        modifier = modifier,
    ) {
        if (spec.percentMode == "start") {
            Text(
                text = percentText,
                color = foreground,
                fontSize = spec.percentTextSizeSp.sp,
                fontWeight = percentWeight,
                fontFeatureSettings = "tnum",
            )
        }

        val totalWidthDp =
            when (spec.style) {
                "circle", "ring", "vertical" -> spec.heightDp
                else -> spec.widthDp + if (spec.capPosition == "end") spec.capWidthDp + 0.8f else 0f
            }
        val totalHeightDp =
            when (spec.style) {
                "vertical" -> spec.widthDp + if (spec.capPosition == "top") spec.capWidthDp + 0.8f else 0f
                else -> spec.heightDp
            }

        Canvas(modifier = Modifier.size(width = totalWidthDp.dp, height = totalHeightDp.dp)) {
            when (spec.style) {
                "circle", "ring" -> drawRingBattery(clampedLevel, foreground, activeFillColor, spec)
                "vertical" -> drawVerticalBattery(clampedLevel, isCharging, foreground, activeFillColor, spec)
                else -> drawHorizontalBattery(clampedLevel, isCharging, foreground, activeFillColor, spec)
            }
        }

        if (spec.percentMode == "end") {
            Text(
                text = percentText,
                color = foreground,
                fontSize = spec.percentTextSizeSp.sp,
                fontWeight = percentWeight,
                fontFeatureSettings = "tnum",
            )
        }
    }
}

private fun DrawScope.drawHorizontalBattery(
    level: Int, isCharging: Boolean, foreground: Color, fillColor: Color, spec: PrismSystemTheme.StatusBarBattery,
) {
    val strokePx = spec.strokeWidthDp.dp.toPx()
    val halfStroke = strokePx / 2f
    val capW = if (spec.capPosition == "end") spec.capWidthDp.dp.toPx() else 0f
    val capGap = if (capW > 0f) 0.8.dp.toPx() else 0f
    val bodyW = max(1f, size.width - capW - capGap)
    val bodyH = size.height
    val cornerPx = spec.cornerRadiusDp.dp.toPx()

    drawRoundRect(
        color = foreground,
        topLeft = Offset(halfStroke, halfStroke),
        size = Size(max(1f, bodyW - strokePx), max(1f, bodyH - strokePx)),
        cornerRadius = CornerRadius(cornerPx, cornerPx),
        style = Stroke(width = strokePx),
    )

    if (capW > 0f) {
        val capH = max(2f, bodyH * spec.capHeightFraction.coerceIn(0.25f, 0.7f))
        val capTop = (bodyH - capH) / 2f
        val capRadius = spec.capCornerRadiusDp.dp.toPx()
        drawRoundRect(
            color = foreground,
            topLeft = Offset(bodyW + capGap, capTop),
            size = Size(capW, capH),
            cornerRadius = CornerRadius(capRadius, capRadius),
        )
    }

    val insetPx = strokePx + spec.fillInsetDp.dp.toPx()
    val innerW = max(0f, bodyW - insetPx * 2f)
    val innerH = max(0f, bodyH - insetPx * 2f)
    val innerCorner = max(0f, cornerPx - insetPx * 0.6f)
    val fraction = level / 100f

    if (innerW > 0f && innerH > 0f && fraction > 0f) {
        if (spec.fillStyle == "segmented") {
            val segs = spec.segmentCount.coerceIn(3, 10)
            val gapPx = spec.segmentGapDp.dp.toPx()
            val segW = max(1f, (innerW - gapPx * (segs - 1)) / segs)
            val litSegs = kotlin.math.ceil(fraction * segs).toInt().coerceIn(1, segs)
            for (i in 0 until litSegs) {
                val left = insetPx + i * (segW + gapPx)
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset(left, insetPx),
                    size = Size(segW, innerH),
                    cornerRadius = CornerRadius(innerCorner * 0.5f, innerCorner * 0.5f),
                )
            }
        } else {
            drawRoundRect(
                color = fillColor,
                topLeft = Offset(insetPx, insetPx),
                size = Size(max(1f, innerW * fraction), innerH),
                cornerRadius = CornerRadius(innerCorner, innerCorner),
            )
        }
    }

    if (isCharging && (spec.chargingGlyph == "bolt_inside" || spec.chargingGlyph == "plug_inside")) {
        drawChargingBolt(bodyW / 2f, bodyH / 2f, innerH * 0.85f, if (fraction > 0.55f) Color.Black.copy(alpha = 0.85f) else foreground)
    }
}

private fun DrawScope.drawVerticalBattery(
    level: Int, isCharging: Boolean, foreground: Color, fillColor: Color, spec: PrismSystemTheme.StatusBarBattery,
) {
    val strokePx = spec.strokeWidthDp.dp.toPx()
    val halfStroke = strokePx / 2f
    val capH = if (spec.capPosition == "top") spec.capWidthDp.dp.toPx() else 0f
    val capGap = if (capH > 0f) 0.8.dp.toPx() else 0f
    val bodyTop = capH + capGap
    val bodyH = max(1f, size.height - bodyTop)
    val bodyW = size.width
    val cornerPx = spec.cornerRadiusDp.dp.toPx()

    if (capH > 0f) {
        val capW = max(2f, bodyW * spec.capHeightFraction.coerceIn(0.25f, 0.7f))
        drawRoundRect(
            color = foreground,
            topLeft = Offset((bodyW - capW) / 2f, 0f),
            size = Size(capW, capH),
            cornerRadius = CornerRadius(spec.capCornerRadiusDp.dp.toPx(), spec.capCornerRadiusDp.dp.toPx()),
        )
    }

    drawRoundRect(
        color = foreground,
        topLeft = Offset(halfStroke, bodyTop + halfStroke),
        size = Size(max(1f, bodyW - strokePx), max(1f, bodyH - strokePx)),
        cornerRadius = CornerRadius(cornerPx, cornerPx),
        style = Stroke(width = strokePx),
    )

    val insetPx = strokePx + spec.fillInsetDp.dp.toPx()
    val innerW = max(0f, bodyW - insetPx * 2f)
    val innerH = max(0f, bodyH - insetPx * 2f)
    val fraction = level / 100f
    if (innerW > 0f && innerH > 0f && fraction > 0f) {
        val fillH = max(1f, innerH * fraction)
        drawRoundRect(
            color = fillColor,
            topLeft = Offset(insetPx, bodyTop + insetPx + (innerH - fillH)),
            size = Size(innerW, fillH),
            cornerRadius = CornerRadius(max(0f, cornerPx - insetPx * 0.5f)),
        )
    }

    if (isCharging && spec.chargingGlyph == "bolt_inside") {
        drawChargingBolt(bodyW / 2f, bodyTop + bodyH / 2f, innerH * 0.5f, foreground)
    }
}

private fun DrawScope.drawRingBattery(
    level: Int, foreground: Color, fillColor: Color, spec: PrismSystemTheme.StatusBarBattery,
) {
    val strokePx = max(1.5.dp.toPx(), spec.strokeWidthDp.dp.toPx())
    val diameter = min(size.width, size.height) - strokePx
    val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
    val arcSize = Size(diameter, diameter)

    drawArc(foreground.copy(alpha = 0.25f), 0f, 360f, false, topLeft, arcSize, style = Stroke(width = strokePx))
    drawArc(fillColor, -90f, 360f * (level / 100f), false, topLeft, arcSize, style = Stroke(width = strokePx, cap = StrokeCap.Round))
}

private fun DrawScope.drawChargingBolt(cx: Float, cy: Float, h: Float, color: Color) {
    val halfH = h / 2f
    val w = h * 0.55f
    val bolt = Path().apply {
        moveTo(cx + w * 0.15f, cy - halfH)
        lineTo(cx - w * 0.45f, cy + h * 0.05f)
        lineTo(cx + w * 0.02f, cy + h * 0.05f)
        lineTo(cx - w * 0.15f, cy + halfH)
        lineTo(cx + w * 0.45f, cy - h * 0.05f)
        lineTo(cx - w * 0.02f, cy - h * 0.05f)
        close()
    }
    drawPath(bolt, color = color)
}
