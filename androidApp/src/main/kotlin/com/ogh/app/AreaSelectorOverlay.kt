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
import kotlin.math.roundToInt

/**
 * Interactive full-screen overlay that lets the user visually position and zoom
 * the exact 9:16 or 16:9 screen capture area (even over TradingView or any other app)
 * before or during a live broadcast, guaranteeing zero black borders on viewer screens.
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
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: FrameLayout? = null
    private var canvasView: AreaFrameView? = null
    private var aspectBtn: TextView? = null
    private var infoLabel: TextView? = null

    private var currentAspect: StreamAspect = initialAspect
    private var areaLeft: Float = initialLeft
    private var areaTop: Float = initialTop
    private var areaWidth: Float = initialWidth
    private var areaHeight: Float = initialHeight
    private var showing = false

    companion object {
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
                h = (screenAspect / targetAspect).coerceIn(0.18f, 1f)
            } else {
                h = 1f
                w = (targetAspect / screenAspect).coerceIn(0.18f, 1f)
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
        if (!initialCustomizedValid(areaLeft, areaTop, areaWidth, areaHeight)) {
            resetToAspectDefault(sw, sh)
        } else {
            enforceAspectLock(sw, sh, keepCenter = true)
        }

        mainHandler.post {
            if (showing) attachOverlay()
        }
        return true
    }

    private fun initialCustomizedValid(l: Float, t: Float, w: Float, h: Float): Boolean {
        return w in 0.15f..1f && h in 0.15f..1f && l in 0f..0.95f && t in 0f..0.95f &&
            (l + w) <= 1.01f && (t + h) <= 1.01f
    }

    fun dismiss() {
        showing = false
        mainHandler.post {
            rootView?.let { v -> runCatching { windowManager.removeView(v) } }
            rootView = null
            canvasView = null
            aspectBtn = null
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

    private fun resetToAspectDefault(sw: Float, sh: Float) {
        val d = defaultAreaForDisplay(sw, sh, currentAspect)
        areaLeft = d[0]
        areaTop = d[1]
        areaWidth = d[2]
        areaHeight = d[3]
    }

    private fun enforceAspectLock(sw: Float, sh: Float, keepCenter: Boolean) {
        val cx = areaLeft + areaWidth * 0.5f
        val cy = areaTop + areaHeight * 0.5f
        val screenAspect = sw / sh.coerceAtLeast(1f)
        val targetAspect = if (currentAspect.isPortrait) 9f / 16f else 16f / 9f

        var w = areaWidth.coerceIn(0.20f, 1f)
        var h = w * (screenAspect / targetAspect)
        if (h > 1f) {
            h = 1f
            w = (h * (targetAspect / screenAspect)).coerceIn(0.18f, 1f)
        }
        if (h < 0.18f) {
            h = 0.18f
            w = (h * (targetAspect / screenAspect)).coerceIn(0.18f, 1f)
        }
        areaWidth = w
        areaHeight = h
        if (keepCenter) {
            areaLeft = (cx - w * 0.5f).coerceIn(0f, (1f - w).coerceAtLeast(0f))
            areaTop = (cy - h * 0.5f).coerceIn(0f, (1f - h).coerceAtLeast(0f))
        } else {
            areaLeft = areaLeft.coerceIn(0f, (1f - w).coerceAtLeast(0f))
            areaTop = areaTop.coerceIn(0f, (1f - h).coerceAtLeast(0f))
        }
    }

    private fun scaleArea(factor: Float) {
        val (sw, sh) = realDisplaySize()
        areaWidth = (areaWidth * factor).coerceIn(0.22f, 1f)
        enforceAspectLock(sw, sh, keepCenter = true)
        refreshUi()
    }

    private fun refreshUi() {
        aspectBtn?.text = currentAspect.label
        val pctW = (areaWidth * 100).roundToInt()
        val pctH = (areaHeight * 100).roundToInt()
        infoLabel?.text = "Drag box • ${currentAspect.label} (${pctW}%×${pctH}%)"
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
                setColor(Color.argb(225, 16, 16, 22))
                cornerRadius = 16f * density
                setStroke(dp(1), Color.argb(140, 168, 85, 247))
            }
        }

        val info = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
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
        val aBtn = makeBtn(currentAspect.label, Color.argb(235, 124, 58, 237)) {
            currentAspect = if (currentAspect == StreamAspect.PORTRAIT_9_16) {
                StreamAspect.LANDSCAPE_16_9
            } else {
                StreamAspect.PORTRAIT_9_16
            }
            val (sw, sh) = realDisplaySize()
            resetToAspectDefault(sw, sh)
            refreshUi()
        }
        aspectBtn = aBtn
        row1.addView(aBtn)
        row1.addView(makeBtn("－", Color.argb(220, 48, 48, 60)) { scaleArea(0.90f) })
        row1.addView(makeBtn("＋", Color.argb(220, 48, 48, 60)) { scaleArea(1.10f) })
        row1.addView(makeBtn("Reset", Color.argb(220, 48, 48, 60)) {
            val (sw, sh) = realDisplaySize()
            resetToAspectDefault(sw, sh)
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
            val aspect = currentAspect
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
            bottomMargin = dp(42)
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
        private val maskPaint = Paint().apply {
            color = Color.argb(135, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(192, 132, 252)
            style = Paint.Style.STROKE
            strokeWidth = 3f * context.resources.displayMetrics.density
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1f * context.resources.displayMetrics.density
        }
        private val rect = RectF()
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

            // Dim outside area only (clear transparent cutout inside)
            canvas.drawRect(0f, 0f, w, t, maskPaint)
            canvas.drawRect(0f, b, w, h, maskPaint)
            canvas.drawRect(0f, t, l, b, maskPaint)
            canvas.drawRect(r, t, w, b, maskPaint)

            // Rule-of-thirds guides
            val thirdW = rect.width() / 3f
            val thirdH = rect.height() / 3f
            canvas.drawLine(l + thirdW, t, l + thirdW, b, gridPaint)
            canvas.drawLine(l + thirdW * 2f, t, l + thirdW * 2f, b, gridPaint)
            canvas.drawLine(l, t + thirdH, r, t + thirdH, gridPaint)
            canvas.drawLine(l, t + thirdH * 2f, r, t + thirdH * 2f, gridPaint)

            canvas.drawRect(rect, borderPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val w = width.toFloat().coerceAtLeast(1f)
            val h = height.toFloat().coerceAtLeast(1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.x - lastX) / w
                    val dy = (event.y - lastY) / h
                    lastX = event.x
                    lastY = event.y
                    areaLeft = (areaLeft + dx).coerceIn(0f, (1f - areaWidth).coerceAtLeast(0f))
                    areaTop = (areaTop + dy).coerceIn(0f, (1f - areaHeight).coerceAtLeast(0f))
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
