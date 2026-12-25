package com.ogh.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.ogh.shared.domain.StreamAspect
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Lightweight full-screen overlay that lets the user drag and resize the capture area
 * in ANY custom ratio (Free) or locked presets (9:16, 16:9, 1:1) using 4 corner handles,
 * even directly over TradingView, broker apps, or games.
 */
internal class AreaSelectorOverlay(
    private val context: Context,
    initialAspect: StreamAspect,
    initialLeft: Float,
    initialTop: Float,
    initialWidth: Float,
    initialHeight: Float,
    initialCustomized: Boolean,
    private val onRequestBackgroundApp: () -> Unit,
    private val onSaved: (aspect: StreamAspect, left: Float, top: Float, width: Float, height: Float, customized: Boolean) -> Unit,
    private val onCancelled: () -> Unit,
) {
    private enum class RatioPreset(val label: String) {
        FREE("Free"),
        PORTRAIT_9_16("9:16"),
        LANDSCAPE_16_9("16:9"),
        SQUARE_1_1("1:1"),
        ;

        fun next(): RatioPreset = when (this) {
            FREE -> PORTRAIT_9_16
            PORTRAIT_9_16 -> LANDSCAPE_16_9
            LANDSCAPE_16_9 -> SQUARE_1_1
            SQUARE_1_1 -> FREE
        }
    }

    private enum class DragMode { NONE, MOVE, TL, TR, BL, BR }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: FrameLayout? = null
    private var canvasView: AreaFrameView? = null
    private var ratioBtn: TextView? = null
    private var infoLabel: TextView? = null

    private var currentPreset: RatioPreset = if (initialCustomized) {
        RatioPreset.FREE
    } else if (initialAspect.isPortrait) {
        RatioPreset.PORTRAIT_9_16
    } else {
        RatioPreset.LANDSCAPE_16_9
    }
    private var fallbackAspect: StreamAspect = initialAspect
    private var areaLeft: Float = initialLeft
    private var areaTop: Float = initialTop
    private var areaWidth: Float = initialWidth
    private var areaHeight: Float = initialHeight
    private var showing = false

    companion object {
        private const val MIN_FRAC = 0.16f

        fun defaultAreaForDisplay(
            screenW: Float,
            screenH: Float,
            aspect: StreamAspect,
        ): FloatArray {
            val safeW = screenW.coerceAtLeast(1f)
            val safeH = screenH.coerceAtLeast(1f)
            val screenAspect = safeW / safeH
            val targetAspect = if (aspect.isPortrait) 9f / 16f else 16f / 9f

            val w: Float
            val h: Float
            if (screenAspect < targetAspect) {
                w = 1f
                h = (screenAspect / targetAspect).coerceIn(MIN_FRAC, 1f)
            } else {
                h = 1f
                w = (targetAspect / screenAspect).coerceIn(MIN_FRAC, 1f)
            }
            val left = ((1f - w) * 0.5f).coerceIn(0f, 1f - w)
            val top = if (h <= 0.94f) {
                0.044f.coerceIn(0f, 1f - h)
            } else {
                ((1f - h) * 0.5f).coerceIn(0f, 1f - h)
            }
            return floatArrayOf(left, top, w, h)
        }
    }

    fun show(): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        dismiss()
        showing = true

        val (sw, sh) = realDisplaySize()
        if (!isValidArea(areaLeft, areaTop, areaWidth, areaHeight)) {
            resetToPresetDefault(sw, sh)
        } else if (currentPreset != RatioPreset.FREE) {
            enforceLockedAspect(sw, sh)
        }

        mainHandler.post {
            if (showing) attachOverlay()
        }
        return true
    }

    private fun isValidArea(l: Float, t: Float, w: Float, h: Float): Boolean =
        w in MIN_FRAC..1f && h in MIN_FRAC..1f && l in 0f..0.95f && t in 0f..0.95f &&
            (l + w) <= 1.01f && (t + h) <= 1.01f

    fun dismiss() {
        showing = false
        mainHandler.post {
            rootView?.let { v -> runCatching { windowManager.removeView(v) } }
            rootView = null
            canvasView = null
            ratioBtn = null
            infoLabel = null
        }
    }

    private fun realDisplaySize(): Pair<Float, Float> {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val pt = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(pt)
            if (pt.x > 0 && pt.y > 0) return pt.x.toFloat() to pt.y.toFloat()
        }
        val m = context.resources.displayMetrics
        return m.widthPixels.coerceAtLeast(1).toFloat() to m.heightPixels.coerceAtLeast(1).toFloat()
    }

    private fun targetAspectForPreset(): Float? = when (currentPreset) {
        RatioPreset.FREE -> null
        RatioPreset.PORTRAIT_9_16 -> 9f / 16f
        RatioPreset.LANDSCAPE_16_9 -> 16f / 9f
        RatioPreset.SQUARE_1_1 -> 1f
    }

    private fun resetToPresetDefault(sw: Float, sh: Float) {
        val target = targetAspectForPreset()
        if (target == null) {
            areaLeft = 0.04f
            areaTop = 0.06f
            areaWidth = 0.92f
            areaHeight = 0.78f
            return
        }
        val screenAspect = sw / sh.coerceAtLeast(1f)
        val w: Float
        val h: Float
        if (screenAspect < target) {
            w = 1f
            h = (screenAspect / target).coerceIn(MIN_FRAC, 1f)
        } else {
            h = 1f
            w = (target / screenAspect).coerceIn(MIN_FRAC, 1f)
        }
        areaWidth = w
        areaHeight = h
        areaLeft = ((1f - w) * 0.5f).coerceIn(0f, 1f - w)
        areaTop = if (h <= 0.94f) 0.044f.coerceIn(0f, 1f - h) else ((1f - h) * 0.5f).coerceIn(0f, 1f - h)
    }

    private fun enforceLockedAspect(sw: Float, sh: Float) {
        val target = targetAspectForPreset() ?: return
        val cx = areaLeft + areaWidth * 0.5f
        val cy = areaTop + areaHeight * 0.5f
        val screenAspect = sw / sh.coerceAtLeast(1f)

        var w = areaWidth.coerceIn(MIN_FRAC, 1f)
        var h = w * (screenAspect / target)
        if (h > 1f) {
            h = 1f
            w = (h * (target / screenAspect)).coerceIn(MIN_FRAC, 1f)
        }
        if (h < MIN_FRAC) {
            h = MIN_FRAC
            w = (h * (target / screenAspect)).coerceIn(MIN_FRAC, 1f)
        }
        areaWidth = w
        areaHeight = h
        areaLeft = (cx - w * 0.5f).coerceIn(0f, (1f - w).coerceAtLeast(0f))
        areaTop = (cy - h * 0.5f).coerceIn(0f, (1f - h).coerceAtLeast(0f))
    }

    private fun scaleArea(factor: Float) {
        val (sw, sh) = realDisplaySize()
        val cx = areaLeft + areaWidth * 0.5f
        val cy = areaTop + areaHeight * 0.5f
        areaWidth = (areaWidth * factor).coerceIn(MIN_FRAC, 1f)
        if (currentPreset == RatioPreset.FREE) {
            areaHeight = (areaHeight * factor).coerceIn(MIN_FRAC, 1f)
            areaLeft = (cx - areaWidth * 0.5f).coerceIn(0f, (1f - areaWidth).coerceAtLeast(0f))
            areaTop = (cy - areaHeight * 0.5f).coerceIn(0f, (1f - areaHeight).coerceAtLeast(0f))
        } else {
            enforceLockedAspect(sw, sh)
        }
        refreshUi()
    }

    private fun resolvedStreamAspect(): StreamAspect {
        return when (currentPreset) {
            RatioPreset.PORTRAIT_9_16 -> StreamAspect.PORTRAIT_9_16
            RatioPreset.LANDSCAPE_16_9 -> StreamAspect.LANDSCAPE_16_9
            RatioPreset.SQUARE_1_1 -> fallbackAspect
            RatioPreset.FREE -> {
                val (sw, sh) = realDisplaySize()
                val boxPxW = areaWidth * sw
                val boxPxH = areaHeight * sh
                if (boxPxW > boxPxH) StreamAspect.LANDSCAPE_16_9 else StreamAspect.PORTRAIT_9_16
            }
        }
    }

    private fun refreshUi() {
        ratioBtn?.text = currentPreset.label
        val (sw, sh) = realDisplaySize()
        val pxW = (areaWidth * sw).roundToInt().coerceAtLeast(1)
        val pxH = (areaHeight * sh).roundToInt().coerceAtLeast(1)
        val ratioVal = pxW.toFloat() / pxH.toFloat()
        val ratioTag = if (currentPreset == RatioPreset.FREE) {
            String.format("%.2f:1", ratioVal)
        } else {
            currentPreset.label
        }
        infoLabel?.text = "Drag corners/box • $ratioTag (${(areaWidth * 100).roundToInt()}%×${(areaHeight * 100).roundToInt()}%)"
        canvasView?.invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlay() {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        val root = FrameLayout(context)
        val frameView = AreaFrameView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        canvasView = frameView
        root.addView(frameView)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(228, 16, 16, 22))
                cornerRadius = 16f * density
                setStroke(dp(1), Color.argb(150, 168, 85, 247))
            }
        }

        val info = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }
        infoLabel = info
        panel.addView(info)

        fun makeBtn(label: String, bgColor: Int, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = GradientDrawable().apply {
                    setColor(bgColor)
                    cornerRadius = 10f * density
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener { onClick() }
            }

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val rBtn = makeBtn(currentPreset.label, Color.argb(235, 124, 58, 237)) {
            currentPreset = currentPreset.next()
            val (sw, sh) = realDisplaySize()
            if (currentPreset != RatioPreset.FREE) {
                resetToPresetDefault(sw, sh)
            }
            refreshUi()
        }
        ratioBtn = rBtn
        row1.addView(rBtn)
        row1.addView(makeBtn("－", Color.argb(220, 48, 48, 60)) { scaleArea(0.90f) })
        row1.addView(makeBtn("＋", Color.argb(220, 48, 48, 60)) { scaleArea(1.10f) })
        row1.addView(makeBtn("Reset", Color.argb(220, 48, 48, 60)) {
            val (sw, sh) = realDisplaySize()
            resetToPresetDefault(sw, sh)
            refreshUi()
        })
        panel.addView(row1)

        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        row2.addView(makeBtn("Over App", Color.argb(220, 30, 64, 175)) {
            onRequestBackgroundApp()
        })
        row2.addView(makeBtn("Cancel", Color.argb(220, 75, 75, 85)) {
            dismiss()
            onCancelled()
        })
        row2.addView(makeBtn("Save ✓", Color.argb(245, 22, 163, 74)) {
            val aspect = resolvedStreamAspect()
            val l = areaLeft
            val t = areaTop
            val w = areaWidth
            val h = areaHeight
            dismiss()
            onSaved(aspect, l, t, w, h, true)
        })
        panel.addView(row2)

        val panelLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(40)
        }
        root.addView(panel, panelLp)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        windowManager.addView(root, params)
        rootView = root
        refreshUi()
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class AreaFrameView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val handleHitRadius = 32f * density
        private val handleDrawRadius = 9f * density

        private val maskPaint = Paint().apply {
            color = Color.argb(135, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(192, 132, 252)
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(124, 58, 237)
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }

        private val rect = RectF()
        private var dragMode = DragMode.NONE
        private var lastX = 0f
        private var lastY = 0f

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat().coerceAtLeast(1f)
            val h = height.toFloat().coerceAtLeast(1f)
            val l = areaLeft * w
            val t = areaTop * h
            val r = (areaLeft + areaWidth) * w
            val b = (areaTop + areaHeight) * h
            rect.set(l, t, r, b)

            canvas.drawRect(0f, 0f, w, t, maskPaint)
            canvas.drawRect(0f, b, w, h, maskPaint)
            canvas.drawRect(0f, t, l, b, maskPaint)
            canvas.drawRect(r, t, w, b, maskPaint)

            val thirdW = rect.width() / 3f
            val thirdH = rect.height() / 3f
            canvas.drawLine(l + thirdW, t, l + thirdW, b, gridPaint)
            canvas.drawLine(l + thirdW * 2f, t, l + thirdW * 2f, b, gridPaint)
            canvas.drawLine(l, t + thirdH, r, t + thirdH, gridPaint)
            canvas.drawLine(l, t + thirdH * 2f, r, t + thirdH * 2f, gridPaint)

            canvas.drawRect(rect, borderPaint)

            // 4 corner resize handles for any-ratio control
            val corners = floatArrayOf(l, t, r, t, l, b, r, b)
            for (i in 0 until 8 step 2) {
                val cx = corners[i]
                val cy = corners[i + 1]
                canvas.drawCircle(cx, cy, handleDrawRadius, handleFillPaint)
                canvas.drawCircle(cx, cy, handleDrawRadius, handleStrokePaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val w = width.toFloat().coerceAtLeast(1f)
            val h = height.toFloat().coerceAtLeast(1f)
            val lPx = areaLeft * w
            val tPx = areaTop * h
            val rPx = (areaLeft + areaWidth) * w
            val bPx = (areaTop + areaHeight) * h

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    dragMode = when {
                        hypot(event.x - lPx, event.y - tPx) <= handleHitRadius -> DragMode.TL
                        hypot(event.x - rPx, event.y - tPx) <= handleHitRadius -> DragMode.TR
                        hypot(event.x - lPx, event.y - bPx) <= handleHitRadius -> DragMode.BL
                        hypot(event.x - rPx, event.y - bPx) <= handleHitRadius -> DragMode.BR
                        else -> DragMode.MOVE
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.x - lastX) / w
                    val dy = (event.y - lastY) / h
                    lastX = event.x
                    lastY = event.y

                    var l = areaLeft
                    var t = areaTop
                    var r = areaLeft + areaWidth
                    var b = areaTop + areaHeight

                    when (dragMode) {
                        DragMode.MOVE -> {
                            areaLeft = (areaLeft + dx).coerceIn(0f, (1f - areaWidth).coerceAtLeast(0f))
                            areaTop = (areaTop + dy).coerceIn(0f, (1f - areaHeight).coerceAtLeast(0f))
                            invalidate()
                            return true
                        }
                        DragMode.TL -> {
                            l = (l + dx).coerceIn(0f, r - MIN_FRAC)
                            t = (t + dy).coerceIn(0f, b - MIN_FRAC)
                        }
                        DragMode.TR -> {
                            r = (r + dx).coerceIn(l + MIN_FRAC, 1f)
                            t = (t + dy).coerceIn(0f, b - MIN_FRAC)
                        }
                        DragMode.BL -> {
                            l = (l + dx).coerceIn(0f, r - MIN_FRAC)
                            b = (b + dy).coerceIn(t + MIN_FRAC, 1f)
                        }
                        DragMode.BR -> {
                            r = (r + dx).coerceIn(l + MIN_FRAC, 1f)
                            b = (b + dy).coerceIn(t + MIN_FRAC, 1f)
                        }
                        DragMode.NONE -> return false
                    }

                    val target = targetAspectForPreset()
                    if (target == null) {
                        // Freeform: any custom ratio
                        areaLeft = l
                        areaTop = t
                        areaWidth = (r - l).coerceIn(MIN_FRAC, 1f - l)
                        areaHeight = (b - t).coerceIn(MIN_FRAC, 1f - t)
                    } else {
                        // Aspect-locked corner resize anchored on opposite corner
                        val screenAspect = w / h
                        var newW = (r - l).coerceIn(MIN_FRAC, 1f)
                        var newH = newW * (screenAspect / target)
                        if (newH > 1f) {
                            newH = 1f
                            newW = (newH * (target / screenAspect)).coerceIn(MIN_FRAC, 1f)
                        }
                        if (newH < MIN_FRAC) {
                            newH = MIN_FRAC
                            newW = (newH * (target / screenAspect)).coerceIn(MIN_FRAC, 1f)
                        }
                        when (dragMode) {
                            DragMode.TL -> {
                                areaLeft = (r - newW).coerceIn(0f, 1f - newW)
                                areaTop = (b - newH).coerceIn(0f, 1f - newH)
                            }
                            DragMode.TR -> {
                                areaLeft = l.coerceIn(0f, 1f - newW)
                                areaTop = (b - newH).coerceIn(0f, 1f - newH)
                            }
                            DragMode.BL -> {
                                areaLeft = (r - newW).coerceIn(0f, 1f - newW)
                                areaTop = t.coerceIn(0f, 1f - newH)
                            }
                            DragMode.BR -> {
                                areaLeft = l.coerceIn(0f, 1f - newW)
                                areaTop = t.coerceIn(0f, 1f - newH)
                            }
                            else -> Unit
                        }
                        areaWidth = newW
                        areaHeight = newH
                    }
                    refreshUi()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragMode = DragMode.NONE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
