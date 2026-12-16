# HyperOS flashlight island — analysis notes

Reference notes for anyone (human or agent) working on TorchIsland without access to the device or the
decompiled APK. Everything here is the distilled result of the static analysis that produced this module:
class/member names, control flow and the ROM behaviours the hooks work around. No Xiaomi code is reproduced.

Verified against: HyperOS `OS4.0.24.0.XFRCNXM` and `OS4.0.4.0.XBLCNXM` (Android 17 / SDK 37).
Names below are as observed at that time; a future ROM may rename them (see `PluginTargetResolver`).

## 1. Who runs what

| Piece | Package / process | Notes |
| --- | --- | --- |
| Super Island + flashlight UI | `miui.systemui.plugin` (`MIUISystemUIPlugin.apk`) | Loaded by SystemUI through its own ClassLoader; runs **inside** the SystemUI process |
| Island host / notification pipeline | `com.android.systemui` | The only scope of this module |
| Full-screen flashlight page | `MiFlashlightActivity` (plugin) | What an island tap used to launch |

Two facts that drive most of the module:

- **Same process, different UID.** SystemUI runs as uid `10217`, but the flashlight notification belongs to
  `miui.systemui.plugin` (uid `1000`). Posting/updating it from the SystemUI context silently fails, so
  `NotificationManager.showNotification`/`closeNotification` are neutralised and the island is driven through
  the `ACTION_TOGGLE_FLASHLIGHT` broadcast instead.
- **Plugin classes appear late.** Nothing under `miui.systemui.*` is resolvable until
  `DynamicIslandPluginController#onPluginLoaded` hands the plugin ClassLoader over.

## 2. Dynamic island classes (plugin)

```text
miui.systemui.dynamicisland.window.DynamicIslandWindowViewController
  addDynamicIslandView(DynamicIslandData, boolean)
  updateDynamicIslandView(DynamicIslandData, boolean)
miui.systemui.dynamicisland.window.DynamicIslandWindowView
  getCurrentExpandedState()      // the content view currently shown expanded
  getCurrentBigIslandState()
miui.systemui.dynamicisland.window.DynamicIslandSafeguardsController
  delayCollapsed(...)            // auto-collapse timer, field: windowView
miui.systemui.dynamicisland.window.content.DynamicIslandBaseContentView
  updateExpandedSize(int, int, DynamicIslandData)
  getCurrentIslandData() / getState() / setState(DynamicIslandState) / getLastState()
  getExpandedView() / setExpandedViewWidth(int) / setExpandedViewHeight(int)
  setExpandedViewMarginHorizontal(int) / updateViewLayoutParams(View, int, int)
  getDynamicIslandEventCoordinator()
miui.systemui.dynamicisland.window.content.DynamicIslandContentView
  onIslandClick()                // tap handler, launches the full-screen page
miui.systemui.dynamicisland.window.content.DynamicIslandContentFakeView
miui.systemui.dynamicisland.event.DynamicIslandState(+ $Expanded / $BigIsland / $ShowOnceBigIsland)
miui.systemui.dynamicisland.event.DynamicIslandEventCoordinator
  getUserExpanded() / setUserExpanded(boolean)
  resetPress(boolean, boolean, boolean)
  handleExpandGestureListener(android.graphics.Region)   // registers the outside-tap monitor
  getWindowView()
miui.systemui.dynamicisland.touch.domain.interactor.DynamicIslandTouchInteractor
  onInterceptTouchEvent(MotionEvent, String)
  fields: initX, initY, direction, intercepted, downInExpanded, touchConstants, windowView, eventCoordinator(Lazy)
miui.systemui.dynamicisland.touch.Direction               // enum with UP / DOWN
miui.systemui.dynamicisland.touch.data.repository.DynamicIslandTouchConstantsRepository
  getTouchSlop()                // StateFlow, read via getValue()
miui.systemui.dynamicisland.anim.ui.animator.IslandPropertyUpdater
  containerClipRadius(float top, float bottom)            // field: view
miui.systemui.dynamicisland.DynamicIslandUtils           // INSTANCE singleton
  getScreenWidthOld(Context)
com.android.systemui.plugins.miui.dynamicisland.DynamicIslandData
  getKey() / getView() / setView(View) / getFakeView() / setFakeView(View) / getExtras()
```

`DynamicIslandData` is the only object that carries the island content, so swapping `view`/`fakeView` there is
what replaces the stock flashlight layout. `fakeView` is the snapshot used during expand/collapse animation.

## 3. Flashlight classes (plugin)

