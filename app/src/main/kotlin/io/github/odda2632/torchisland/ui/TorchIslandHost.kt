package io.github.odda2632.torchisland.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

internal object TorchIslandSpecs {
    const val ISLAND_WIDTH_DP = 216f
    const val ISLAND_HEIGHT_DP = 292f

    private const val PLUGIN_PKG = "miui.systemui.plugin"
    private const val ISLAND_RADIUS_RES = "island_radius"
    private const val ISLAND_RADIUS_FALLBACK_DP = 30f

    @Volatile
    private var cachedCornerRadiusPx = 0f

    // DynamicIslandBackgroundView paints the island outline from a shape drawable whose corner radius is
    // @dimen/island_radius (30dp). Clipping the content to a larger radius lets that 12% white stroke show
    // through at the corners, so the content has to reuse the exact same radius instead.
    fun cornerRadiusPx(context: Context): Float {
        cachedCornerRadiusPx.takeIf { it > 0f }?.let { return it }
        val resolved = runCatching {
            val id = context.resources.getIdentifier(ISLAND_RADIUS_RES, "dimen", PLUGIN_PKG)
            if (id == 0) return@runCatching 0f
            context.resources.getDimension(id)
        }.getOrDefault(0f)
        val radius = if (resolved > 0f) resolved else dpF(context, ISLAND_RADIUS_FALLBACK_DP)
        cachedCornerRadiusPx = radius
        return radius
    }

    const val SEEKBAR_WIDTH_DP = 7f
    const val SEEKBAR_HEIGHT_DP = 108f
    const val SEEKBAR_MARGIN_BOTTOM_DP = 22f

    const val TOUCH_VIEW_HEIGHT_DP = 184f
    const val TOUCH_VIEW_MARGIN_BOTTOM_DP = 8f
    const val TOUCH_VIEW_MARGIN_HORIZONTAL_DP = 18f

    // Stock MiFlashlightController replaces the seekbar with its Lottie switch button when the camera
    // has no torch strength levels (isSupportStrengthLevel() == false). That button is sized by this dimen.
    private const val FALLBACK_SWITCH_SIZE_RES = "mi_no_seekbar_switch_btn_size"
    private const val FALLBACK_SWITCH_SIZE_FALLBACK_DP = 68f

    @Volatile
    private var cachedFallbackSwitchSizePx = 0

    fun fallbackSwitchSizePx(context: Context): Int {
        cachedFallbackSwitchSizePx.takeIf { it > 0 }?.let { return it }
        val resolved = runCatching {
            val id = context.resources.getIdentifier(FALLBACK_SWITCH_SIZE_RES, "dimen", PLUGIN_PKG)
            if (id == 0) 0 else context.resources.getDimensionPixelSize(id)
        }.getOrDefault(0)
        val size = if (resolved > 0) resolved else dp(context, FALLBACK_SWITCH_SIZE_FALLBACK_DP)
        cachedFallbackSwitchSizePx = size
        return size
    }

    // Stock raises the switch from 87dp to 151.5dp so it lands where the vertical seekbar used to be.
    // The island mirrors that by centering the switch in its own seekbar slot.
    fun fallbackSwitchMarginBottomPx(context: Context, switchSizePx: Int): Int {
        val slotCenter = dpF(context, SEEKBAR_MARGIN_BOTTOM_DP + SEEKBAR_HEIGHT_DP / 2f)
        return (slotCenter - switchSizePx / 2f).toInt().coerceAtLeast(0)
    }

    fun dp(context: Context, dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics,
        ).toInt()
    }

    fun dpF(context: Context, dp: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics,
        )
    }
}

internal object TorchIslandRegistry {
    private val islandLayouts = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<View, Boolean>()),
    )

    fun registerLayout(layout: View) {
        islandLayouts.add(layout)
    }

    fun unregisterLayout(layout: View) {
        islandLayouts.remove(layout)
    }

    fun isIslandLayout(layout: View?): Boolean {
        return layout != null && islandLayouts.contains(layout)
    }
}

internal class PluginSafeContext(base: Context) : ContextWrapper(base) {
    private val safeInflater: LayoutInflater by lazy {
        LayoutInflater.from(base).cloneInContext(this)
    }

