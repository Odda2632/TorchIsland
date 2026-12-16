package io.github.odda2632.torchisland.hook

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import io.github.odda2632.torchisland.ui.TorchIslandFakeView
import io.github.odda2632.torchisland.ui.TorchIslandHostView
import io.github.odda2632.torchisland.ui.TorchIslandRegistry
import io.github.odda2632.torchisland.ui.TorchIslandSpecs
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

internal class TorchIslandHooks(
    private val hooks: ReloadableHooks,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable) -> Unit,
) {
    @Volatile
    var pluginClassLoader: ClassLoader? = null
        private set

    @Volatile
    var pluginContext: Context? = null
        private set

    @Volatile
    private var pluginHooksInstalled = false

    private var pluginTargets: PluginTargets? = null
    private val hostViewsByKey = HashMap<String, TorchIslandHostView>()
    private val fakeViewsByKey = HashMap<String, TorchIslandFakeView>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val controllerByLayout = Collections.synchronizedMap(WeakHashMap<View, Any>())
    private val dragStates = Collections.synchronizedMap(WeakHashMap<Any, DragState>())
    private val switchViewsByLayout = Collections.synchronizedMap(WeakHashMap<View, View>())
    private val tapStartTorchOn = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    @Volatile
    private var latestTouchInteractorRef: WeakReference<Any>? = null

    // True when the camera exposes no torch strength levels. The island then keeps the stock Lottie
    // switch button instead of the vertical seekbar, mirroring MiFlashlightController's own fallback.
    @Volatile
    private var fallbackSwitchMode = false

    private class DragState {
        var isDragging: Boolean = false
        var draggedToZero: Boolean = false
        var touchedZeroInGesture: Boolean = false
        var preserveNotificationUntilMs: Long = 0L
        var lastNonZeroStrength: Float = 0f
        // Torch was toggled from this island. The stock on/off callbacks can arrive long after
        // the UI animation ends, so keep notification reposts suppressed until the island is gone.
        var toggledFromIsland: Boolean = false
    }

    fun installSystemUi(
        systemUiClassLoader: ClassLoader,
        restoredPluginLoader: ClassLoader? = null,
        restoredPluginContext: Context? = null,
    ) {
        val sysTargets = PluginTargetResolver.resolveSystemUi(systemUiClassLoader)

        hooks.install(sysTargets.onPluginLoadedMethod, "sysui.onPluginLoaded") { chain ->
            val plugin = chain.getArg(0)
            val ctx = chain.getArg(1) as? Context
            val result = chain.proceed()
            if (plugin != null) {
                onPluginAvailable(plugin, ctx)
            }
            result
        }

        sysTargets.getContentMethod?.let { getContent ->
            hooks.install(getContent, "sysui.getContent") { chain ->
                val result = chain.proceed()
                if (!pluginHooksInstalled) {
                    val plugin = extractPluginFromController(chain.thisObject, sysTargets)
                    if (plugin != null) {
                        onPluginAvailable(plugin, null)
                    }
                }
                result
            }
        }

        sysTargets.handleFocusNotificationMethod?.let { handleFocusMethod ->
            hooks.install(handleFocusMethod, "sysui.flashlightCtrl.handleFocusNotification") { chain ->
                if (isTorchOffByDragToZero()) {
                    val isOpen = chain.getArg(0) as Boolean
                    val op = chain.getArg(1) as Int
                    val user = chain.getArg(2)
                    // After the torch has been toggled off inside the island, the delayed torch-off
                    // callback and the torch-on callback (including operation 2 "resend") must stay
                    // inside the existing island. Otherwise the stock controller republishes the
                    // flashlight notification, destroying and recreating MiFlashlightLayout.
                    if (op != OP_SUPPRESS) {
                        logInfo("suppress flashlight notification operation=$op after zero crossing")
                        return@install chain.proceed(arrayOf(isOpen, OP_SUPPRESS, user))
                    }
                }
                chain.proceed()
            }
        }

        logInfo("SystemUI plugin bridge hooks installed")

        if (restoredPluginLoader != null) {
            pluginClassLoader = restoredPluginLoader
            pluginContext = restoredPluginContext
            installPluginHooks(restoredPluginLoader)
            resendFlashlightIslandAfterReload()
        }
    }

    private fun resendFlashlightIslandAfterReload() {
        // The island that survived the reload still holds views built by the previous generation, so their
        // callbacks point at the old registry and every layout hook silently bails out: the island falls back
        // to the stock layout (horizontal seekbar + switch button). Re-posting the notification rebuilds it.
        val context = pluginContext ?: return
        val torchOn = runCatching {
            android.provider.Settings.Global.getInt(context.contentResolver, SETTING_TORCH_ON, 0) == 1
        }.getOrDefault(false)
        if (!torchOn) return
        mainHandler.post {
            logInfo("re-posting flashlight notification after hot reload")
            sendFlashlightToggleBroadcast(context, torchOn = true, operation = OP_RESEND)
        }
    }

    private fun extractPluginFromController(controller: Any?, sysTargets: SystemUiTargets): Any? {
        if (controller == null) return null
        val field = sysTargets.currentPluginField ?: return null
        val stateFlow = runCatching { field.get(controller) }.getOrNull() ?: return null
        val getValueMethod = stateFlow.javaClass.methods.firstOrNull {
            it.name == "getValue" && it.parameterCount == 0
        } ?: return null
        val holder = runCatching { getValueMethod.invoke(stateFlow) }.getOrNull() ?: return null
        val pluginField = runCatching {
            holder.javaClass.getDeclaredField("plugin").apply { isAccessible = true }
        }.getOrNull() ?: return null
        return runCatching { pluginField.get(holder) }.getOrNull()
    }

    private fun onPluginAvailable(plugin: Any, ctx: Context?) {
        val loader = plugin.javaClass.classLoader ?: return
        pluginClassLoader = loader
        if (ctx != null) {
            pluginContext = ctx
        } else if (pluginContext == null) {
            pluginContext = runCatching {
                val base = Class.forName("miui.systemui.plugins.PluginBase", false, loader)
                base.getDeclaredMethod("getPluginContext").invoke(plugin) as? Context
            }.getOrNull()
        }
        if (!pluginHooksInstalled || pluginTargets?.pluginClassLoader !== loader) {
            installPluginHooks(loader)
        }
    }

    @Synchronized
    private fun installPluginHooks(loader: ClassLoader) {
        val targets = try {
            PluginTargetResolver.resolvePlugin(loader)
        } catch (t: Throwable) {
            logError("Failed to resolve MIUISystemUIPlugin targets", t)
            return
        }
        pluginTargets = targets

        installDynamicIslandDataHooks(targets)
        installLayoutAndSizingHooks(targets)
        installTouchAndClickHooks(targets)
        installFlashlightSideEffectHooks(targets)

        pluginHooksInstalled = true
        logInfo("MIUISystemUIPlugin hooks installed (loader=${loader.javaClass.simpleName})")
    }

    private fun installDynamicIslandDataHooks(targets: PluginTargets) {
        val replaceDataViews: (Any?) -> Unit = { data ->
            if (data != null && isFlashlightIsland(targets, data)) {
                val key = (targets.dataGetKeyMethod.invoke(data) as? String).orEmpty()
                val ctx = pluginContext ?: resolvePluginContextFallback(targets, data)
                if (ctx != null) {
                    val host = getOrCreateHostView(targets, ctx, key)
                    val fake = getOrCreateFakeView(ctx, key)
                    targets.dataSetViewMethod.invoke(data, host)
                    targets.dataSetFakeViewMethod.invoke(data, fake)
                }
            }
        }

        hooks.install(targets.addDynamicIslandViewMethod, "plugin.windowCtrl.add") { chain ->
            replaceDataViews(chain.getArg(0))
            chain.proceed()
        }

        hooks.install(targets.updateDynamicIslandViewMethod, "plugin.windowCtrl.update") { chain ->
            replaceDataViews(chain.getArg(0))
            chain.proceed()
        }
    }

    private fun installLayoutAndSizingHooks(targets: PluginTargets) {
        hooks.install(targets.updateExpandedSizeMethod, "plugin.baseContent.updateExpandedSize") { chain ->
            val data = chain.getArg(2)
            if (data == null || !isFlashlightIsland(targets, data)) {
                return@install chain.proceed()
            }
            val contentView = chain.thisObject as View
            val ctx = pluginContext ?: contentView.context
            val targetWidth = TorchIslandSpecs.dp(ctx, TorchIslandSpecs.ISLAND_WIDTH_DP)
            val targetHeight = TorchIslandSpecs.dp(ctx, TorchIslandSpecs.ISLAND_HEIGHT_DP)
            val screenWidth = (targets.getScreenWidthOldMethod.invoke(
                targets.dynamicIslandUtilsInstance,
                ctx,
            ) as? Int) ?: ctx.resources.displayMetrics.widthPixels

            targets.setExpandedViewWidthMethod.invoke(contentView, targetWidth)
            targets.setExpandedViewHeightMethod.invoke(contentView, targetHeight)
            targets.setExpandedViewMarginHorizontalMethod.invoke(
                contentView,
                (screenWidth - targetWidth) / 2,
            )

            targets.dataGetViewMethod.invoke(data)?.let { view ->
                targets.updateViewLayoutParamsMethod.invoke(contentView, view, targetWidth, targetHeight)
            }
            targets.dataGetFakeViewMethod.invoke(data)?.let { fake ->
                targets.updateViewLayoutParamsMethod.invoke(contentView, fake, targetWidth, targetHeight)
            }
            null
        }

        hooks.install(targets.containerClipRadiusMethod, "plugin.propertyUpdater.clipRadius") { chain ->
            val stock = chain.proceed() as Float
            val updater = chain.thisObject
            val baseContentView = targets.propertyUpdaterViewField.get(updater) as? View ?: return@install stock
            val data = targets.getCurrentIslandDataMethod.invoke(baseContentView) ?: return@install stock
            if (!isFlashlightIsland(targets, data)) return@install stock

            val state = targets.getStateMethod.invoke(baseContentView)
            val lastState = targets.getLastStateMethod.invoke(baseContentView)
            val expandingOrExpanded = isExpandedLike(targets, state) || isExpandedLike(targets, lastState)
            if (!expandingOrExpanded) return@install stock

            val top = chain.getArg(0) as Float
            val bottom = chain.getArg(1) as Float
            val maxRadius = ((bottom - top) / 2.0f).coerceAtLeast(0f)
            val desired = TorchIslandSpecs.cornerRadiusPx(baseContentView.context)
            minOf(maxRadius, desired)
        }

        hooks.install(targets.setStateMethod, "plugin.baseContent.setState") { chain ->
            val result = chain.proceed()
            val baseContentView = chain.thisObject as? View
            if (baseContentView != null) {
                val data = targets.getCurrentIslandDataMethod.invoke(baseContentView)
                if (isFlashlightIsland(targets, data)) {
                    findHostView(baseContentView)?.syncState()
                }
            }
            result
        }
    }

    private fun markAsUserExpanded(targets: PluginTargets, contentView: View) {
        val state = runCatching { targets.getStateMethod.invoke(contentView) }.getOrNull() ?: return
        if (!isExpandedLike(targets, state)) return
        val coordinator = runCatching { targets.getEventCoordinatorMethod.invoke(contentView) }.getOrNull()
            ?: return
        val alreadyExpanded = runCatching {
            targets.getUserExpandedMethod.invoke(coordinator) as? Boolean
        }.getOrNull() ?: false
        if (alreadyExpanded) return
        // Tapping outside the island only collapses it when getUserExpanded() is true, so the auto
        // expanded flashlight island has to be flagged as user expanded to stay dismissible.
        runCatching { targets.setUserExpandedMethod.invoke(coordinator, true) }
            .onFailure { t -> logError("Failed to mark flashlight island as user expanded", t) }

        // A user opened island also registers the outside tap monitor through its expanded region.
        // The auto expanded one has no expanded region yet, so push it after the next layout pass.
        contentView.post { updateOutsideTapMonitor(targets, contentView, true) }
    }

    private fun updateOutsideTapMonitor(targets: PluginTargets, contentView: View, enable: Boolean) {
        runCatching {
            val coordinator = targets.getEventCoordinatorMethod.invoke(contentView) as? Any ?: return
            val region = android.graphics.Region()
            if (enable) {
                val rect = android.graphics.Rect()
                if (!contentView.getGlobalVisibleRect(rect) || rect.isEmpty) return
                region.set(rect)
            }
            targets.handleExpandGestureListenerMethod.invoke(coordinator, region)
        }.onFailure { t -> logError("Failed to update outside tap monitor", t) }
    }

    private fun findContentView(view: View?): View? {
        var current = view
        while (current != null) {
            val targets = pluginTargets
            if (targets != null && targets.baseContentViewClass.isInstance(current)) return current
            val parent = current.parent
            current = parent as? View
        }
        return null
    }

    private fun installTouchAndClickHooks(targets: PluginTargets) {
        hooks.install(targets.onIslandClickMethod, "plugin.contentView.onIslandClick") { chain ->
            val contentView = chain.thisObject
            val state = targets.getStateMethod.invoke(contentView)
            val data = targets.getCurrentIslandDataMethod.invoke(contentView)
            if (isExpandedLike(targets, state) && isFlashlightIsland(targets, data) &&
                isIslandCurrentlyExpanded(targets, contentView as? View)
            ) {
                // Keep the user inside the expanded torch island instead of launching MiFlashlightActivity.
                return@install null
            }
            chain.proceed()
        }

        hooks.install(targets.onInterceptTouchEventMethod, "plugin.touchInteractor.onIntercept") { chain ->
            val event = chain.getArg(0) as? MotionEvent ?: return@install chain.proceed()
            val interactor = chain.thisObject
            latestTouchInteractorRef = WeakReference(interactor)
            val action = event.actionMasked

            if (action == MotionEvent.ACTION_MOVE) {
                val downInExpanded = targets.touchDownInExpandedField.getBoolean(interactor)
                val currentIntercepted = targets.touchInterceptedField.get(interactor)
                if (downInExpanded && currentIntercepted == null && isTorchCurrentlyExpanded(targets, interactor)) {
                    val initX = targets.touchInitXField.getFloat(interactor)
                    val initY = targets.touchInitYField.getFloat(interactor)
                    val dx = event.x - initX
                    val dy = event.y - initY
                    val absX = abs(dx)
                    val absY = abs(dy)
                    val touchSlop = readTouchSlop(targets, interactor)
                    // In the Lottie switch fallback there is no seekbar to hand vertical gestures to,
                    // so leave them to the stock interactor, which collapses the island on release.
                    if (!fallbackSwitchMode && absY > touchSlop && absY >= absX) {
                        targets.touchDirectionField.set(
                            interactor,
                            if (dy > 0f) targets.directionDown else targets.directionUp,
                        )
                        targets.touchInterceptedField.set(interactor, java.lang.Boolean.FALSE)
                        return@install null
                    }
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (targets.touchDownInExpandedField.getBoolean(interactor) &&
                    isTorchCurrentlyExpanded(targets, interactor)
                ) {
                    resetExpandedPress(targets, interactor)
                }
            }
            chain.proceed()
        }
    }

    private fun installFlashlightSideEffectHooks(targets: PluginTargets) {
        hooks.install(targets.disableStatusBarMethod, "plugin.flashlightLayout.disableStatusBar") { chain ->
            val layout = chain.thisObject as? View
            if (TorchIslandRegistry.isIslandLayout(layout)) {
                return@install null
            }
            chain.proceed()
        }

        hooks.install(targets.controllerStartMethod, "plugin.flashlightCtrl.onStart") { chain ->
            val controller = chain.thisObject
            val layout = targets.controllerLayoutField.get(controller) as? View
            logInfo(
                "ctrl.onStart layout=${layout?.let { System.identityHashCode(it) }} " +
                    "registered=${TorchIslandRegistry.isIslandLayout(layout)}",
            )
            if (TorchIslandRegistry.isIslandLayout(layout) && layout != null) {
                targets.controllerContextField.set(controller, layout.context)
                controllerByLayout[layout] = controller
            }
            val result = chain.proceed()
            if (TorchIslandRegistry.isIslandLayout(layout)) {
                // onStart() marks "full screen flashlight is showing". For the island that flag would make
                // ToggleChangeReceiver ignore close requests, so the notification could never be removed.
                clearFlashlightShowFlag(layout?.context)
                clearFlashlightLayoutBackground(layout)
                clearTextureViewOpacity(layout)
            }
            result
        }

        hooks.install(targets.layoutShowViewMethod, "plugin.flashlightLayout.showView") { chain ->
            val result = chain.proceed()
            val layout = chain.thisObject as? View
            logInfo(
                "layout.showView layout=${layout?.let { System.identityHashCode(it) }} " +
                    "registered=${TorchIslandRegistry.isIslandLayout(layout)}",
            )
            if (TorchIslandRegistry.isIslandLayout(layout) && layout != null) {
                clearFlashlightLayoutBackground(layout)
                clearTextureViewOpacity(layout)
                val needAnim = targets.layoutIsNeedAnimMethod.invoke(layout) as? Boolean ?: true
                if (!needAnim) {
                    // Without MiFlashlightLayout's alpha/blur show animation, onAnimEnd() never runs,
                    // so resume() must be called explicitly to start MglRenderer's FrameSync render loop.
                    targets.layoutResumeMethod.invoke(layout)
                }
                val controller = controllerByLayout[layout]
                if (controller != null) {
                    val ui = targets.controllerUiField.get(controller)
                    val manager = targets.controllerManagerField.get(controller)
                    val savedStrength = (manager?.let {
                        targets.managerGetLogicStrengthMethod.invoke(it) as? Float
                    }) ?: targets.controllerLogicProgressField.getFloat(controller)
                    if (savedStrength > 0f) {
                        val strength = savedStrength.coerceIn(MIN_TORCH_STRENGTH, 1f)
                        dragStates.getOrPut(controller) { DragState() }.lastNonZeroStrength = strength
                        if (ui != null) {
                            targets.uiSetProgressMethod.invoke(ui, strength)
                        }
                    }
                }
            }
            result
        }

        hooks.install(targets.seekBarTouchDoTouchMethod, "plugin.flashlightSeekBar.doTouch") { chain ->
            val touchListener = chain.thisObject
            val controller = targets.seekBarTouchControllerField.get(touchListener)
            val layout = controller?.let { targets.controllerLayoutField.get(it) as? View }
            if (controller == null || !TorchIslandRegistry.isIslandLayout(layout)) {
                return@install chain.proceed()
            }
            val event = chain.getArg(0) as? MotionEvent
            val state = dragStates.getOrPut(controller) { DragState() }
            when (event?.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    state.isDragging = true
                    state.draggedToZero = false
                    state.touchedZeroInGesture = false
                    state.preserveNotificationUntilMs = 0L
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    state.isDragging = false
                    if (state.touchedZeroInGesture && !state.draggedToZero) {
                        // The torch-off callback can arrive after the finger has already moved back up.
                        // Keep the notification in the island until that delayed callback is consumed.
                        state.preserveNotificationUntilMs =
                            System.currentTimeMillis() + TORCH_GESTURE_SETTLE_MS
                    }
                }
            }
            chain.proceed()
        }

        hooks.install(targets.controllerSetFlashlightStatusMethod, "plugin.flashlightCtrl.setFlashlightStatus") { chain ->
            val controller = chain.thisObject
            val layout = targets.controllerLayoutField.get(controller) as? View
            if (!TorchIslandRegistry.isIslandLayout(layout)) {
                return@install chain.proceed()
            }
            val percentage = chain.getArg(0) as Float
            val state = dragStates.getOrPut(controller) { DragState() }
            if (percentage <= 0.0f) {
                // Both dragging to zero and tapping the island off keep the island open and must
                // suppress the stock notification callbacks that would rebuild its layout.
                state.toggledFromIsland = true
                state.draggedToZero = true
                state.touchedZeroInGesture = true
            } else if (percentage > 0.0f) {
                if (state.draggedToZero || state.touchedZeroInGesture) {
                    // Tapping the island to turn the torch back on after dragging to zero is not a
                    // gesture, so DragState cannot tell the async torch-on callback to stay quiet.
                    // Keep suppressing the repost for the settle window, otherwise the stock
                    // controller republishes the notification and rebuilds MiFlashlightLayout.
                    state.preserveNotificationUntilMs =
                        System.currentTimeMillis() + TORCH_GESTURE_SETTLE_MS
                }
                // Do not erase touchedZeroInGesture here. The off notification callback is asynchronous
                // and may arrive after the first upward progress update.
                state.draggedToZero = false
                state.lastNonZeroStrength = percentage.coerceIn(MIN_TORCH_STRENGTH, 1f)
            }
            // Keep the \"torch is on\" bookkeeping in sync: dragging to 0 switches the torch off directly,
            // and MiFlashlightController.onStop relies on this flag to drop the island notification.
            runCatching {
                val ctx = targets.controllerContextField.get(controller) as? Context
                if (ctx != null) {
                    android.provider.Settings.Global.putInt(
                        ctx.contentResolver,
                        "mi_flashlight_is_torch_on",
                        if (percentage > 0.0f) 1 else 0,
                    )
                }
            }.onFailure { t -> logError("Failed to sync mi_flashlight_is_torch_on", t) }
            // Always proceed so MiFlashlightManager.asyncOperate(false) turns off the real torch immediately!
            chain.proceed()
        }

        hooks.install(targets.controllerUpdateFlashlightUiMethod, "plugin.flashlightCtrl.updateFlashlightUi") { chain ->
            val controller = chain.thisObject
            val layout = targets.controllerLayoutField.get(controller) as? View
            if (!TorchIslandRegistry.isIslandLayout(layout)) {
                return@install chain.proceed()
            }
            val state = dragStates[controller]
            val f2 = (chain.getArg(0) as Float).coerceIn(0f, 1f)
            if (state != null && (state.isDragging || state.draggedToZero)) {
                val ui = targets.controllerUiField.get(controller)
                if (ui != null) {
                    targets.uiSetProgressMethod.invoke(ui, f2)
                }
                return@install null
            }
            chain.proceed()
        }

        hooks.install(targets.controllerUpdateSeekBarProcessMethod, "plugin.flashlightCtrl.updateSeekBarProcess") { chain ->
            val controller = chain.thisObject
            val layout = targets.controllerLayoutField.get(controller) as? View
            if (!TorchIslandRegistry.isIslandLayout(layout)) {
                return@install chain.proceed()
            }
            val state = dragStates[controller]
            val f2 = (chain.getArg(0) as Float).coerceIn(0f, 1f)
            if (state != null && (state.isDragging || state.draggedToZero)) {
                val seekbar = targets.controllerGetSeekbarMethod.invoke(controller) as? ProgressBar
                if (seekbar != null && seekbar.visibility != View.GONE) {
                    seekbar.progress = (seekbar.max * f2).toInt()
                }
                return@install null
            }
            chain.proceed()
        }

        hooks.install(targets.enableStatusBarMethod, "plugin.flashlightLayout.enableStatusBar") { chain ->
            val layout = chain.thisObject as? View
            if (TorchIslandRegistry.isIslandLayout(layout)) {
                return@install null
            }
            chain.proceed()
        }

        hooks.install(targets.saveFlashlightShowStatusMethod, "plugin.toggleReceiver.saveShowStatus") { chain ->
            // MiFlashlightActivity marks "full screen flashlight is showing", which makes ToggleChangeReceiver
            // ignore notification open/close requests. While our vertical island is on screen the flag must
            // stay false, otherwise the island notification can never be posted or closed.
            if (hostViewsByKey.values.any { it.isAttachedToWindow && it.isShown }) {
                return@install chain.proceed(arrayOf(chain.getArg(0), false))
            }
            chain.proceed()
        }

        targets.focusCtrlAddIslandViewMethod?.let { addIslandViewMethod ->
            hooks.install(addIslandViewMethod, "plugin.focusCtrl.addDynamicIslandView") { chain ->
                val sbn = chain.getArg(1) as? StatusBarNotification
                if (sbn != null && isFlashlightSbn(sbn)) {
                    // The stock flashlight notification ships "islandFirstFloat": false, which keeps the
                    // island collapsed until the user taps it. Flip it so the island expands when posted.
                    runCatching {
                        sbn.notification.extras?.putBoolean(EXTRA_ISLAND_FIRST_FLOAT, true)
                        logInfo("forced islandFirstFloat=true on flashlight focus notification")
                    }.onFailure { t -> logError("Failed to force islandFirstFloat for flashlight", t) }
                }
                chain.proceed()
            }
        } ?: logInfo("FocusNotificationController.addDynamicIslandView not found")

        targets.safeguardsDelayCollapsedMethod?.let { delayCollapsedMethod ->
            hooks.install(delayCollapsedMethod, "plugin.safeguards.delayCollapsed") { chain ->
                if (isTorchIslandShowing(targets, chain.thisObject)) {
                    // Keep the auto expanded flashlight island on screen instead of collapsing after 5s.
                    return@install null
                }
                chain.proceed()
            }
        } ?: logInfo("DynamicIslandSafeguardsController.delayCollapsed not found")

        hooks.install(targets.showNotificationMethod, "plugin.notifMgr.showNotification") {
            // SystemUI (uid 10217) cannot post/update notifications as miui.systemui.plugin (uid 1000).
            null
        }

        hooks.install(targets.closeNotificationMethod, "plugin.notifMgr.closeNotification") {
            null
        }

        hooks.install(targets.controllerSetSwitchLottieMethod, "plugin.flashlightCtrl.setSwitchLottie") { chain ->
            val controller = chain.thisObject
            val layout = targets.controllerLayoutField.get(controller) as? View
            val strengthSupported = isStrengthLevelSupported(targets, controller)
            logInfo(
                "setSwitchLottie layout=${layout?.let { System.identityHashCode(it) }} " +
                    "registered=${TorchIslandRegistry.isIslandLayout(layout)} supported=$strengthSupported",
            )
            if (!TorchIslandRegistry.isIslandLayout(layout)) {
                return@install chain.proceed()
            }
            if (strengthSupported) {
                // Hide switch button & bottom draw-up indicator inside the vertical island.
                (targets.controllerGetSwitchLottieMethod.invoke(controller) as? View)?.visibility = View.GONE
                (targets.controllerGetBottomDrawUpMethod.invoke(controller) as? View)?.visibility = View.GONE
                return@install null
            }
            // Non-adjustable torch: setSwitchLottieView(false) is the entire stock fallback for the
            // full-screen page (bigger switch raised into the seekbar slot), so keep it and re-seat
            // the button inside the island instead of hiding it.
            val result = chain.proceed(arrayOf(false))
            val switchView = targets.controllerGetSwitchLottieMethod.invoke(controller) as? View
            if (layout != null && switchView != null) {
                applyFallbackSwitchLayout(layout, switchView)
                switchViewsByLayout[layout] = switchView
            }
            // The island only exists while the torch is on; stock would have set this from the torch
            // callback already, but a first tap before that callback arrives must still turn it off.
            runCatching { targets.controllerSetSwitchStatusMethod.invoke(controller, java.lang.Boolean.TRUE) }
                .onFailure { t -> logError("Failed to mark flashlight switch as on", t) }
            (targets.controllerGetBottomDrawUpMethod.invoke(controller) as? View)?.visibility = View.GONE
            result
        }

        hooks.install(targets.controllerSetSeekbarMethod, "plugin.flashlightCtrl.setSeekbar") { chain ->
            val controller = chain.thisObject
            val layout = targets.controllerLayoutField.get(controller) as? View
            logInfo(
                "setSeekbar layout=${layout?.let { System.identityHashCode(it) }} " +
                    "registered=${TorchIslandRegistry.isIslandLayout(layout)} supported=${chain.getArg(0)}",
            )
            if (!TorchIslandRegistry.isIslandLayout(layout)) {
                return@install chain.proceed()
            }
            var supported = chain.getArg(0) as Boolean
            if (!supported && isEmulator()) {
                val manager = targets.controllerManagerField.get(controller)
                if (manager != null) {
                    val curMax = targets.managerMaxStrengthField.getInt(manager)
                    if (curMax < 100) {
                        targets.managerMaxStrengthField.setInt(manager, 100)
                    }
                }
                supported = true
            }
            val result = chain.proceed(arrayOf(supported))
            clearFlashlightLayoutBackground(layout)
            fallbackSwitchMode = !supported
            fakeViewsByKey.values.forEach { it.setFallback(fallbackSwitchMode) }
            if (supported) {
                adaptSeekbarForIsland(targets, controller)
                if (isEmulator()) {
                    targets.controllerSetSwitchStatusMethod.invoke(controller, java.lang.Boolean.TRUE)
                }
                (targets.controllerGetSwitchLottieMethod.invoke(controller) as? View)?.visibility = View.GONE
            } else {
                // The seekbar is hidden by the stock call above; setSwitchLottieView(false) runs next
                // and turns the Lottie switch into the island's only control.
                logInfo("flashlight strength unsupported, falling back to the Lottie switch")
            }
            (targets.controllerGetBottomDrawUpMethod.invoke(controller) as? View)?.visibility = View.GONE
            result
        }

        targets.controllerGetSeekBarTouchLengthMethod?.let { getTouchLen ->
            hooks.install(getTouchLen, "plugin.flashlightCtrl.seekBarTouchLength") { chain ->
                val controller = chain.thisObject
                val layout = targets.controllerLayoutField.get(controller) as? View
                if (TorchIslandRegistry.isIslandLayout(layout)) {
                    val ctx = layout?.context ?: pluginContext
                    if (ctx != null) {
                        return@install TorchIslandSpecs.dp(ctx, TorchIslandSpecs.SEEKBAR_HEIGHT_DP)
                    }
                }
                chain.proceed()
            }
        }

        targets.uiOpenGlInitMethod?.let { initMethod ->
            hooks.install(initMethod, "plugin.flashlightUiOpenGl.init") { chain ->
                val viewStub = chain.getArg(2) as? View
                val container = viewStub?.parent as? ViewGroup
                val isIsland = isInsideIslandLayout(container)
                val result = chain.proceed()
                if (isIsland && container != null) {
                    // GLTextureView inherits TextureView's default isOpaque=true, which forces opaque black
                    // compositing instead of letting DynamicIslandExpandedView's blur material show through.
                    for (i in 0 until container.childCount) {
                        val child = container.getChildAt(i)
                        if (child is TextureView) {
                            child.isOpaque = false
                            logInfo("set GLTextureView isOpaque=false")
                        }
                    }
                }
                result
            }
        } ?: logInfo("MiFlashlightUiOpenGl.init not found")
    }

    private fun clearFlashlightLayoutBackground(layout: View?) {
        // mi_flashlight_layout.xml sets @color/flashlight_background_press_black on its inflated root
        // FrameLayout, which would otherwise paint solid black over the island's system blur material.
        val group = layout as? ViewGroup ?: return
        group.background = null
        for (i in 0 until group.childCount) {
            group.getChildAt(i).background = null
        }
    }

    private fun clearTextureViewOpacity(view: View?) {
        when (view) {
            is TextureView -> if (view.isOpaque) view.isOpaque = false
            is ViewGroup -> for (i in 0 until view.childCount) {
                clearTextureViewOpacity(view.getChildAt(i))
            }
        }
    }

    private fun isInsideIslandLayout(view: View?): Boolean {
        var current: View? = view
        while (current != null) {
            if (TorchIslandRegistry.isIslandLayout(current)) return true
            current = current.parent as? View
        }
        return false
    }

    private fun isStrengthLevelSupported(targets: PluginTargets, controller: Any): Boolean {
        val manager = runCatching { targets.controllerManagerField.get(controller) }.getOrNull()
            ?: return false
        // Same threshold as MiFlashlightManager.isSupportStrengthLevel().
        return runCatching {
            targets.managerMaxStrengthField.getInt(manager) >= 100
        }.getOrDefault(false)
    }

    private fun applyFallbackSwitchLayout(layout: View, switchView: View) {
        val ctx = layout.context
        // Stock already resized the button to mi_no_seekbar_switch_btn_size; keep that size and only
        // move it, so the island fallback stays visually identical to the native page.
        val current = switchView.layoutParams
        val stockSize = if (current != null) maxOf(current.width, current.height) else 0
        val size = if (stockSize > 0) stockSize else TorchIslandSpecs.fallbackSwitchSizePx(ctx)
        switchView.visibility = View.VISIBLE
        switchView.layoutParams = FrameLayout.LayoutParams(
            size,
            size,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = TorchIslandSpecs.fallbackSwitchMarginBottomPx(ctx, size)
        }
        switchView.requestLayout()
    }

    private fun adaptSeekbarForIsland(targets: PluginTargets, controller: Any) {
        val seekbarContainer = targets.controllerGetSeekbarContainerMethod.invoke(controller) as? View ?: return
        val touchView = targets.controllerGetSeekbarTouchViewMethod.invoke(controller) as? View
        val ctx = seekbarContainer.context

        (seekbarContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = TorchIslandSpecs.dp(ctx, TorchIslandSpecs.SEEKBAR_WIDTH_DP)
            lp.height = TorchIslandSpecs.dp(ctx, TorchIslandSpecs.SEEKBAR_HEIGHT_DP)
            lp.bottomMargin = TorchIslandSpecs.dp(ctx, TorchIslandSpecs.SEEKBAR_MARGIN_BOTTOM_DP)
            seekbarContainer.layoutParams = lp
        }

        (touchView?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.bottomMargin = 0
            lp.marginStart = 0
            lp.marginEnd = 0
            touchView.layoutParams = lp
        }
    }

    private fun getOrCreateHostView(
        targets: PluginTargets,
        ctx: Context,
        key: String,
    ): TorchIslandHostView {
        hostViewsByKey[key]?.let { return it }
        val host = TorchIslandHostView(
            pluginContext = ctx,
            createFlashlightLayout = { context ->
                val manager = PluginTargetResolver.resolveFlashlightManager(targets)
                    ?: error("MiFlashlightManager unavailable in PluginComponent")
                val layout = targets.getMiFlashlightLayoutMethod.invoke(manager, context, false) as View
                // mi_flashlight_layout.xml paints flashlight_background_press_black on its root. Clear it
                // before the view can draw even one frame, not only later in the showView hook.
                clearFlashlightLayoutBackground(layout)
                clearTextureViewOpacity(layout)
                logInfo("created MiFlashlightLayout hash=${System.identityHashCode(layout)}")
                layout
            },
            dismissFlashlightLayout = { layoutHash ->
                logInfo("dismiss MiFlashlightLayout hash=$layoutHash")
                val manager = PluginTargetResolver.resolveFlashlightManager(targets)
                if (manager != null) {
                    targets.dismissMethod.invoke(manager, layoutHash)
                }
            },
            isExpandedState = { view ->
                isAncestorExpanded(targets, view)
            },
            onTapStart = { layout ->
                tapStartTorchOn[layout] = isTorchOn(layout)
            },
            onTap = { layout, rawX, rawY ->
                handleIslandTap(targets, layout, rawX, rawY)
            },
            onReleaseTouch = {
                resetLatestExpandedPress(targets)
            },
            onExpandedLayout = { layout ->
                findContentView(layout)?.let { contentView ->
                    markAsUserExpanded(targets, contentView)
                    updateOutsideTapMonitor(targets, contentView, true)
                }
            },
            onCollapsedWithLayout = { layout ->
                findContentView(layout)?.let { contentView ->
                    updateOutsideTapMonitor(targets, contentView, false)
                }
                val torchOff = isTorchTurnedOffForLayout(targets, layout)
                if (!torchOff) {
                    clearDragToZero()
                }
                if (torchOff) {
                    sendCloseFlashlightIslandBroadcast(layout.context)
                }
            },
            logError = logError,
        )
        hostViewsByKey[key] = host
        return host
    }

    private fun handleIslandTap(targets: PluginTargets, layout: View, rawX: Float, rawY: Float) {
        if (fallbackSwitchMode) {
            val switchView = switchViewsByLayout[layout]
            if (switchView == null) {
                logInfo("tap-to-toggle: fallback switch unavailable")
                return
            }
            if (switchView.visibility == View.VISIBLE && isPointInsideView(switchView, rawX, rawY)) {
                // The stock switch has its own click listener; let it toggle once instead of twice.
                return
            }
            logInfo("tap-to-toggle: forwarding tap to fallback switch")
            runCatching { switchView.performClick() }
                .onFailure { t -> logError("Failed to click fallback torch switch", t) }
            return
        }
        val controller = controllerByLayout[layout] ?: return
        val wasOn = tapStartTorchOn.remove(layout) ?: isTorchOn(layout)
        if (wasOn) {
            logInfo("tap-to-toggle: turning torch off")
            runCatching { targets.controllerSetFlashlightStatusMethod.invoke(controller, 0f) }
                .onFailure { t -> logError("Failed to turn torch off from island tap", t) }
        } else {
            val strength = restoreTorchStrength(targets, controller)
            logInfo("tap-to-toggle: turning torch on strength=$strength")
            runCatching { targets.controllerSetFlashlightStatusMethod.invoke(controller, strength) }
                .onFailure { t -> logError("Failed to turn torch on from island tap", t) }
        }
    }

    private fun isTorchOn(layout: View): Boolean {
        return runCatching {
            android.provider.Settings.Global.getInt(
                layout.context.contentResolver,
                SETTING_TORCH_ON,
                0,
            ) == 1
        }.getOrDefault(false)
    }

    private fun isPointInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        if (view.width <= 0 || view.height <= 0) return false
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return rawX >= location[0] && rawX < location[0] + view.width &&
            rawY >= location[1] && rawY < location[1] + view.height
    }

    private fun restoreTorchStrength(targets: PluginTargets, controller: Any): Float {
        val remembered = dragStates[controller]?.lastNonZeroStrength ?: 0f
        if (remembered > 0f) return remembered.coerceIn(MIN_TORCH_STRENGTH, 1f)
        val manager = runCatching { targets.controllerManagerField.get(controller) }.getOrNull()
        val saved = manager?.let {
            runCatching { targets.managerGetLogicStrengthMethod.invoke(it) as? Float }.getOrNull()
        } ?: runCatching { targets.controllerLogicProgressField.getFloat(controller) }.getOrNull()
        if (saved != null && saved > 0f) return saved.coerceIn(MIN_TORCH_STRENGTH, 1f)
        return DEFAULT_TORCH_STRENGTH
    }

    private fun isIslandCurrentlyExpanded(targets: PluginTargets, contentView: View?): Boolean {
        if (contentView == null) return false
        val coordinator = runCatching { targets.getEventCoordinatorMethod.invoke(contentView) }.getOrNull()
            ?: return false
        val windowView = runCatching { targets.coordinatorGetWindowViewMethod.invoke(coordinator) }.getOrNull()
            ?: return false
        val expanded = runCatching { targets.getCurrentExpandedStateMethod.invoke(windowView) }.getOrNull()
        return expanded != null && expanded === contentView
    }

    private fun isExpandedLike(targets: PluginTargets, state: Any?): Boolean {
        if (state == null) return false
        return targets.stateExpandedClass.isInstance(state) ||
            targets.stateBigIslandClass.isInstance(state) ||
            targets.stateShowOnceBigIslandClass.isInstance(state)
    }

    private fun isAncestorExpanded(targets: PluginTargets, view: View): Boolean {
        var parent = view.parent
        while (parent != null) {
            if (targets.baseContentViewClass.isInstance(parent)) {
                val state = targets.getStateMethod.invoke(parent)
                return isExpandedLike(targets, state)
            }
            parent = parent.parent
        }
        return false
    }

    private fun findHostView(root: View): TorchIslandHostView? {
        if (root is TorchIslandHostView) return root
        if (root !is ViewGroup) return null
        for (i in 0 until root.childCount) {
            val found = findHostView(root.getChildAt(i))
            if (found != null) return found
        }
        return null
    }

    private fun isEmulator(): Boolean {
        return Build.HARDWARE.contains("ranchu", ignoreCase = true) ||
            Build.HARDWARE.contains("goldfish", ignoreCase = true) ||
            Build.FINGERPRINT.contains("generic", ignoreCase = true) ||
            Build.MODEL.contains("Emulator", ignoreCase = true)
    }

    private fun getOrCreateFakeView(ctx: Context, key: String): TorchIslandFakeView {
        fakeViewsByKey[key]?.let { return it }
        val fake = TorchIslandFakeView(ctx)
        fake.setFallback(fallbackSwitchMode)
        fakeViewsByKey[key] = fake
        return fake
    }

    private fun resolvePluginContextFallback(targets: PluginTargets, data: Any): Context? {
        val existing = targets.dataGetViewMethod.invoke(data) as? View
        val ctx = existing?.context
        if (ctx != null) {
            pluginContext = ctx
            return ctx
        }
        return null
    }

    private fun isTorchIslandShowing(targets: PluginTargets, safeguardsController: Any?): Boolean {
        val windowView = targets.safeguardsWindowViewField.get(safeguardsController) ?: return false
        val candidates = listOfNotNull(
            runCatching { targets.getCurrentExpandedStateMethod.invoke(windowView) }.getOrNull(),
            runCatching { targets.getCurrentBigIslandStateMethod.invoke(windowView) }.getOrNull(),
        )
        return candidates.any { contentView ->
            val data = runCatching { targets.getCurrentIslandDataMethod.invoke(contentView) }.getOrNull()
            isFlashlightIsland(targets, data)
        }
    }

    private fun isFlashlightSbn(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName == PLUGIN_PKG && sbn.notification.channelId == "flashlight_channel") {
            return true
        }
        val param = sbn.notification.extras?.getString("miui.focus.param")
        if (param != null && param.contains("\"miui_flashlight\"")) {
            return true
        }
        val ticker = sbn.notification.extras?.getString("miui.island.tickerData")
        return ticker != null && ticker.contains("flash_light_icon")
    }

    private fun isFlashlightIsland(targets: PluginTargets, data: Any?): Boolean {
        if (data == null) return false
        val extras = targets.dataGetExtrasMethod.invoke(data) as? Bundle ?: return false
        @Suppress("DEPRECATION")
        val sbn = extras.getParcelable<StatusBarNotification>("miui.sbn") ?: return false
        return isFlashlightSbn(sbn)
    }

    private fun isTorchCurrentlyExpanded(targets: PluginTargets, interactor: Any): Boolean {
        val windowView = targets.touchWindowViewField.get(interactor) ?: return false
        val expandedContentView = targets.getCurrentExpandedStateMethod.invoke(windowView) ?: return false
        val data = targets.getCurrentIslandDataMethod.invoke(expandedContentView) ?: return false
        return isFlashlightIsland(targets, data)
    }

    private fun isTorchOffByDragToZero(): Boolean {
        val now = System.currentTimeMillis()
        synchronized(dragStates) {
            var protected = false
            dragStates.values.forEach { state ->
                if (state.toggledFromIsland ||
                    state.draggedToZero ||
                    (state.isDragging && state.touchedZeroInGesture) ||
                    state.preserveNotificationUntilMs > now
                ) {
                    protected = true
                } else if (!state.isDragging) {
                    state.touchedZeroInGesture = false
                    state.preserveNotificationUntilMs = 0L
                }
            }
            return protected
        }
    }

    private fun clearDragToZero() {
        synchronized(dragStates) {
            dragStates.values.forEach {
                it.draggedToZero = false
                it.touchedZeroInGesture = false
                it.preserveNotificationUntilMs = 0L
                it.toggledFromIsland = false
            }
        }
    }

    private fun isTorchTurnedOffForLayout(targets: PluginTargets, layout: View): Boolean {
        val controller = controllerByLayout[layout] ?: return false
        val state = dragStates[controller]
        if (state?.draggedToZero == true) return true
        val switchStatus = runCatching {
            targets.controllerGetSwitchStatusMethod.invoke(controller) as? Boolean
        }.getOrNull()
        return switchStatus == false
    }

    private fun clearFlashlightShowFlag(context: Context?) {
        val ctx = context ?: return
        runCatching {
            android.provider.Settings.Global.putInt(ctx.contentResolver, "mi_flashlight_is_flashlight_show", 0)
        }.onFailure { t -> logError("Failed to clear mi_flashlight_is_flashlight_show", t) }
    }

    private fun sendCloseFlashlightIslandBroadcast(fallbackContext: Context) {
        clearDragToZero()
        runCatching {
            val sysCtx = runCatching {
                Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null) as? Context
            }.getOrNull() ?: fallbackContext
            // ToggleChangeReceiver ignores close requests while this flag is set.
            runCatching {
                android.provider.Settings.Global.putInt(
                    sysCtx.contentResolver,
                    "mi_flashlight_is_flashlight_show",
                    0,
                )
            }
            sendFlashlightToggleBroadcast(sysCtx, torchOn = false, operation = OP_CANCEL)
            Unit
        }.onFailure { t ->
            logError("Failed to close flashlight island notification on collapse while torch off", t)
        }
    }

    private fun sendFlashlightToggleBroadcast(context: Context, torchOn: Boolean, operation: Int) {
        runCatching {
            val intent = Intent(ACTION_TOGGLE_FLASHLIGHT).apply {
                setPackage(PLUGIN_PKG)
                putExtra("flashlight_is_open_or_close", torchOn)
                putExtra("notification_operation", operation)
            }
            context.sendBroadcast(intent)
        }.onFailure { t -> logError("Failed to send flashlight toggle broadcast", t) }
    }

    private fun resetLatestExpandedPress(targets: PluginTargets) {
        val interactor = latestTouchInteractorRef?.get() ?: return
        resetExpandedPress(targets, interactor)
    }

    private fun resetExpandedPress(targets: PluginTargets, interactor: Any) {
        runCatching {
            val provider = targets.touchEventCoordinatorField.get(interactor) ?: return
            val getMethod = provider.javaClass.methods.firstOrNull { it.name == "get" && it.parameterCount == 0 }
                ?: return
            val coordinator = getMethod.invoke(provider) ?: return
            targets.eventCoordinatorResetPressMethod.invoke(
                coordinator,
                java.lang.Boolean.FALSE,
                java.lang.Boolean.FALSE,
                java.lang.Boolean.TRUE,
            )
        }
    }

    private fun readTouchSlop(targets: PluginTargets, interactor: Any): Float {
        val constants = targets.touchConstantsField.get(interactor) ?: return DEFAULT_TOUCH_SLOP_PX
        val flow = targets.touchConstantsGetTouchSlopMethod.invoke(constants) ?: return DEFAULT_TOUCH_SLOP_PX
        val getValue = flow.javaClass.methods.firstOrNull { it.name == "getValue" && it.parameterCount == 0 }
            ?: return DEFAULT_TOUCH_SLOP_PX
        val value = getValue.invoke(flow) as? Int ?: return DEFAULT_TOUCH_SLOP_PX
        return value.toFloat()
    }

    fun releaseForReload() {
        for (host in hostViewsByKey.values) {
            host.releaseNow()
        }
        hostViewsByKey.clear()
        fakeViewsByKey.clear()
        controllerByLayout.clear()
        dragStates.clear()
        switchViewsByLayout.clear()
        tapStartTorchOn.clear()
        latestTouchInteractorRef = null
    }

    private companion object {
        const val PLUGIN_PKG = "miui.systemui.plugin"
        const val EXTRA_ISLAND_FIRST_FLOAT = "miui.island.firstFloat"
        const val SETTING_TORCH_ON = "mi_flashlight_is_torch_on"
        const val ACTION_TOGGLE_FLASHLIGHT = "miui.systemui.action.ACTION_TOGGLE_FLASHLIGHT"
        const val OP_CANCEL = 0
        const val OP_RESEND = 2
        const val OP_SUPPRESS = 3
        const val TORCH_GESTURE_SETTLE_MS = 900L
        const val DEFAULT_TOUCH_SLOP_PX = 24f
        const val MIN_TORCH_STRENGTH = 0.15f
        const val DEFAULT_TORCH_STRENGTH = 0.5f
    }
}