```text
miui.systemui.flashlight.MiFlashlightManager
  getMiFlashlightLayout(Context, boolean)  // boolean: whether the full-screen activity owns it
  dismiss(int)                             // layout identityHashCode
  hideFlashlight()
  asyncOperate(boolean, ...)               // on/off; called by setFlashlightStatus internally
  asyncToggleFlashLight(float, ...)        // strength change
  saveLogicStrength(float) / getLogicStrength()
  field maxStrength                        // >= 100  <=>  torch supports strength levels
miui.systemui.flashlight.MiFlashlightController
  onStart() / onStop()
  setSeekbar(boolean)                      // true = strength adjustable
  setSwitchLottieView(boolean)             // builds/shows the Lottie on-off button (non-adjustable path)
  setSwitchStatus(Boolean) / getSwitchStatus()
  setFlashlightStatus(float percentage)    // 0..1; percentage <= 0 turns the torch off
  updateFlashlightUi(float) / updateSeekBarProcess(float)
  getSeekbarContainer() / getSeekbarTouchView() / getSeekBarBg() / getSeekbar()
  getSwitchLottieView() / getBottomDrawUpView() / getSeekBarTouchLength()
  fields: context, miFlashlightLayout, miFlashlightManager, miFlashlightUi, logicProgress(float)
miui.systemui.flashlight.view.MiFlashlightLayout          // FrameLayout
  showView() / isNeedAnim() / resume() / disableStatusBar() / enableStatusBar()
miui.systemui.flashlight.MiFlashlightController$seekBarOnTouchListener$2$1
  doTouch(MotionEvent)                     // field this$0 -> controller
miui.systemui.flashlight.effect.MiFlashlightUi
  setProgress(float)
miui.systemui.flashlight.effect.MiFlashlightUiOpenGl
  init(5 args)                             // inflates the GL TextureView through a ViewStub
miui.systemui.flashlight.ToggleChangeReceiver(+ $Companion)
  saveFlashlightShowStatus(Context, boolean)
miui.systemui.flashlight.NotificationManager
  showNotification(Context) / closeNotification(Context)
miui.systemui.notification.focus.FocusNotificationController
  addDynamicIslandView(<content>, StatusBarNotification)
```

SystemUI side:

```text
com.android.systemui.statusbar.notification.DynamicIslandPluginController
  onPluginLoaded(Plugin, Context, PluginLifecycleManager)
  getContent()                                    // nullable target, early-attach fallback
  field _currentPlugin (or currentPlugin)         // StateFlow -> .value -> field "plugin"
com.android.systemui.controlcenter.policy.MiuiFlashlightControllerImpl
  handleFocusNotificationOrStatus(boolean isOpen, int operation, UserHandle)
```

## 4. Identifying the flashlight island

All three signals come from the `StatusBarNotification` stored under the `miui.sbn` extra of
`DynamicIslandData.getExtras()`:

- `sbn.packageName == "miui.systemui.plugin"` and `sbn.notification.channelId == "flashlight_channel"`
- `extras["miui.focus.param"]` contains `"miui_flashlight"`
- `extras["miui.island.tickerData"]` contains `"flash_light_icon"`

`miui.island.firstFloat == true` in the notification extras is what makes the island expand on arrival; the
stock flashlight notification ships `false`, so the module flips it in
`FocusNotificationController.addDynamicIslandView`.

## 5. Shared state outside the process

| Key | Kind | Meaning / caveat |
| --- | --- | --- |
| `mi_flashlight_is_torch_on` | `Settings.Global` | Torch on/off bookkeeping; the module keeps it synced with the slider percentage |
| `mi_flashlight_is_flashlight_show` | `Settings.Global` | Set by `MiFlashlightActivity`. **Must stay `0` while the island is visible**, otherwise `ToggleChangeReceiver` ignores close requests and the island can never be removed |
| `mi_flashlight_strength` | `Settings.Global` | Persisted brightness used by `MiFlashlightManager.saveLogicStrength/getLogicStrength` |
| `miui.systemui.action.ACTION_TOGGLE_FLASHLIGHT` | broadcast, package `miui.systemui.plugin` | Extras: `flashlight_is_open_or_close` (boolean), `notification_operation` (int). Operations observed: `0` cancel, `2` resend, `3` suppress repost |

## 6. Island lifecycle as observed

1. Torch turns on → SystemUI builds the focus notification → `FocusNotificationController.addDynamicIslandView`
   → `DynamicIslandWindowViewController.addDynamicIslandView(data, ...)`.
2. The module swaps `data.view`/`data.fakeView` for its own host/fake views (per `data.getKey()`).
3. `DynamicIslandBaseContentView.updateExpandedSize` sizes the expanded card; the module forces 216x292dp and
   centres it.
