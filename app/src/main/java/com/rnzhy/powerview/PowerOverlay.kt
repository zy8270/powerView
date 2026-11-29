package com.rnzhy.powerview

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/**
 * App 内悬浮窗。
 *
 * 用 `TYPE_APPLICATION_OVERLAY` 挂在 WindowManager 上，需要 SYSTEM_ALERT_WINDOW
 * 权限（[Settings.canDrawOverlays]），否则 addView 会抛异常。
 *
 * 视觉：灰色半透明圆角底 + 白色功率数字，右侧竖排「+/- 在上、W 在下」。
 * W 与数字同色，只有 +/- 随充放电变色（充电粉蓝、放电亮红）。
 *
 * 交互：拖动移动；点击回到 App；长按关闭悬浮窗。
 *
 * 找回通道：拖动下限是状态栏高度（钻进通知栏会被系统栏挡住摸不到）；
 * 另外关闭后 3 秒内在设置里重新开启，位置直接重置到上半屏中间，
 * 不沿用到摸不到的老位置。
 *
 * 贴边：拖到左右 1/8 屏宽内时贴边，且**严格贴齐**——贴右时窗口右缘与屏幕右缘
 * 重合（x = 屏宽 - 窗宽），贴左时 x = 0，不留任何 margin。
 * 数字位数变化导致窗口变宽变窄时，由布局监听器在布局阶段重新对齐，
 * 所以刷新功率值不会出现左右跳动。
 */
class PowerOverlay(private val context: Context) {

    private enum class Edge { NONE, LEFT, RIGHT }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var root: FrameLayout? = null
    private var powerText: TextView? = null
    private var unitText: TextView? = null
    private var signText: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false

    /** 已请求摘除：阻止排队中的 attachOnMain 把 View 又挂回来。 */
    @Volatile
    private var cancelled = false

    /** 当前锁定在哪条边。锁定后窗口宽度变化会自动重新贴齐。 */
    private var edgeLock = Edge.NONE

    /** 上一次渲染的功率文本，用于计算新旧宽度差。 */
    private var lastText: String = "--.-"

    /** 正在执行贴边校正，用于防止 onLayoutChange → updateViewLayout 的递归。 */
    private var realigning = false

    /**
     * 挂载悬浮窗。返回是否成功——权限未授予时 addView 会抛异常，
     * 调用方据此保留重试机会（用户可能稍后才去设置里授权）。
     */
    fun attach(): Boolean {
        if (attached) return true
        if (!canDrawOverlays()) {
            // 没有权限：立即回调失败，调用方（服务）据此释放互斥锁，
            // 否则锁会被永远占住，用户之后去授权也再也挂不上悬浮窗。
            onAttachResult?.invoke(false)
            return false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return if (attached) true else attachOnMain()
        }
        // **不能在后台线程里 CountDownLatch 等主线程**：主线程一旦忙（比如正在
        // 扫记录画曲线）就会等到超时返回 false，而 attachOnMain 稍后照样把 View
        // 加上去——调用方没拿到引用，下一次采样又新建一个，于是叠出好几个
        // 谁也不更新的孤儿悬浮窗（用户报的"4 个悬浮窗、数字卡住"）。
        // 现在统一 post 到主线程执行，成败由 [onAttachResult] 回调，不再有竞态。
        mainHandler.post {
            val ok = if (attached) true else attachOnMain()
            onAttachResult?.invoke(ok)
        }
        return false
    }

    /** attach() 异步完成时的回调（仅在非主线程调用 attach() 时触发）。 */
    var onAttachResult: ((Boolean) -> Unit)? = null

    /** 是否真的挂在 WindowManager 上（调用方据此判断要不要重挂）。 */
    val isAttached: Boolean
        get() = attached && root != null

    private fun canDrawOverlays(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    private fun attachOnMain(): Boolean {
        // 幂等：任何路径重复调用都只保留一个 View，绝不叠出第二个悬浮窗
        if (attached && root != null) return true
        // 已 detach 的对象不再复活：attach() 是 post 到主线程执行的，排队期间
        // 用户可能已经关掉悬浮窗（detach），此时必须放弃这次挂载，否则
        // 会在"已关闭"之后又冒出一个没人负责的 View。
        if (cancelled) return false
        val density = context.resources.displayMetrics.density

        val container = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(OVERLAY_BG)
                cornerRadius = 11f * density
                setStroke((1f * density).toInt(), OVERLAY_STROKE)
            }
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 左右 padding 必须一致：数字是视觉锚点，左右不等会让整块内容偏左。
            // 之前是 7/5 不对称，0.0 这类短文本时空白差尤其明显。
            setPadding(
                (7f * density).toInt(),
                (2f * density).toInt(),
                (7f * density).toInt(),
                (2f * density).toInt(),
            )
        }