    override fun getApplicationContext(): Context = this

    override fun getSystemService(name: String): Any? {
        return if (LAYOUT_INFLATER_SERVICE == name) safeInflater else super.getSystemService(name)
    }
}

internal class TorchIslandHostView(
    pluginContext: Context,
    private val createFlashlightLayout: (Context) -> View,
    private val dismissFlashlightLayout: (Int) -> Unit,
    private val isExpandedState: (View) -> Boolean,
    private val onTapStart: (View) -> Unit,
    private val onTap: (View, Float, Float) -> Unit,
    private val onReleaseTouch: () -> Unit,
    private val onCollapsedWithLayout: (View) -> Unit,
    private val onExpandedLayout: (View) -> Unit,
    private val logError: (String, Throwable) -> Unit,
) : FrameLayout(pluginContext) {

    private val safePluginContext = PluginSafeContext(pluginContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val targetWidthPx = TorchIslandSpecs.dp(pluginContext, TorchIslandSpecs.ISLAND_WIDTH_DP)
    private val targetHeightPx = TorchIslandSpecs.dp(pluginContext, TorchIslandSpecs.ISLAND_HEIGHT_DP)
    private val cornerRadiusPx = TorchIslandSpecs.cornerRadiusPx(pluginContext)
    private val touchSlop = ViewConfiguration.get(pluginContext).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout()
    private var tapCandidate = false
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapDownTime = 0L

    private var activeFlashlightLayout: View? = null
    private var collapseNotifiedForCurrentAttach = false
    private val pendingDetachRunnable = Runnable {
        if (!shouldStayActive()) {
            detachFlashlightLayout()
        }
    }

    init {
        layoutParams = LayoutParams(targetWidthPx, targetHeightPx, Gravity.CENTER_HORIZONTAL)
        setBackgroundColor(Color.TRANSPARENT)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(targetWidthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(targetHeightPx, MeasureSpec.EXACTLY),
        )
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        var isTap = false
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                tapCandidate = true
                tapDownX = ev.x
                tapDownY = ev.y
                tapDownTime = ev.eventTime
                activeFlashlightLayout?.let(onTapStart)
            }
            MotionEvent.ACTION_POINTER_DOWN -> tapCandidate = false
            MotionEvent.ACTION_MOVE -> {
                if (tapCandidate &&
                    (abs(ev.x - tapDownX) > touchSlop || abs(ev.y - tapDownY) > touchSlop)
                ) {
                    tapCandidate = false
                }
            }
            MotionEvent.ACTION_UP -> {
                isTap = tapCandidate &&
                    ev.eventTime - tapDownTime <= longPressTimeout &&
                    abs(ev.x - tapDownX) <= touchSlop &&
                    abs(ev.y - tapDownY) <= touchSlop
                tapCandidate = false
            }
            MotionEvent.ACTION_CANCEL -> tapCandidate = false
        }
        val handled = super.dispatchTouchEvent(ev)
        if (action == MotionEvent.ACTION_UP && isTap) {
            activeFlashlightLayout?.let { layout -> onTap(layout, ev.rawX, ev.rawY) }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            onReleaseTouch()
        }
        return handled
    }

    // The expanded flashlight island treats blank areas as part of the toggle target too. Consuming
    // touches here keeps them from bubbling to DynamicIslandContentView's click handler, so the host
    // still receives ACTION_MOVE/ACTION_UP and can distinguish a tap from a brightness drag.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return activeFlashlightLayout != null || super.onTouchEvent(event)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncState()
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(pendingDetachRunnable)
        detachFlashlightLayout()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncState()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncState()
    }

    fun syncState() {
        if (!isAttachedToWindow) return
        if (shouldStayActive()) {
            mainHandler.removeCallbacks(pendingDetachRunnable)
            ensureFlashlightLayoutAttached()
        } else {
            val layout = activeFlashlightLayout
            if (layout != null && !collapseNotifiedForCurrentAttach) {
                collapseNotifiedForCurrentAttach = true
                onCollapsedWithLayout(layout)
            }
            mainHandler.removeCallbacks(pendingDetachRunnable)
            mainHandler.postDelayed(pendingDetachRunnable, DETACH_DELAY_MS)
        }
    }

    fun releaseNow() {
        mainHandler.removeCallbacks(pendingDetachRunnable)
        detachFlashlightLayout()
    }

    private fun shouldStayActive(): Boolean {
        return isAttachedToWindow && isShown && isExpandedState(this)
    }

    private fun ensureFlashlightLayoutAttached() {
        val current = activeFlashlightLayout
        if (current != null && current.parent === this) return
        detachFlashlightLayout()
        try {
            val layout = createFlashlightLayout(safePluginContext)
            TorchIslandRegistry.registerLayout(layout)
            layout.layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(layout)
            activeFlashlightLayout = layout
            collapseNotifiedForCurrentAttach = false
            layout.post { onExpandedLayout(layout) }
        } catch (t: Throwable) {
            logError("Failed to attach native MiFlashlightLayout", t)
        }
    }

    private fun detachFlashlightLayout() {
        val layout = activeFlashlightLayout ?: return
        if (!collapseNotifiedForCurrentAttach) {
            collapseNotifiedForCurrentAttach = true
            onCollapsedWithLayout(layout)
        }
        activeFlashlightLayout = null
        val hash = layout.hashCode()
        TorchIslandRegistry.unregisterLayout(layout)
        runCatching {
            removeView(layout)
        }
        runCatching {
            dismissFlashlightLayout(hash)
        }.onFailure { t ->
            logError("Failed to dismiss MiFlashlightLayout($hash)", t)
        }
    }

    private companion object {
        const val DETACH_DELAY_MS = 350L
    }
}

