/*
 * Copyright (C) 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.ui.preview

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.LayoutInflater
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewGroup
import com.android.keyguard.ClockEventController
import com.android.systemui.clocks.ClockStyle
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.keyguard.domain.interactor.KeyguardClockInteractor
import com.android.systemui.prism.LockscreenClockFace
import com.android.systemui.plugins.keyguard.ui.clocks.ClockController
import com.android.systemui.plugins.keyguard.ui.clocks.ThemeConfig
import com.android.systemui.res.R
import com.android.systemui.shared.clocks.ClockRegistry
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider
import kotlin.math.min
import kotlin.math.roundToInt

@SysUISingleton
class HomeClockRenderer
@Inject
constructor(
    @Application private val context: Context,
    private val clockRegistry: ClockRegistry,
    private val clockEvents: Provider<ClockEventController>,
    private val clockInteractor: KeyguardClockInteractor,
    clockFace: Optional<LockscreenClockFace>,
) {
    private val clockFace = clockFace.orElse(null)
    private val main = Handler(Looper.getMainLooper())

    fun open(request: Bundle): Bundle? {
        val token = request.getBinder(KEY_HOST_TOKEN)
        val width = request.getInt(KEY_WIDTH)
        val height = request.getInt(KEY_HEIGHT)
        if (width <= 0 || height <= 0) return null
        val displayId = request.getInt(KEY_DISPLAY_ID, Display.DEFAULT_DISPLAY)
        val client = request.getParcelable(KEY_CALLBACK, Messenger::class.java)
        var result: Bundle? = null
        val done = CountDownLatch(1)
        main.post {
            result = runCatching { Session(token, displayId, width, height, client).reply() }
                .onFailure { Log.e(TAG, "Could not open a home clock", it) }
                .getOrNull()
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        return result
    }

    private inner class Session(
        token: IBinder?,
        displayId: Int,
        width: Int,
        height: Int,
        private val client: Messenger?,
    ) : Handler.Callback {
        private val display =
            context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
        private val host = SurfaceControlViewHost(context, display, token)
        private val frame = FitFrame(context) { sendState() }
        private val messenger = Messenger(Handler(Looper.getMainLooper(), this))
        private var clock: ClockController? = null
        private var events: ClockEventController? = null
        private var fluid = false
        private var closed = false

        private val ticker =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    clock?.largeClock?.events?.onTimeTick()
                    frame.postDelayed({ sendState() }, TICK_SETTLE_MS)
                }
            }

        private val styleObserver =
            object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) = build()
            }

        private val faceListener =
            object : ClockRegistry.ClockChangeListener {
                override fun onCurrentClockChanged() {
                    main.post { build() }
                }
            }

        init {
            build()
            host.setView(frame, width, height)
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_TIME_TICK)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                }
            context.registerReceiver(ticker, filter, Context.RECEIVER_EXPORTED)
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(ClockStyle.CLOCK_STYLE_KEY),
                false,
                styleObserver,
            )
            clockRegistry.registerClockChangeListener(faceListener)
            runCatching { client?.binder?.linkToDeath({ main.post { close() } }, 0) }
        }

        fun reply(): Bundle =
            Bundle().apply {
                putParcelable(KEY_SURFACE_PACKAGE, host.surfacePackage)
                putParcelable(KEY_CALLBACK, messenger)
            }

        private fun build() {
            if (closed) return
            frame.removeAllViews()
            events?.clock = null
            events?.unregisterListeners()
            events = null
            clock = null
            val style = Settings.Secure.getInt(context.contentResolver, ClockStyle.CLOCK_STYLE_KEY, 0)
            fluid = style == 0 && clockFace?.isEnabled == true
            when {
                style != 0 -> {
                    val view =
                        LayoutInflater.from(context).inflate(R.layout.keyguard_clock_style, null)
                            as ClockStyle
                    view.forHome = true
                    frame.show(view, null) { view.clockView }
                }
                fluid -> Unit
                else -> {
                    val face = clockRegistry.createCurrentClock(context)
                    val dark = wallpaperIsDark()
                    face.largeClock.events.onThemeChanged(ThemeConfig(dark, clockRegistry.seedColor))
                    events =
                        clockEvents.get().also {
                            it.isPreview = true
                            it.registerListeners()
                            it.clock = face
                        }
                    face.largeClock.events.onTimeTick()
                    clock = face
                    // Do not inherit transient lockscreen largeClock view dimensions (which may be
                    // shrunk/padded by notifications or AOD); let FitFrame measure cleanly and crop.
                    (face.largeClock.view.parent as? ViewGroup)?.removeView(face.largeClock.view)
                    frame.show(face.largeClock.view, null) { face.largeClock.view }
                }
            }
            sendState()
        }

        private fun sendState() {
            val client = client ?: return
            val state =
                Bundle().apply {
                    putBoolean(KEY_FLUID, fluid)
                    frame.contentRect()?.let { putParcelable(KEY_CLOCK_RECT, it) }
                    frame.snapshot()?.let { putParcelable(KEY_SNAPSHOT, it) }
                }
            try {
                client.send(Message.obtain(null, MSG_STATE).apply { data = state })
            } catch (e: RemoteException) {
                main.post { close() }
            }
        }

        override fun handleMessage(message: Message): Boolean {
            when (message.what) {
                MSG_RESIZE -> {
                    val width = message.arg1
                    val height = message.arg2
                    if (width > 0 && height > 0 && !closed) host.relayout(width, height)
                }
                MSG_DESTROY -> close()
            }
            return true
        }

        private fun close() {
            if (closed) return
            closed = true
            runCatching { context.unregisterReceiver(ticker) }
            context.contentResolver.unregisterContentObserver(styleObserver)
            clockRegistry.unregisterClockChangeListener(faceListener)
            events?.clock = null
            events?.unregisterListeners()
            host.release()
        }

        private fun wallpaperIsDark(): Boolean {
            val colors =
                WallpaperManager.getInstance(context)
                    .getWallpaperColors(WallpaperManager.FLAG_SYSTEM) ?: return true
            return colors.colorHints and WallpaperColors.HINT_SUPPORTS_DARK_TEXT == 0
        }
    }

    private class FitFrame(context: Context, private val onLaidOut: () -> Unit) : ViewGroup(context) {
        private var face: View? = null
        private var faceSize: Pair<Int, Int>? = null
        private var content: () -> View? = { null }

        init {
            clipChildren = false
        }

        fun show(view: View, size: Pair<Int, Int>?, clock: () -> View?) {
            face = view
            faceSize = size
            content = clock
            addView(view)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val screen = resources.displayMetrics
            val size = faceSize
            face?.measure(
                MeasureSpec.makeMeasureSpec(size?.first ?: screen.widthPixels, MeasureSpec.EXACTLY),
                if (size != null) MeasureSpec.makeMeasureSpec(size.second, MeasureSpec.EXACTLY)
                else MeasureSpec.makeMeasureSpec(screen.heightPixels, MeasureSpec.AT_MOST),
            )
            setMeasuredDimension(
                MeasureSpec.getSize(widthMeasureSpec),
                MeasureSpec.getSize(heightMeasureSpec),
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val face = face ?: return
            face.layout(0, 0, face.measuredWidth, face.measuredHeight)
            val clock = clockRect(face) ?: Rect(0, 0, face.measuredWidth, face.measuredHeight)
            if (clock.isEmpty) return
            val scale = min(width / clock.width().toFloat(), height / clock.height().toFloat())
            face.pivotX = 0f
            face.pivotY = 0f
            face.scaleX = scale
            face.scaleY = scale
            face.translationX = (width - clock.width() * scale) / 2f - clock.left * scale
            face.translationY = (height - clock.height() * scale) / 2f - clock.top * scale
            post(onLaidOut)
        }

        private fun clockRect(face: View): Rect? {
            val clock = content() ?: return null
            val rect = Rect(0, 0, clock.width, clock.height)
            var view: View? = clock
            while (view != null && view !== face) {
                rect.offset(
                    (view.left + view.translationX).roundToInt(),
                    (view.top + view.translationY).roundToInt(),
                )
                view = view.parent as? View
            }
            return rect
        }

        fun contentRect(): Rect? {
            val face = face ?: return null
            val clock = clockRect(face) ?: return null
            val s = face.scaleX
            return Rect(
                (face.translationX + clock.left * s).roundToInt(),
                (face.translationY + clock.top * s).roundToInt(),
                (face.translationX + clock.right * s).roundToInt(),
                (face.translationY + clock.bottom * s).roundToInt(),
            )
        }

        fun snapshot(): Bitmap? {
            val clock = content() ?: return null
            if (clock.width <= 0 || clock.height <= 0) return null
            return runCatching {
                    val raw = Bitmap.createBitmap(clock.width, clock.height, Bitmap.Config.ARGB_8888).also {
                        clock.draw(Canvas(it))
                    }
                    trimTransparentBounds(raw, padPx = 4)
                }
                .getOrNull()
        }

        private fun trimTransparentBounds(src: Bitmap, padPx: Int): Bitmap {
            val w = src.width
            val h = src.height
            if (w <= 2 || h <= 2) return src
            val pixels = IntArray(w * h)
            src.getPixels(pixels, 0, w, 0, 0, w, h)
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if ((pixels[row + x] ushr 24) > 8) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (maxX < minX || maxY < minY) return src
            val l = (minX - padPx).coerceAtLeast(0)
            val t = (minY - padPx).coerceAtLeast(0)
            val r = (maxX + 1 + padPx).coerceAtMost(w)
            val b = (maxY + 1 + padPx).coerceAtMost(h)
            val cw = r - l
            val ch = b - t
            if (cw <= 0 || ch <= 0 || (l == 0 && t == 0 && cw == w && ch == h)) return src
            val cropped = Bitmap.createBitmap(src, l, t, cw, ch)
            src.recycle()
            return cropped
        }
    }

    companion object {
        private const val TAG = "HomeClockRenderer"
        const val METHOD = "home_clock"
        const val KEY_HOST_TOKEN = "host_token"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_DISPLAY_ID = "display_id"
        const val KEY_CALLBACK = "callback"
        const val KEY_SURFACE_PACKAGE = "surface_package"
        const val KEY_FLUID = "fluid"
        const val KEY_CLOCK_RECT = "clock_rect"
        const val KEY_SNAPSHOT = "snapshot"
        const val MSG_STATE = 1
        const val MSG_RESIZE = 2
        const val MSG_DESTROY = 3
        private const val TICK_SETTLE_MS = 300L
    }
}