        val number = TextView(context).apply {
            setTextColor(OVERLAY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            includeFontPadding = false
            text = "--.-"
        }

        // 右侧竖排：+/- 在上，W 在下
        val unitColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val sign = TextView(context).apply {
            text = "+"
            setTextColor(OVERLAY_SIGN_CHARGING)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            includeFontPadding = false
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val unit = TextView(context).apply {
            text = "W"
            // W 与数字同色，不随充放电变化
            setTextColor(OVERLAY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            includeFontPadding = false
            gravity = Gravity.CENTER_HORIZONTAL
        }
        unitColumn.addView(sign)
        unitColumn.addView(unit)

        row.addView(number)
        row.addView(unitColumn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = (2f * density).toInt() })
        container.addView(row)

        // W 的字形底部要和数字的字形底部平齐。
        // 两者都不带下伸部（数字、W 都坐在基线上），所以"底部平齐"等价于"基线对齐"。
        // 列默认是垂直居中的，W 的基线会比数字基线低几个像素，这里按实测基线差平移。
        // 用一次性布局监听而不是 post：post 可能跑在首次布局之前，量到的高度是 0。
        val baselineAligner = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, l: Int, t: Int, r: Int, b: Int,
                ol: Int, ot: Int, or2: Int, ob: Int,
            ) {
                val num = powerText ?: return
                if (num.height == 0 || num.baseline < 0 || unit.baseline <= 0 || sign.height == 0) {
                    return
                }
                // W 基线在列内的偏移 = sign 高度 + W 自身基线（sign 在上、W 在下）
                val wBaselineInColumn = sign.height + unit.baseline
                unit.translationY = ((num.top + num.baseline) -
                    (unitColumn.top + wBaselineInColumn)).toFloat()
                v.removeOnLayoutChangeListener(this)
            }
        }
        container.addOnLayoutChangeListener(baselineAligner)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        root = container
        powerText = number
        unitText = unit
        signText = sign
        layoutParams = params

        val added = runCatching { wm.addView(container, params) }.isSuccess
        if (!added) {
            root = null
            powerText = null
            unitText = null
            signText = null
            layoutParams = null
            return false
        }

