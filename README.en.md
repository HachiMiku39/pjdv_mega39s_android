# PJDV M39 for Android

[中文](README.md) · [Download preview9](https://github.com/HachiMiku39/pjdv_mega39s_android/releases/tag/v0.1.0-preview9) · [Developer handoff](GEMINI_HANDOFF.md)

PJDV M39 runs the Japanese Switch edition of Hatsune Miku: Project DIVA MEGA39’s on ARM64 Android devices with Vulkan. The APK includes a pinned Eden core with PJDV’s launcher, input handling and game-specific settings. The minimum Android version is 9 (API 28).

## Android 0.1.0-preview9

The 720p setting keeps the handheld scene profile. On viewports larger than 1280×720, Vulkan uses bicubic filtering to scale the final game frame to the visible 16:9 area, up to 1920×1080. The Fold7 cover screen can display this at 1920×1080 in landscape. Select the 1080p docked 1× profile to compare character and stage detail.

Presentation size adapts to folding and window resizing. Touch Play coordinates follow the game viewport, while virtual buttons use their own layout.

See the [Ghost Rule cover-screen measurements](docs/FOLD7-PREVIEW9.md) for results on the Galaxy Z Fold7.

## Android 0.1.0-preview8

- The 1080p option uses the docked 1× rendering configuration. Native and 720p modes offer 30 or 60 FPS targets. 1080p/60 remains experimental.
- With the supported Japanese 1.0.9 save layout, fresh profiles unlock song difficulties, outfits and accessories and skip the introductory tutorial. Existing profiles keep scores and receive a one-time `sys.dat.unlock-backup-v1` backup before changes.
- Browse GameBanana in the Mod Center, track downloads and install compatible ZIPs. You can enable, disable, verify or remove packs, or start with mods disabled. [Mega Mix+ mod directory](https://gamebanana.com/games/16522)
- Switch virtual controller vibration on or off in the launcher or in-game menu. The Material 3 launcher supports two-pane foldable layouts and tabletop mode.
- The launcher starts in English. Choose English, Simplified Chinese, Traditional Chinese or Japanese in settings. The Japanese game uses Japanese when English is selected.

## Install and play

1. Install the ARM64 preview APK. It uses an Android debug certificate. For an existing installation with the same signer, install over it to retain app data.
2. In the launcher, open the game files screen and select your own Japanese MEGA39’s XCI and `prod.keys` through the Android file picker. Keep the XCI available at its selected location.
3. Choose native resolution, 720p or 1080p, and a 30 or 60 FPS target. 1080p/60 is experimental. Open the controller editor to move and resize individual controls. During play, the on-screen menu toggles the controller and performance overlay independently.
4. The Mod manager accepts compatible ZIP files and unpacked folders. It detects conflicts and reports packages that require PC-to-Switch conversion. AutoPlay for the verified Japanese 1.0.9 build uses an isolated save. Google Sans with Noto CJK fallback can supply glyphs for lyrics, song titles and costume names.

## Validation and development

On a Xiaomi 15 Ultra, preview6 completed Ghost Rule EXTREME with 715 COOLs and a PERFECT result. Screen presentation averaged 59.87 FPS across roughly 210 seconds at handheld 1× with 720p output. Preview7 passed six-mode settings and persistence checks on the foldable emulator and the native configuration checks on the Xiaomi. [Validation and build handoff](GEMINI_HANDOFF.md)

Use JDK 17 or 21, SDK Platform 35, Build Tools 35.0.0, NDK 28.2.13676358 and CMake 3.22.1. Set `ANDROID_HOME` and point `PJDV_DEP_WORK` at a dedicated path without spaces. Follow the commands in the [source build section](README.md#从源码构建). The native build checks the Eden revision and stages the ARM64 library before Gradle assembles the APK. The Eden, Unicorn, LZ4 and font notices are available in the [source tree](app/src/main/assets/licenses).
