# TorchIsland

[简体中文](README.md)

An LSPosed module (libxposed API 102) for HyperOS that turns the flashlight Super Island into an in-place brightness control.

<p align="center">
  <img src="docs/screenshots/torch-on.png" width="240" alt="Expanded flashlight island at full brightness">
  &nbsp;&nbsp;
  <img src="docs/screenshots/torch-off.png" width="240" alt="Flashlight island after dragging the slider to zero, torch off and island still open">
</p>

## Features

- The island expands on its own when the torch turns on and stays open instead of collapsing after 5 seconds.
- The expanded island is a tall card centered at the top of the screen. It uses the system `island_radius`, so its corners line up with the stock island outline.
- The card hosts the stock `MiFlashlightLayout` from `miui.systemui.plugin`: the GL beam effect, the vertical seekbar, haptics and localized strings. The on/off button and the swipe-up hint are hidden.
- Drag vertically to change brightness. Dragging to zero turns the torch off without rebuilding the island, so you can drag back up to turn it on again.
- Tap anywhere on the expanded island to toggle the torch; if the island is still open after dragging to zero, a tap turns it back on at the previous brightness.
- On torches without adjustable strength the island doesn't go blank: it shows the stock switch button, placed the same way as on the native full-screen flashlight page, so tapping the button or anywhere else on the island turns the torch off.
- Swipe sideways or tap outside to collapse. Tapping inside the card no longer opens the full-screen flashlight page.
- The status bar is no longer disabled while the flashlight UI is on screen.
- If the island collapses while the torch is off, the flashlight notification is removed.

## Requirements

- HyperOS with Super Island. Tested on `OS4.0.24.0.XFRCNXM` and `OS4.0.4.0.XBLCNXM` (Android 17 / SDK 37). Other builds may work but have not been tested.
- Root and an LSPosed build that supports the modern libxposed API 102.
- A torch with adjustable strength (`FLASH_INFO_STRENGTH_MAXIMUM_LEVEL >= 100`) for the brightness slider. Without it, the island shows the stock switch button instead.

## Install

1. Download the APK from [Releases](https://github.com/Odda2632/TorchIsland/releases) and install it.
2. Enable the module in LSPosed. The scope is fixed to `com.android.systemui` (System UI).
3. Restart System UI or reboot:

   ```sh
   adb shell killall com.android.systemui
   ```

Once the module is active, reinstalling it hot reloads into the running System UI, so later updates don't need a restart.

## Build

You need JDK 17+ and an Android SDK with platform 37.

```sh
./gradlew :app:assembleRelease
# app/build/outputs/apk/release/app-release.apk
```

Release builds are minified. They're signed with the keystore given by `TORCHISLAND_KEYSTORE_PATH`, `TORCHISLAND_KEYSTORE_PASSWORD`, `TORCHISLAND_KEY_ALIAS` and `TORCHISLAND_KEY_PASSWORD` when those are set, and with the debug key otherwise. To override the version:

```sh
./gradlew :app:assembleRelease -PtorchIslandVersionCode=2 -PtorchIslandVersionName=0.2.0
```

### GitHub Actions release

`.github/workflows/release.yml` builds and publishes a GitHub Release when a `v*` tag is pushed or `workflow_dispatch` is run with a version. Fixed signing uses these repository secrets:

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

The workflow also verifies that the APK certificate SHA-256 is the fixed fingerprint `4cf73650ce27deb5f8c818e390ddf92793eb471d2be2a95a47a35c202a752d16`.

## How it works

The Super Island and the flashlight UI live in `MIUISystemUIPlugin.apk` (`miui.systemui.plugin`), which System UI loads into its own process through a separate class loader. The module:

1. Hooks `DynamicIslandPluginController#onPluginLoaded` in System UI to get the plugin class loader and `Context`.
2. Swaps the flashlight island's expanded and fake views for its own host views (`ui/TorchIslandHost.kt`). When the island expands, the host view creates the stock `MiFlashlightLayout` through `MiFlashlightManager`.
3. Resizes and recenters the expanded island, lets vertical drags through to the seekbar, and blocks the side effects the full-screen page normally has: disabling the status bar, the "flashlight page showing" flag, and posting notifications as the wrong UID.
4. Rewrites `miui.island.firstFloat` to `true` on the flashlight focus notification so the island expands as soon as it's posted.

Hooks only act on the flashlight island. Other islands keep their stock behavior. If a target can't be resolved, the plugin hooks are skipped and System UI keeps its stock behavior.

Logs use the tag `TorchIsland` in the LSPosed log.

A fuller write-up of the reverse-engineering results (class/member map, island lifecycle, shared state, the stock behaviour each hook works around and what is still unverified) lives in [`docs/hyperos-island-notes.md`](docs/hyperos-island-notes.md).

## Limitations

- Hook targets are resolved by class and method name. A HyperOS update that renames or reshapes them will break the module until the resolver is updated.
- On the emulator, the torch's maximum strength is forced to 100 so the slider can be tested.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).

The original HyperTorchIsland reverse engineering and implementation are by leset0ng, under the Apache License 2.0.

This project isn't affiliated with or endorsed by Xiaomi. HyperOS and MIUI are trademarks of Xiaomi.