        attached = true
        // 挂上之后立刻登记为"全进程唯一实例"，并把可能残留的旧实例摘掉。
        // 这一步必须在主线程（attachOnMain 本来就在主线程），顺序是先挂新的
        // 再摘旧的，中间不会出现"一个都没有"的空档。
        val previous = active
        active = this
        if (previous != null && previous !== this) previous.detach()
        container.post { restorePosition() }
        installTouchHandler(container, params)
        installEdgeKeeper(container, params)
        refresh()
        return true
    }

    fun detach() {
        cancelled = true
        runOnMain {
            if (active === this) active = null
            val view = root ?: return@runOnMain
            runCatching { wm.removeView(view) }
            root = null
            powerText = null
            unitText = null
            signText = null
            layoutParams = null
            attached = false
            edgeLock = Edge.NONE
        }
    }

    fun refresh() {
        // 数值跟随首页选中的数据源：选了插座显示插座功率（插座只有输出语义，
        // 符号恒为 "+" 粉蓝）；未选插座时保持本机电池（充电蓝 / 放电红）。
        // 优先用实时采样，没跟上时退回该设备记录里的最后一条。
        val settings = Prefs.settings.value
        val activeDid = settings.miActiveDid
        val power: Float
        val charging: Boolean
        if (activeDid.isNotEmpty()) {
            val reading = PlugManager.live.value[activeDid]?.reading
            power = when {
                reading != null && !reading.powerW.isNaN() -> reading.powerW
                else -> PlugManager.recorder(activeDid).lastSample()?.rawPowerW ?: Float.NaN
            }
            charging = true
        } else {
            val scale = DisplayScale.of(settings)
            val info = PowerState.info.value
            if (info != null) {
                power = info.powerW.toFloat()
                charging = info.isCharging
            } else {
                val last = PowerRecorder.latest.value
                power = last?.powerW(scale) ?: Float.NaN
                charging = last?.charging ?: false
            }
        }
        val text = if (power.isNaN()) "--.-" else String.format(Locale.US, "%.1f", power)
        val signColor = if (charging) OVERLAY_SIGN_CHARGING else OVERLAY_SIGN_DISCHARGING

        runOnMain {
            val number = powerText ?: return@runOnMain
            val view = root ?: return@runOnMain
            val params = layoutParams ?: return@runOnMain

            if (edgeLock == Edge.RIGHT && text != lastText) {
                // 右贴边时先把新宽度算出来，再同一帧提交位置和内容。
                // 若等布局完成后再挪（旧实现），会先变宽再靠边，视觉上抖一下。
                // 新旧宽度用同一把 Paint 量，舍入误差在差值里相互抵消。
                val pad = number.paddingLeft + number.paddingRight
                val oldW = ceil(number.paint.measureText(lastText)).toInt() + pad
                val newW = ceil(number.paint.measureText(text)).toInt() + pad
                val delta = newW - oldW
                if (delta != 0 && view.width > 0) {
                    params.x = (screenWidth() - (view.width + delta)).coerceAtLeast(0)
                }
            }
            lastText = text

            number.text = text
            signText?.text = if (charging) "+" else "-"
            signText?.setTextColor(signColor)
            // 位置与内容在同一条主线程消息里提交，下一帧同时生效
            if (edgeLock == Edge.RIGHT) {
                runCatching { wm.updateViewLayout(view, params) }
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    // ------------------------------------------------------------ 严格贴边

    /**
     * 窗口尺寸变化的兜底对齐。
     *
     * 功率数字从 "9.9" 变成 "10.1" 时窗口会变宽，若不处理，右贴边的悬浮窗
     * 会有一部分跑出屏幕。这里监听布局变化，在布局阶段就把 x 校正到
     * 「屏宽 - 窗宽」（贴右）或 0（贴左），因此不会出现视觉上的跳动。
     */
    private fun installEdgeKeeper(view: View, params: WindowManager.LayoutParams) {
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val target = edgeTargetX(v) ?: return@addOnLayoutChangeListener
            if (params.x == target) return@addOnLayoutChangeListener
            if (realigning) return@addOnLayoutChangeListener
            // 不能在 onLayoutChange 里直接 updateViewLayout（会重入布局），
            // 推到下一个消息循环执行，并用标志位防止连环触发。
            realigning = true
            v.post {
                try {
                    val t = edgeTargetX(v)
                    if (t != null && params.x != t) {
                        params.x = t
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                } finally {
                    realigning = false
                }
            }
        }
    }

    /** 锁定边时返回应贴的 x，未锁定时返回 null。 */
    private fun edgeTargetX(view: View): Int? {
        val viewW = view.width
        if (viewW <= 0) return null
        return when (edgeLock) {
            Edge.LEFT -> 0
            Edge.RIGHT -> (screenWidth() - viewW).coerceAtLeast(0)
            Edge.NONE -> null
        }
    }

    /** 屏幕宽度：优先用 WindowMetrics，避免导航栏/挖孔导致 displayMetrics 偏小。 */
    private fun screenWidth(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.width()
        } else {
            context.resources.displayMetrics.widthPixels
        }

    private fun screenHeight(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.height()
        } else {
            context.resources.displayMetrics.heightPixels
        }

    /**
     * 状态栏高度（px）。悬浮窗顶部的拖动下限：低于它整块悬浮窗会被通知栏
     * 挡在下面，摸不到也就永远拖不回来了。
     */
    private fun statusBarHeight(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val top = wm.currentWindowMetrics.windowInsets
                .getInsets(WindowInsets.Type.statusBars()).top
            if (top > 0) return top
        }
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) {
            val h = context.resources.getDimensionPixelSize(id)
            if (h > 0) return h
        }
        return (24f * context.resources.displayMetrics.density).toInt()
    }

    // ------------------------------------------------------------ 触摸：拖动 / 点击 / 长按

    @SuppressLint("ClickableViewAccessibility")
    private fun installTouchHandler(view: View, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var longPressFired = false

        val longPress = Runnable {
            if (!dragging) {
                longPressFired = true
                // 长按：关掉悬浮窗（回 App 里可以再打开开关）
                Prefs.setOverlayEnabled(false)
            }
        }

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    longPressFired = false
                    mainHandler.postDelayed(longPress, LONG_PRESS_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && abs(dx) + abs(dy) > TOUCH_SLOP) {
                        dragging = true
                        mainHandler.removeCallbacks(longPress)
                        // 一旦手动拖动就解除贴边锁定，允许放到任意位置
                        edgeLock = Edge.NONE
                    }
                    if (dragging) {
                        val bounds = dragBounds(view, params)
                        params.x = (startX + dx.toInt()).coerceIn(bounds.xMin, bounds.xMax)
                        params.y = (startY + dy.toInt()).coerceIn(bounds.yMin, bounds.yMax)
                        runCatching { wm.updateViewLayout(view, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPress)
                    when {
                        dragging -> snapIfNearEdge(view, params)
                        !longPressFired -> openApp()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPress)
                    if (dragging) snapIfNearEdge(view, params)
                    true
                }

                else -> false
            }
        }
    }

    /** 点击悬浮窗：回到 App 主界面。 */
    private fun openApp() {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        }
    }

    private class Bounds(val xMin: Int, val xMax: Int, val yMin: Int, val yMax: Int)

    /**
     * 拖动时的活动范围。
     *
     * 水平方向允许贴到 0 与「屏宽 - 窗宽」，即真正贴齐边缘；
     * 垂直方向顶部下限是**状态栏高度**——以前只留 12dp，悬浮窗能被拖到
     * 通知栏底下被系统栏挡住，之后就再也拖不下来了。底部留一点余量。
     */
    private fun dragBounds(view: View, params: WindowManager.LayoutParams): Bounds {
        val density = context.resources.displayMetrics.density
        val viewW = view.width.takeIf { it > 0 } ?: params.width.coerceAtLeast(0)
        val viewH = view.height.takeIf { it > 0 } ?: params.height.coerceAtLeast(0)
        val topInset = statusBarHeight()
        val bottomMargin = (12f * density).toInt()
        return Bounds(
            xMin = 0,
            xMax = (screenWidth() - viewW).coerceAtLeast(0),
            yMin = topInset,
            yMax = (screenHeight() - viewH - bottomMargin).coerceAtLeast(topInset),
        )
    }

    /**
     * 松手后的贴边逻辑：**只判断左右，且严格贴齐**。
     *
     * - 左边距屏幕左缘 < 1/8 屏宽 → 贴左，x = 0；
     * - 右边距屏幕右缘 < 1/8 屏宽 → 贴右，x = 屏宽 - 窗宽；
     * - 其它位置保持用户拖到的位置不动，且解除锁定；
     * - 纵向永不吸附，所以不会出现"弹到角落"。
     */
    private fun snapIfNearEdge(view: View, params: WindowManager.LayoutParams) {
        val screenW = screenWidth()
        val viewW = view.width.takeIf { it > 0 } ?: params.width.coerceAtLeast(0)
        val threshold = screenW / 8f

        val leftGap = params.x.toFloat()
        val rightGap = (screenW - (params.x + viewW)).toFloat()

        when {
            leftGap <= threshold && leftGap <= rightGap -> {
                edgeLock = Edge.LEFT
                params.x = 0
            }
            rightGap <= threshold -> {
                edgeLock = Edge.RIGHT
                params.x = (screenW - viewW).coerceAtLeast(0)
            }
            else -> {
                edgeLock = Edge.NONE
            }
        }

        runCatching { wm.updateViewLayout(view, params) }
        savePosition(params.x, params.y)
    }

    private fun savePosition(x: Int, y: Int) {
        val view = root ?: return
        val params = layoutParams ?: return
        val bounds = dragBounds(view, params)
        Prefs.setOverlayPosition(
            xFraction = if (bounds.xMax > bounds.xMin) {
                (x - bounds.xMin).toFloat() / (bounds.xMax - bounds.xMin)
            } else 0f,
            yFraction = if (bounds.yMax > bounds.yMin) {
                (y - bounds.yMin).toFloat() / (bounds.yMax - bounds.yMin)
            } else 0f,
        )
    }

    /**
     * 挂载时定位：
     * - **关闭后 3 秒内重新开启** → 位置重置到上半屏中间（水平居中、约 1/4 屏高，
     *   即从底部数约 3/4 屏高的那条屏幕中线上）。这是悬浮窗找不回来时的自救通道，
     *   不沿用到摸不到的老位置；
     * - 否则按上次保存的比例还原；贴边的位置直接还原成严格贴边。
     */
    private fun restorePosition() {
        val view = root ?: return
        val params = layoutParams ?: return
        val settings = Prefs.settings.value
        val density = context.resources.displayMetrics.density
        val viewW = view.width.takeIf { it > 0 } ?: (140 * density).toInt()
        val viewH = view.height.takeIf { it > 0 } ?: (48 * density).toInt()
        val topInset = statusBarHeight()
        val bottomMargin = (12f * density).toInt()
        val screenW = screenWidth()
        val screenH = screenHeight()
        val maxX = (screenW - viewW).coerceAtLeast(0)
        val maxY = (screenH - viewH - bottomMargin).coerceAtLeast(topInset)

        val disabledAt = Prefs.overlayDisabledAtMs()
        if (disabledAt > 0 && System.currentTimeMillis() - disabledAt <= RESET_WINDOW_MS) {
            edgeLock = Edge.NONE
            params.x = ((screenW - viewW) / 2).coerceIn(0, maxX)
            params.y = (screenH / 4).coerceIn(topInset, maxY)
            runCatching { wm.updateViewLayout(view, params) }
            return
        }

        val fraction = settings.overlayXFraction
        params.x = when {
            fraction <= 0.02f -> {
                edgeLock = Edge.LEFT
                0
            }
            fraction >= 0.98f -> {
                edgeLock = Edge.RIGHT
                maxX
            }
            else -> {
                edgeLock = Edge.NONE
                (maxX * fraction).toInt().coerceIn(0, maxX)
            }
        }
        params.y = (topInset + (maxY - topInset) * settings.overlayYFraction)
            .toInt()
            .coerceIn(topInset, maxY)
        runCatching { wm.updateViewLayout(view, params) }
    }

    companion object {
        private const val LONG_PRESS_MS = 500L
        private const val TOUCH_SLOP = 12f

        /** 关闭后在这个时间内重新开启，位置重置到上半屏中间（找回通道）。 */
        private const val RESET_WINDOW_MS = 3_000L

        /**
         * **全进程唯一的悬浮窗实例**。
         *
         * 之前只有服务里的 `overlay` 字段做单例，但 [attach] 是异步的
         * （post 到主线程），`attached` 要等主线程真正 addView 成功后才置 true。
         * 采样线程和三个设置观察协程可能同时进入服务的 `ensureOverlayAttached()`，
         * 各自看到"还没挂上"就各建一个对象、各 post 一次 addView——最后服务的
         * 字段只指向最后一个，先前那些成了没人管的孤儿 View：永远停在挂上那一刻
         * 的数字、长按也关不掉（用户报的"多个悬浮窗且数字不再刷新"）。
         * 这里用静态引用把"全进程只有一个"落到实处：新实例真正挂上时，
         * 主动把旧实例摘掉。
         */
        @Volatile
        private var active: PowerOverlay? = null

        /** 当前在屏上的唯一实例（服务字段丢了引用时兜底刷新用）。 */
        fun current(): PowerOverlay? = active?.takeIf { it.isAttached }

        private val OVERLAY_BG = Color.argb(0x8C, 0x3A, 0x3F, 0x45)      // 灰色半透明
        private val OVERLAY_STROKE = Color.argb(0x33, 0xFF, 0xFF, 0xFF)
        private val OVERLAY_TEXT = Color.argb(0xE6, 0xFF, 0xFF, 0xFF)   // 白色半透明
        /** 充电：粉蓝，与曲线同色。 */
        private val OVERLAY_SIGN_CHARGING = Color.parseColor("#FF6FD3FF")
        /** 放电：亮红。深红在深色底上可读性差，这里提亮。 */
        private val OVERLAY_SIGN_DISCHARGING = Color.parseColor("#FFFF5252")
    }
}
