// SPDX-License-Identifier: Apache-2.0

package com.android.systemui.statusbar

import android.graphics.Rect
import android.os.IBinder
import android.util.Log
import android.view.SurfaceControl
import android.view.View
import com.android.systemui.res.R
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Places a compositor backdrop effect below the shade's own content. */
internal class AuroraShadeGlass(onLayoutChanged: () -> Unit) : View.OnAttachStateChangeListener {
    private var view: View? = null
    private var parent: SurfaceControl? = null
    private var effect: SurfaceControl? = null
    private var shader: IBinder? = null
    private var failed = false
    private val location = IntArray(2)
    private val bounds = Rect()
    private val lastBounds = Rect()
    private var lastDepth = -1
    private var lastRadius = -1f
    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        onLayoutChanged()
    }
    val isActive: Boolean
        get() = effect != null

    fun attach(root: View) {
        if (root === view) return
        view?.let {
            it.removeOnAttachStateChangeListener(this)
            it.removeOnLayoutChangeListener(layoutListener)
        }
        release()
        view = root
        failed = false
        root.addOnAttachStateChangeListener(this)
        root.addOnLayoutChangeListener(layoutListener)
    }

    fun update(expansion: Float) {
        if (expansion <= 0f || failed) {
            release()
            return
        }
        val root = view ?: return
        val surface = root.viewRootImpl?.surfaceControl
        val frame = root.findViewById<View>(R.id.qs_frame)
        if (surface == null || !surface.isValid || frame == null || !frame.isShown ||
            !frame.getLocalVisibleRect(bounds)) {
            release()
            return
        }
        frame.getLocationInSurface(location)
        bounds.offset(location[0], location[1])
        val density = root.resources.displayMetrics.density
        val depth = (18f * density * expansion).roundToInt()
        if (depth == 0 || bounds.isEmpty) {
            release()
            return
        }
        if (parent !== surface) release()
        val radius = minOf(28f * density, minOf(bounds.width(), bounds.height()) / 2f)
        if (effect != null && bounds == lastBounds && depth == lastDepth && radius == lastRadius) {
            return
        }

        try {
            val token = shader ?: SurfaceControl.registerShader("AuroraShadeGlass", SHADER)
                ?.also { shader = it }
                ?: error("Could not register shade glass shader")
            val layer = effect ?: SurfaceControl.Builder()
                .setName("AuroraShadeGlass")
                .setParent(surface)
                .setEffectLayer()
                .setHidden(true)
                .build().also {
                    effect = it
                    parent = surface
                }
            val uniforms = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
                .putFloat(bounds.width().toFloat()).putFloat(bounds.height().toFloat())
                .putFloat(radius).putFloat(depth.toFloat()).array()
            SurfaceControl.Transaction().use { transaction ->
                transaction.setLayer(layer, -1)
                    .setPosition(layer, bounds.left.toFloat(), bounds.top.toFloat())
                    .setWindowCrop(layer, bounds.width(), bounds.height())
                    .setCornerRadius(layer, radius)
                    .setPostProcess(layer, token, uniforms, SurfaceControl.Transaction.SAMPLE_BEHIND)
                    .show(layer)
                    .apply()
            }
            lastBounds.set(bounds)
            lastDepth = depth
            lastRadius = radius
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not apply shade glass", error)
            release()
            failed = true
        }
    }

    override fun onViewAttachedToWindow(view: View) {
        failed = false
    }

    override fun onViewDetachedFromWindow(view: View) {
        release()
        shader?.let { token ->
            runCatching { SurfaceControl.unregisterShader(token) }
                .onFailure { Log.w(TAG, "Could not unregister shade glass shader", it) }
        }
        shader = null
    }

    private fun release() {
        effect?.let { layer ->
            try {
                if (layer.isValid) {
                    SurfaceControl.Transaction().use { it.remove(layer).apply() }
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "Could not remove shade glass layer", error)
            } finally {
                layer.release()
            }
        }
        effect = null
        parent = null
        lastDepth = -1
    }

    companion object {
        const val SETTING = "aurora_qs_glass"
        private const val TAG = "AuroraShadeGlass"

        // Rounded rectangle distance field. Bend the sampled coordinates at the rim and
        // separate the color channels slightly to simulate the glass lens.
        private val SHADER = """
            uniform shader inLayer;
            uniform float4 geometry;

            float edgeDistance(float2 p) {
                float2 q = abs(p - geometry.xy * 0.5) - geometry.xy * 0.5 + geometry.z;
                return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - geometry.z;
            }

            half4 main(float2 p) {
                float width = max(geometry.z * 1.6, 1.0);
                float rim = 1.0 - smoothstep(0.0, width, -edgeDistance(p));
                float2 grad = float2(
                    edgeDistance(p + float2(1.0, 0.0)) - edgeDistance(p - float2(1.0, 0.0)),
                    edgeDistance(p + float2(0.0, 1.0)) - edgeDistance(p - float2(0.0, 1.0)));
                float2 bend = grad / max(length(grad), 0.01) * geometry.w * rim * rim;
                half4 color = inLayer.eval(p - bend);
                color.r = inLayer.eval(p - bend * 1.08).r;
                color.b = inLayer.eval(p - bend * 0.92).b;
                color.rgb = mix(clamp(color.rgb, half3(0.0), half3(color.a)),
                    half3(color.a), half(rim * 0.06));
                return color;
            }
        """.trimIndent()
    }
}
