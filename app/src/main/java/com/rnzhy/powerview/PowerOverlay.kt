package com.rnzhy.powerview

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.annotation.MainThread
import androidx.core.graphics.withSave
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class OverlayReading(val text: String, val charging: Boolean, val plug: Boolean)

/** 由服务在后台解析，插座离线时只读同一台设备的最后一条记录。 */
internal fun overlayReading(settings: AppSettings, info: PowerInfo?, live: Map<String, PlugLive>): OverlayReading {
    val did = settings.miActiveDid
    val plug = did.isNotEmpty()
    val power = if (plug) {
        live[did]?.reading?.displayPowerW() ?: PlugManager.recorder(did).lastSample()?.rawPowerW
    } else {
        info?.powerW?.toFloat() ?: PowerRecorder.latest.value?.powerW(DisplayScale.of(settings))
    }
    val charging = plug || (info?.isCharging ?: PowerRecorder.latest.value?.charging ?: false)
    val text = if (power != null && power.isFinite()) String.format(Locale.US, "%.1f", power) else "--.-"
    return OverlayReading(text, charging, plug)
}

/** 只有数据源/系统配置变化才需要量尺寸。每个采样周期最多重绘一块小画布。 */
internal class PowerOverlayView @JvmOverloads constructor(
    context: Context,
    initial: OverlayReading = OverlayReading("--.-", charging = false, plug = false),
) : View(context) {
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        fontFeatureSettings = "tnum"
        color = Color.argb(230, 255, 255, 255)
    }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var reading = initial
    private var numberRight = 0f
    private var unitCenter = 0f
    private var baseline = 0f
    private var signBaseline = 0f
    private var slotWidth = 0f
    var windowWidth = 0
        private set
    var windowHeight = 0
        private set

    init {
        updateDimensions()
        setReadout()
    }

    fun updateDimensions() {
        val dm = resources.displayMetrics
        val dp = dm.density
        fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, dm)
        number.textSize = sp(22f)
        unit.textSize = sp(10f)
        val digit = ('0'..'9').maxOf { number.measureText(it.toString()) }
        // 电池至少预留 999.9，插座至少预留 9999.9。单位、小数点和右边缘都不跟随数字移动。
        slotWidth = digit * (if (reading.plug) 5 else 4) + number.measureText(".")
        val unitWidth = maxOf(unit.measureText("W"), unit.measureText("+"), unit.measureText("-"))
        numberRight = 7f * dp + slotWidth
        unitCenter = numberRight + 2f * dp + unitWidth / 2f
        val line = unit.descent() - unit.ascent()
        baseline = 2f * dp + maxOf(-number.ascent(), line - unit.ascent())
        signBaseline = baseline - line
        windowWidth = ceil(unitCenter + unitWidth / 2f + 7f * dp).toInt()
        windowHeight = ceil(baseline + maxOf(number.descent(), unit.descent()) + 2f * dp).toInt()
        background = GradientDrawable().apply {
            setColor(Color.argb(140, 58, 63, 69))
            cornerRadius = 11f * dp
            setStroke(dp.roundToInt().coerceAtLeast(1), Color.argb(51, 255, 255, 255))
        }
    }

    fun render(next: OverlayReading) {
        if (reading == next) return
        reading = next
        setReadout()
        invalidate()
    }

    private fun setReadout() {
        contentDescription = "${if (reading.charging) "+" else "-"}${reading.text} W"
    }

    override fun onDraw(canvas: Canvas) {
        // 罕见超长值仅缩放数值绘制，不裁数字、不改变窗口或单位的位置。
        val width = number.measureText(reading.text)
        canvas.withSave {
            if (width > slotWidth) scale(slotWidth / width, 1f, numberRight, baseline)
            drawText(reading.text, numberRight, baseline, number)
        }
        unit.color = if (reading.charging) 0xFF6FD3FF.toInt() else 0xFFFF5252.toInt()
        canvas.drawText(if (reading.charging) "+" else "-", unitCenter, signBaseline, unit)
        unit.color = number.color
        canvas.drawText("W", unitCenter, baseline, unit)
    }
}