4. `setState(Expanded/BigIsland/...)` runs; the host attaches a real `MiFlashlightLayout` obtained from
   `MiFlashlightManager.getMiFlashlightLayout(context, false)` and keeps it while expanded (350 ms grace on
   collapse).
5. Touch: `DynamicIslandTouchInteractor.onInterceptTouchEvent` decides between island gestures (collapse,
   swipe) and the child views. Without help it steals vertical drags, so the module marks the gesture as
   non-intercepted with a direction and lets the stock vertical seekbar consume it.
6. Dragging the slider calls `setFlashlightStatus(percentage)`; at `<= 0` the manager turns the torch off
   **asynchronously**, which posts a cancel notification that would destroy and rebuild the island mid-gesture.
   `handleFocusNotificationOrStatus` therefore rewrites the operation to `3` while a gesture owns the zero
   crossing (`DragState`).
7. Collapse: the host dismisses the layout via `MiFlashlightManager.dismiss(layoutHash)`; if the torch ended up
   off, an `ACTION_TOGGLE_FLASHLIGHT` cancel broadcast removes the leftover notification.

## 7. Stock behaviours the hooks work around

| Stock behaviour | Where it hurts | Hook |
| --- | --- | --- |
| Tapping the expanded island opens `MiFlashlightActivity` | Leaves the island | `plugin.contentView.onIslandClick` → no-op |
| Tap on blank island area is handled by `DynamicIslandContentView` | Tap anywhere could not be observed | host consumes touches (`TorchIslandHostView.onTouchEvent`) and toggles the torch |
| Auto-collapse after ~5 s | Torch stays on | `plugin.safeguards.delayCollapsed` → skipped for the flashlight island |
| `mi_flashlight_is_flashlight_show` set by the full-screen page | Island notification becomes undismissable | `plugin.toggleReceiver.saveShowStatus` forced to `false`, `plugin.flashlightCtrl.onStart` clears the flag |
| `MiFlashlightLayout` disables the status bar | Status bar disappears with the island | `disableStatusBar`/`enableStatusBar` → no-op inside the island |
| Root of `mi_flashlight_layout.xml` paints `@color/flashlight_background_press_black`, and the GL `TextureView` is `isOpaque = true` | Hides the island's system blur material | cleared in `plugin.flashlightLayout.showView`, `isOpaque = false` in `plugin.flashlightUiOpenGl.init` |
| Without `isNeedAnim()` the show animation never calls `onAnimEnd()` | `MglRenderer` never starts its frame loop | `layoutResumeMethod` invoked explicitly |
| Non-adjustable torch replaces the seekbar with the Lottie switch | Empty island | switch kept and re-seated into the seekbar slot, `setSwitchStatus(true)` forced |
| `containerClipRadius` is larger than the content | The 12 % white island stroke shows through | radius clamped to `@dimen/island_radius` |
| Posting notifications from the SystemUI uid | Silently dropped | `plugin.notifMgr.showNotification`/`closeNotification` → no-op |

## 8. Geometry

All in `TorchIslandSpecs`:

- Expanded card 216 x 292 dp, corner radius = plugin `@dimen/island_radius` (fallback 30 dp).
- Vertical seekbar slot: 7 x 108 dp, 22 dp above the bottom edge. The seekbar touch view is stretched to
  `MATCH_PARENT` so a drag anywhere on the card changes brightness.
- Fallback Lottie switch: `@dimen/mi_no_seekbar_switch_btn_size` (fallback 68 dp), vertically centred on the old
  seekbar slot centre (22 + 108/2 dp from the bottom).

## 9. Known unknowns (do not state these as facts)

- The exact second parameter of `MiFlashlightManager.asyncOperate` / `asyncToggleFlashLight`. The module never
  calls them directly; `targetResolver` matches them by name plus parameter count/type only.
- Whether the stock Lottie switch uses an `OnClickListener` or an `OnTouchListener`. Tap-to-toggle in the
  fallback path calls `performClick()`, which assumes the former.
- Whether the seekbar touch view treats a zero-movement tap as a brightness change. Tap detection therefore
  snapshots the torch state on `ACTION_DOWN` and applies the desired state afterwards.
- Names/behaviours on HyperOS builds other than the two listed above.

## 10. Verifying a change

There are no automated tests; a green build only proves compilation and lint. Behaviour has to be checked on a
HyperOS device or emulator with LSPosed (scope `com.android.systemui`):

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk   # autoHotReload picks it up live
adb shell killall com.android.systemui                     # full restart when needed
```

Expected log lines (LSPosed log, tag `TorchIsland`): `SystemUI plugin bridge hooks installed`, then
`MIUISystemUIPlugin hooks installed`. On an emulator `MiFlashlightManager.maxStrength` is forced to 100 so the
adjustable path can be exercised.
