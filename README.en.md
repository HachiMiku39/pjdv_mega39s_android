# PJDV M39 for Android

[中文](README.md) · [Download preview7](https://github.com/HachiMiku39/pjdv_mega39s_android/releases/tag/v0.1.0-preview7) · [Developer handoff](GEMINI_HANDOFF.md)

PJDV M39 runs the Japanese Switch edition of Hatsune Miku: Project DIVA MEGA39’s on ARM64 Android devices with Vulkan. The APK includes a pinned Eden core with PJDV’s launcher, input handling and game-specific settings. The minimum Android version is 9 (API 28).

## Install and play

1. Install the ARM64 preview APK. It uses an Android debug certificate. For an existing installation with the same signer, install over it to retain app data.
2. In the launcher, open the game files screen and select your own Japanese MEGA39’s XCI and `prod.keys` through the Android file picker. Keep the XCI available at its selected location.
3. Choose native resolution, 720p or 1080p, and a 30 or 60 FPS target. 1080p/60 is experimental. Open the controller editor to move and resize individual controls. During play, the on-screen menu toggles the controller and performance overlay independently.
4. The Mod manager accepts compatible ZIP files and unpacked folders. It detects conflicts and reports packages that require PC-to-Switch conversion. AutoPlay for the verified Japanese 1.0.9 build uses an isolated save. Google Sans with Noto CJK fallback can supply glyphs for lyrics, song titles and costume names.

## Validation and development

On a Xiaomi 15 Ultra, preview6 completed Ghost Rule EXTREME with 715 COOLs and a PERFECT result. Screen presentation averaged 59.87 FPS across roughly 210 seconds at handheld 1× with 720p output. Preview7 passed six-mode settings and persistence checks on the foldable emulator and the native configuration checks on the Xiaomi. Full-song performance by mode remains to be measured. [Validation and build handoff](GEMINI_HANDOFF.md)

Use JDK 17 or 21, SDK Platform 35, Build Tools 35.0.0, NDK 28.2.13676358 and CMake 3.22.1. Set `ANDROID_HOME` and point `PJDV_DEP_WORK` at a dedicated path without spaces. Follow the commands in the [source build section](README.md#从源码构建). The native build checks the Eden revision and stages the ARM64 library before Gradle assembles the APK. The Eden, Unicorn, LZ4 and font notices are available in the [source tree](app/src/main/assets/licenses).