/** 单个服务持有一个实例。所有窗口操作都在主线程串行执行。 */
@MainThread
internal class PowerOverlay(private val context: Context) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: PowerOverlayView? = null
    private var params: WindowManager.LayoutParams? = null
    private var snap: ValueAnimator? = null
    private var longPress: Runnable? = null

    fun render(reading: OverlayReading) {
        root?.let {
            it.render(reading)
            return
        }
        if (!Settings.canDrawOverlays(context)) return
        val view = PowerOverlayView(context, reading)
        val lp = WindowManager.LayoutParams(
            view.windowWidth, view.windowHeight,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT // rawX 从物理左边缘计算
        }
        // 首帧前定位，避免先出现在 (0,0)，下一帧才挪到上次的位置。
        val sinceDisabled = System.currentTimeMillis() - Prefs.overlayDisabledAtMs()
        restorePosition(lp, reset = sinceDisabled in 0L..3_000L)
        view.alpha = 0f
        if (runCatching { wm.addView(view, lp) }.isFailure) return
        root = view
        params = lp
        installTouchHandler(view, lp)
        view.animate().alpha(1f).setDuration(120).start()
    }

    fun detach() {
        val view = root ?: return
        root = null
        params = null
        snap?.cancel()
        snap = null
        longPress?.let { view.removeCallbacks(it) }
        longPress = null
        view.animate().cancel()
        runCatching { wm.removeView(view) }
    }

    fun onConfigurationChanged() {
        val view = root ?: return
        val lp = params ?: return
        snap?.cancel()
        view.updateDimensions()
        lp.width = view.windowWidth
        lp.height = view.windowHeight
        restorePosition(lp, reset = false)
        runCatching { wm.updateViewLayout(view, lp) }
    }

    private data class Bounds(val width: Int, val height: Int, val maxX: Int, val minY: Int, val maxY: Int)

    private fun bounds(lp: WindowManager.LayoutParams): Bounds {
        val dm = context.resources.displayMetrics
        val width: Int
        val height: Int
        val top: Int
        val bottom: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            width = metrics.bounds.width()
            height = metrics.bounds.height()
            top = insets.top
            bottom = insets.bottom
        } else {
            width = dm.widthPixels
            height = dm.heightPixels
            @Suppress("DEPRECATION")
            val inset = root?.rootWindowInsets?.systemWindowInsetTop ?: 0
            top = maxOf(inset, (24f * dm.density).roundToInt())
            bottom = 0
        }
        val maxY = height - lp.height - maxOf(bottom, (12f * dm.density).roundToInt())
        return Bounds(width, height, (width - lp.width).coerceAtLeast(0), top, maxY.coerceAtLeast(top))
    }

    private fun restorePosition(lp: WindowManager.LayoutParams, reset: Boolean) {
        val b = bounds(lp)
        val settings = Prefs.settings.value
        val fraction = settings.overlayXFraction
        lp.x = when {
            reset -> b.maxX / 2
            fraction <= 0.02f -> 0
            fraction >= 0.98f -> b.maxX
            else -> (fraction * b.maxX).roundToInt()
        }
        lp.y = if (reset) (b.height / 4).coerceIn(b.minY, b.maxY) else
            b.minY + ((b.maxY - b.minY) * settings.overlayYFraction.coerceIn(0f, 1f)).roundToInt()
        if (reset) savePosition(b, lp.x, lp.y)
    }

    private fun savePosition(b: Bounds, x: Int, y: Int) {
        Prefs.setOverlayPosition(
            x.toFloat() / b.maxX.coerceAtLeast(1),
            (y - b.minY).toFloat() / (b.maxY - b.minY).coerceAtLeast(1),
        )
    }

    private fun move(view: View, lp: WindowManager.LayoutParams, x: Int, y: Int) {
        if (root !== view || (lp.x == x && lp.y == y)) return
        lp.x = x
        lp.y = y
        runCatching { wm.updateViewLayout(view, lp) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installTouchHandler(view: View, lp: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var longPressed = false
        var limits = bounds(lp)
        val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        val close = Runnable {
            if (root === view && !dragging) {
                longPressed = true
                Prefs.setOverlayEnabled(false)
            }
        }
        longPress = close
        view.setOnClickListener {
            runCatching {
                context.startActivity(Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
            }
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snap?.cancel()
                    limits = bounds(lp)
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    longPressed = false
                    view.postDelayed(close, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && !longPressed && dx * dx + dy * dy > slop * slop) {
                        dragging = true
                        view.removeCallbacks(close)
                    }
                    if (dragging) {
                        move(view, lp, (startX + dx.roundToInt()).coerceIn(0, limits.maxX),
                            (startY + dy.roundToInt()).coerceIn(limits.minY, limits.maxY))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(close)
                    if (dragging) {
                        val target = snapTargetX(lp.x, limits.maxX, limits.width)
                        savePosition(limits, target, lp.y)
                        if (target != lp.x) {
                            snap = ValueAnimator.ofInt(lp.x, target).apply {
                                duration = 150
                                interpolator = DecelerateInterpolator()
                                addUpdateListener { move(view, lp, it.animatedValue as Int, lp.y) }
                                start()
                            }
                        }
                    } else if (!longPressed && event.actionMasked == MotionEvent.ACTION_UP) {
                        view.performClick()
                    }
                }
                else -> view.removeCallbacks(close)
            }
            true
        }
    }
}

internal fun snapTargetX(x: Int, maxX: Int, screenWidth: Int): Int {
    val threshold = screenWidth / 8f
    return when {
        x <= threshold && x <= maxX - x -> 0
        maxX - x <= threshold -> maxX
        else -> x
    }
}
