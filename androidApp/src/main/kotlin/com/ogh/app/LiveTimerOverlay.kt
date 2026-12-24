package com.ogh.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Compact draggable floating LIVE + timer pill that stays visible over any app
 * while streaming, with an auto-hiding 1-tap Pause / Start (Resume), 2-tap Stop,
 * and Mini/Full toggle bar.
 */
internal class LiveTimerOverlay(
    private val context: Context,
    private val onTogglePause: () -> Unit,
    private val onStopStream: () -> Unit,
) {
    companion object {
        private const val TAG = "LiveTimerOverlay"
        private const val TICK_MS = 1000L
        private const val CONTROLS_HIDE_DELAY_MS = 4000L
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootContainer: LinearLayout? = null
    private var pillView: LinearLayout? = null
    private var dotView: View? = null
    private var statusLabel: TextView? = null
    private var timerText: TextView? = null
    private var controlsBar: LinearLayout? = null
    private var pauseResumeBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var sizeToggleBtn: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var startElapsedMs: Long = 0L
    private var blinkOn = true
    private var compactMode = false
    private var controlsVisible = false
    private var stopConfirmPending = false

    @Volatile
    private var isPaused = false

    @Volatile
    private var running = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            updateClockUi()
            mainHandler.postDelayed(this, TICK_MS)
        }
    }

    private val hideControlsRunnable = Runnable {
        if (running) {
            stopConfirmPending = false
            setControlsVisible(false)
        }
    }

    fun start(): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "Skipping floating LIVE timer: overlay permission not granted")
            return false
        }
        stop()
        startElapsedMs = SystemClock.elapsedRealtime()
        isPaused = false
        blinkOn = true
        controlsVisible = false
        stopConfirmPending = false
        running = true

        runOnMain {
            if (running) {
                attachPill()
                mainHandler.removeCallbacks(tickRunnable)
                mainHandler.post(tickRunnable)
            }
        }
        return true
    }

    fun setPaused(paused: Boolean) {
        if (!running || isPaused == paused) return
        isPaused = paused
        runOnMain {
            if (running) {
                updateClockUi()
                updateControlButtons()
            }
        }
    }

    fun clampToScreen() {
        if (!running) return
        runOnMain {
            val view = rootContainer ?: return@runOnMain
            val params = layoutParams ?: return@runOnMain
            val (sw, sh) = screenSize()
            val vw = view.width.coerceAtLeast(dp(90))
            val vh = view.height.coerceAtLeast(dp(30))
            params.x = params.x.coerceIn(dp(6), (sw - vw - dp(6)).coerceAtLeast(dp(6)))
            params.y = params.y.coerceIn(dp(24), (sh - vh - dp(24)).coerceAtLeast(dp(24)))
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    fun stop() {
        running = false
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(hideControlsRunnable)
        runOnMain {
            rootContainer?.let { view ->
                runCatching { windowManager.removeView(view) }
            }
            rootContainer = null
            pillView = null
            dotView = null
            statusLabel = null
            timerText = null
            controlsBar = null
            pauseResumeBtn = null
            stopBtn = null
            sizeToggleBtn = null
            layoutParams = null
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPill() {
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(38)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(6).toFloat()
            setPadding(dp(9), dp(5), dp(10), dp(5))
            background = buildPillBackground(paused = false)
        }

        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(6)
            }
            background = buildDotBackground(paused = false)
        }

        val label = TextView(context).apply {
            text = "LIVE"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(6)
            }
        }

        val timer = TextView(context).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        pill.addView(dot)
        pill.addView(label)
        pill.addView(timer)

        // Compact auto-hiding control bar: Pause/Start, 2-tap Stop, Mini/Full
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(6).toFloat()
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.argb(228, 18, 18, 24))
                setStroke(dp(1), Color.argb(150, 255, 255, 255))
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(5)
            }
        }

        val prBtn = createActionChip("⏸ Pause", "#455A64") {
            stopConfirmPending = false
            updateControlButtons()
            scheduleControlsHide()
            onTogglePause()
        }

        val stBtn = createActionChip("⏹ Stop", "#B71C1C") {
            if (!stopConfirmPending) {
                stopConfirmPending = true
                updateControlButtons()
                scheduleControlsHide()
            } else {
                stopConfirmPending = false
                setControlsVisible(false)
                onStopStream()
            }
        }

        val szBtn = createActionChip("Mini", "#37474F") {
            compactMode = !compactMode
            stopConfirmPending = false
            updateClockUi()
            updateControlButtons()
            scheduleControlsHide()
        }

        bar.addView(prBtn)
        bar.addView(stBtn)
        bar.addView(szBtn)

        var downX = 0
        var downY = 0
        var rawDownX = 0f
        var rawDownY = 0f
        var moved = false
        pill.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = params.x
                    downY = params.y
                    rawDownX = event.rawX
                    rawDownY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - rawDownX
                    val dy = event.rawY - rawDownY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        val (sw, sh) = screenSize()
                        val vw = root.width.coerceAtLeast(dp(90))
                        val vh = root.height.coerceAtLeast(dp(30))
                        params.x = (downX + dx.roundToInt()).coerceIn(dp(4), (sw - vw - dp(4)).coerceAtLeast(dp(4)))
                        params.y = (downY + dy.roundToInt()).coerceIn(dp(20), (sh - vh - dp(20)).coerceAtLeast(dp(20)))
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!moved) {
                        stopConfirmPending = false
                        setControlsVisible(!controlsVisible)
                    }
                    true
                }
                else -> false
            }
        }

        root.addView(pill)
        root.addView(bar)

        runCatching {
            windowManager.addView(root, params)
            rootContainer = root
            pillView = pill
            dotView = dot
            statusLabel = label
            timerText = timer
            controlsBar = bar
            pauseResumeBtn = prBtn
            stopBtn = stBtn
            sizeToggleBtn = szBtn
            layoutParams = params
            updateControlButtons()
        }.onFailure { error ->
            Log.e(TAG, "Failed to attach floating LIVE timer", error)
        }
    }

    private fun createActionChip(textLabel: String, hexColor: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = textLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        controlsBar?.visibility = if (visible) View.VISIBLE else View.GONE
        updateControlButtons()
        mainHandler.removeCallbacks(hideControlsRunnable)
        if (visible) {
            scheduleControlsHide()
        }
        val root = rootContainer ?: return
        val params = layoutParams ?: return
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun scheduleControlsHide() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.postDelayed(hideControlsRunnable, CONTROLS_HIDE_DELAY_MS)
    }

    private fun updateControlButtons() {
        pauseResumeBtn?.apply {
            text = if (isPaused) "▶ Start" else "⏸ Pause"
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isPaused) "#2E7D32" else "#EF6C00"))
                cornerRadius = dp(12).toFloat()
            }
        }
        stopBtn?.apply {
            text = if (stopConfirmPending) "Confirm?" else "⏹ Stop"
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (stopConfirmPending) "#FF1744" else "#B71C1C"))
                cornerRadius = dp(12).toFloat()
            }
        }
        sizeToggleBtn?.text = if (compactMode) "Full" else "Mini"
    }

    private fun updateClockUi() {
        val elapsedSec = ((SystemClock.elapsedRealtime() - startElapsedMs) / 1000L).coerceAtLeast(0L)
        val hours = elapsedSec / 3600L
        val mins = (elapsedSec % 3600L) / 60L
        val secs = elapsedSec % 60L
        val formatted = if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }

        timerText?.text = formatted
        statusLabel?.apply {
            visibility = if (compactMode) View.GONE else View.VISIBLE
            text = if (isPaused) "PAUSED" else "LIVE"
        }
        pillView?.background = buildPillBackground(paused = isPaused)
        dotView?.apply {
            background = buildDotBackground(paused = isPaused)
            alpha = if (isPaused) 1.0f else if (blinkOn) 1.0f else 0.35f
        }
        blinkOn = !blinkOn
    }

    private fun buildPillBackground(paused: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(if (paused) Color.argb(220, 45, 35, 16) else Color.argb(220, 22, 14, 18))
        setStroke(dp(1), if (paused) Color.parseColor("#FFB300") else Color.parseColor("#FF1744"))
        cornerRadius = dp(16).toFloat()
    }

    private fun buildDotBackground(paused: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (paused) Color.parseColor("#FFB300") else Color.parseColor("#FF1744"))
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val metrics = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).roundToInt()
}
