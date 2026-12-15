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
import androidx.core.animation.doOnEnd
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

/** 按格式化后的位数确定实际窗口宽度。等宽数字保证同位数刷新时不重新布局。 */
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
    private var paddingPx = 0f
    private var digitWidth = 0f
    private var decimalWidth = 0f
    private var unitWidth = 0f
    private var gapPx = 0f
    private var baseline = 0f
    private var signBaseline = 0f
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
        paddingPx = 7f * dp
        gapPx = 2f * dp
        digitWidth = ('0'..'9').maxOf { number.measureText(it.toString()) }
        decimalWidth = number.measureText(".")
        unitWidth = maxOf(unit.measureText("W"), unit.measureText("+"), unit.measureText("-"))
        val line = unit.descent() - unit.ascent()
        baseline = 2f * dp + maxOf(-number.ascent(), line - unit.ascent())
        signBaseline = baseline - line
        updateWidth()
        windowHeight = ceil(baseline + maxOf(number.descent(), unit.descent()) + 2f * dp).toInt()
        background = GradientDrawable().apply {
            setColor(Color.argb(140, 58, 63, 69))
            cornerRadius = 11f * dp
            setStroke(dp.roundToInt().coerceAtLeast(1), Color.argb(51, 255, 255, 255))
        }
    }

    private fun updateWidth() {
        val text = reading.text
        var textWidth = 0f
        for (i in text.indices) {
            textWidth += when (text[i]) {
                in '0'..'9' -> digitWidth
                '.' -> decimalWidth
                else -> number.measureText(text, i, i + 1) // 暂无读数时的短横线
            }
        }
        val desired = ceil(paddingPx * 2 + textWidth + gapPx + unitWidth).toInt()
        windowWidth = minOf(desired, resources.displayMetrics.widthPixels)
    }

    fun render(next: OverlayReading) {
        if (reading == next) return
        val textChanged = reading.text != next.text
        reading = next
        if (textChanged) updateWidth()
        setReadout()
        invalidate()
    }

    private fun setReadout() {
        contentDescription = "${if (reading.charging) "+" else "-"}${reading.text} W"
    }

    override fun onDraw(canvas: Canvas) {
        // 按这一帧的实际宽度从右向左画，窗口变宽/变窄时小数点和 W 的右边距不变。
        val unitCenter = width - paddingPx - unitWidth / 2f
        val numberRight = width - paddingPx - unitWidth - gapPx
        val slotWidth = (numberRight - paddingPx).coerceAtLeast(1f)
        val textWidth = number.measureText(reading.text)
        canvas.withSave {
            if (textWidth > slotWidth) scale(slotWidth / textWidth, 1f, numberRight, baseline)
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
    private var touching = false
    private var pendingReading: OverlayReading? = null

    fun render(reading: OverlayReading) {
        root?.let { view ->
            // 手指按住或正在贴边时保持拖动坐标系不变，结束后只应用最新读数。
            if (touching || snap != null) {
                pendingReading = reading
                return
            }
            view.render(reading)
            val lp = params ?: return
            if (lp.width != view.windowWidth) {
                lp.width = view.windowWidth
                // x 是到所贴边缘的距离。跨位只提交一次新宽度，无需布局完成后再挪动。
                if (lp.x > 0) lp.x = minOf(lp.x, bounds(lp).maxX)
                runCatching { wm.updateViewLayout(view, lp) }
            }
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
        )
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
        touching = false
        pendingReading = null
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
        touching = false
        pendingReading?.let(view::render)
        pendingReading = null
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
        val left = when {
            reset -> b.maxX / 2
            fraction <= 0.02f -> 0
            fraction >= 0.98f -> b.maxX
            else -> (fraction * b.maxX).roundToInt()
        }
        val top = if (reset) (b.height / 4).coerceIn(b.minY, b.maxY) else
            b.minY + ((b.maxY - b.minY) * settings.overlayYFraction.coerceIn(0f, 1f)).roundToInt()
        place(lp, b, left, top)
        if (reset) savePosition(b, left, top)
    }

    private fun savePosition(b: Bounds, x: Int, y: Int) {
        Prefs.setOverlayPosition(
            x.toFloat() / b.maxX.coerceAtLeast(1),
            (y - b.minY).toFloat() / (b.maxY - b.minY).coerceAtLeast(1),
        )
    }

    // rawX 和保存的位置始终按物理左边缘计算。交给系统定位时改用最近一侧为锚点，
    // 这样贴右时不论实际位数如何，窗口的右边距始终是 0，只有左边沿随内容伸缩。
    @SuppressLint("RtlHardcoded")
    private fun place(lp: WindowManager.LayoutParams, b: Bounds, left: Int, top: Int) {
        val right = left > b.maxX / 2
        lp.gravity = Gravity.TOP or (if (right) Gravity.RIGHT else Gravity.LEFT)
        lp.x = if (right) b.maxX - left else left
        lp.y = top
    }

    private fun leftOf(lp: WindowManager.LayoutParams, b: Bounds): Int =
        if ((lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.RIGHT) b.maxX - lp.x else lp.x

    private fun move(view: View, lp: WindowManager.LayoutParams, b: Bounds, x: Int, y: Int) {
        if (root !== view || (leftOf(lp, b) == x && lp.y == y)) return
        place(lp, b, x, y)
        runCatching { wm.updateViewLayout(view, lp) }
    }

    private fun applyPendingReading() {
        if (root == null || touching || snap != null) return
        val latest = pendingReading ?: return
        pendingReading = null
        render(latest)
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
                    touching = true
                    snap?.cancel()
                    limits = bounds(lp)
                    downX = event.rawX
                    downY = event.rawY
                    startX = leftOf(lp, limits)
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
                        move(view, lp, limits, (startX + dx.roundToInt()).coerceIn(0, limits.maxX),
                            (startY + dy.roundToInt()).coerceIn(limits.minY, limits.maxY))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(close)
                    touching = false
                    if (dragging) {
                        val left = leftOf(lp, limits)
                        val target = snapTargetX(left, limits.maxX, limits.width)
                        savePosition(limits, target, lp.y)
                        if (target != left) {
                            val animation = ValueAnimator.ofInt(left, target).apply {
                                duration = 150
                                interpolator = DecelerateInterpolator()
                                addUpdateListener { move(view, lp, limits, it.animatedValue as Int, lp.y) }
                                doOnEnd {
                                    snap = null
                                    applyPendingReading()
                                }
                            }
                            snap = animation
                            animation.start()
                        }
                    } else if (!longPressed && event.actionMasked == MotionEvent.ACTION_UP) {
                        view.performClick()
                    }
                    applyPendingReading()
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