internal class TorchIslandFakeView(
    pluginContext: Context,
) : FrameLayout(pluginContext) {

    private val targetWidthPx = TorchIslandSpecs.dp(pluginContext, TorchIslandSpecs.ISLAND_WIDTH_DP)
    private val targetHeightPx = TorchIslandSpecs.dp(pluginContext, TorchIslandSpecs.ISLAND_HEIGHT_DP)
    private val cornerRadiusPx = TorchIslandSpecs.cornerRadiusPx(pluginContext)
    private val trackPlaceholder: View
    private val switchPlaceholder: View

    init {
        layoutParams = LayoutParams(targetWidthPx, targetHeightPx, Gravity.CENTER_HORIZONTAL)
        setBackgroundColor(Color.TRANSPARENT)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }

        val barWidth = TorchIslandSpecs.dp(pluginContext, TorchIslandSpecs.SEEKBAR_WIDTH_DP)
        val barHeight = TorchIslandSpecs.dp(pluginContext, TorchIslandSpecs.SEEKBAR_HEIGHT_DP)
        val barMarginBottom = TorchIslandSpecs.dp(pluginContext, TorchIslandSpecs.SEEKBAR_MARGIN_BOTTOM_DP)
        trackPlaceholder = View(pluginContext).apply {
            val bgResId = pluginContext.resources.getIdentifier(
                "mi_seekbar_bg",
                "drawable",
                "miui.systemui.plugin",
            )
            if (bgResId != 0) {
                setBackgroundResource(bgResId)
            } else {
                background = GradientDrawable().apply {
                    setColor(0x2EFFFFFF)
                    cornerRadius = barWidth / 2f
                }
            }
        }
        addView(
            trackPlaceholder,
            LayoutParams(barWidth, barHeight, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = barMarginBottom
            },
        )

        // Placeholder for the stock Lottie switch that replaces the seekbar on non-adjustable torches.
        val switchSize = TorchIslandSpecs.fallbackSwitchSizePx(pluginContext)
        switchPlaceholder = View(pluginContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x26FFFFFF)
                setStroke(
                    TorchIslandSpecs.dp(pluginContext, 1f).coerceAtLeast(1),
                    0x33FFFFFF,
                )
            }
            visibility = View.GONE
        }
        addView(
            switchPlaceholder,
            LayoutParams(switchSize, switchSize, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = TorchIslandSpecs.fallbackSwitchMarginBottomPx(pluginContext, switchSize)
            },
        )
    }

    fun setFallback(enabled: Boolean) {
        trackPlaceholder.visibility = if (enabled) View.GONE else View.VISIBLE
        switchPlaceholder.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(targetWidthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(targetHeightPx, MeasureSpec.EXACTLY),
        )
    }
}
