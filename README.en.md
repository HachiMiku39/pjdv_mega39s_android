# PJDV M39 for Android

[中文](README.md) · [Android downloads](https://github.com/HachiMiku39/pjdv_mega39s_android/releases) · [Benchmark guide (Chinese)](docs/ANDROID-BENCHMARK.md) · [Developer handoff](GEMINI_HANDOFF.md) · [Visual style test notes (Chinese)](docs/ANDROID-VISUAL-STYLES.md)

PJDV M39 runs the Japanese Switch edition of Hatsune Miku: Project DIVA MEGA39’s. The standalone APK includes the [Eden v0.2.1 core](https://github.com/eden-emulator/mirror/tree/58c1e20ee58efa3900ba616207d460886214480b), a Maxwell shader translator and a Vulkan renderer.

## Device requirements

- **The recommended minimum is a Snapdragon 8 Gen 2 or equivalent.** You can try slower devices. The app does not block startup based on chipset.
- Android 9 (API 28) or later, ARM64 and Vulkan.
- **Huawei devices require 卓易通.** We have not tested on Huawei devices and cannot guarantee that the app will install or run.

## Android 0.1.0-preview16

- Combine compatible model, song and text resources across Mods. If a conflict occurs, the first pack stays active. Choose either Electric Angel or its Simplified Chinese variant.
- Local import can now convert selected PC movie song packs experimentally. It looks for a song database and VP9 video and needs imported base resources and device codec support. Windows plugins remain unsupported.
- The installation window shows the current step, progress and errors. Back up saves before upgrading and check your active selection afterwards.
- Android code on a Mac tested 91 pairs from 14 real samples in both orders. 87 pairs passed mount checks and 4 reported conflicts with the previous selection preserved. Android device transcoding, gameplay and score writes were not tested in this run.

## Android 0.1.0-preview15

- Compatible song mods can use IDs above 999. Libraries with more than 300 songs store additional best scores, combos and completion rates separately.
- Saves follow the enabled packs, song data and charts. Changing selection order keeps the same profile. If scores seem to be missing, restore the same pack names, versions and difficulty. Back up your saves and packs before updating.
- Song selection now displays completion rates below 1% correctly. For example, 0.24% could appear as 4.00%. AutoPlay still leaves regular scores untouched.
- Local tests covered 410 synthetic song entries and APK validation. Full-song save testing on Android hardware is pending. The Apple converter repairs PV 1380 during conversion. Android needs a compatible pack with the corrected chart.

## Android 0.1.0-preview14

- Choose MEGA39’s, Future Tone or Future Tone HD in the launcher. You can also select the next style from the in-game ⋯ menu. Return to the launcher and start the game again to apply it.
- Future Tone changes character shading. HD adds stage textures for Ghost Rule only. Select your own PC copy of stgpv266.farc. An enabled mod for the same stage takes priority.
- Cancelling an import, selecting an invalid file or encountering a read error preserves the previous style and stage. The separate benchmark keeps the original style.
- Future Tone and HD lift shadows on supported skin materials. The experimental high-refresh mode skips incomplete extra frames and checks for missing UI. If you notice flicker or stutter, turn off 120 Hz notes and UI in the launcher.
- Updated the handling of offline ranking error 0056-2306 to prevent the results screen from stalling. Choose “Do not upload” after an AutoPlay test.

## Android 0.1.0-preview13

- The Mod Center now opens the Mega Mix+ mod list on GameBanana.
- Install ZIP or single-volume RAR4 and RAR5 packs from the file picker or built-in browser. The app streams extraction and checks compatibility without an external unpacker.
- Encrypted, split, damaged or linked RAR archives are rejected. The app distinguishes PC packs that need conversion from those that require Windows plugins.

## Android 0.1.0-preview12

- Select 60 FPS to reveal the experimental 120 Hz notes and UI switch in display settings. It defaults to off and supports Japanese game version 1.0.9 only. Moving notes can be redrawn between main frames. The 3D scene still targets 60 FPS. Audio, chart timing and judgement stay unchanged.
- Switching to 30 FPS disables extra note frames. The performance overlay separates main frames from extra note frames. High-refresh runs use a separate benchmark profile. Actual presentation may fall below 120 FPS. Turn the switch off if you see stutter or incorrect notes.
- At launch, PJDV checks GitHub for updates. Read the Chinese or English notes, download the APK for your edition or tap “Later”. Offline play remains available.

## Android 0.1.0-preview11 (local preview)

PJDV M39 checks GitHub for updates in the background each time you open the app. You can still start the game offline.

- When an update is available, the dialog shows the release notes from that version’s README. Switch between English and Chinese at any time.
- Tap “Download APK” to open the GitHub download for your installed edition. The standard and sidecar editions update separately. You decide when to install.
- Tap “Later” to keep playing. You can also select “Check for updates” on the Device tab.

## Android 0.1.0-preview10

**Benchmarking is built into PJDV M39.** Install one APK to get resolution and frame rate recommendations on your device. Android now uses the same icon artwork as iOS and macOS.

1. After importing your game, tap **Ghost Rule · Benchmark** below the play button. Choose 720p or 1080p. Both runs target 60 FPS with isolated AutoPlay and mods disabled.
2. Select Ghost Rule, EXTREME rhythm gameplay and the default Miku outfit in the game menu. At the last confirmation screen, select **⋯ → Arm benchmark**, confirm and press A. Stay in the foreground for the sampling window from 24 to 214 seconds.
3. Open the results from **⋯** for a recommendation, presented FPS, slowest five seconds, P95/P99 intervals, long frames, battery temperature and memory. The launcher keeps the latest recommendation for each Fold7 display. Settings change only when you choose **Apply recommendation**.

A stable run recommends the tested profile. Lower settings are suggestions to try. If reliable timestamps are unavailable, keep the current settings and optionally cross-check with the [read-only ADB tool](tools/benchmark). Matched runs on the Xiaomi 15 Ultra, Fold7 and Redmi Pad Mini are pending. Demo charts use synthetic data.

## Android 0.1.0-preview9

The 720p setting keeps the handheld scene profile. On viewports larger than 1280×720, Vulkan uses bicubic filtering to scale the final game frame to the visible 16:9 area, up to 1920×1080. The Fold7 cover screen can display this at 1920×1080 in landscape. Select the 1080p docked 1× profile to compare character and stage detail.

Presentation size adapts to folding and window resizing. Touch Play coordinates follow the game viewport, while virtual buttons use their own layout.

See the [Ghost Rule cover-screen measurements](docs/FOLD7-PREVIEW9.md) for results on the Galaxy Z Fold7.

## Android 0.1.0-preview8

- The 1080p option uses the docked 1× rendering configuration. Native and 720p modes offer 30 or 60 FPS targets. 1080p/60 remains experimental.
- With the supported Japanese 1.0.9 save layout, fresh profiles unlock song difficulties, outfits and accessories and skip the introductory tutorial. Existing profiles keep scores and receive a one-time `sys.dat.unlock-backup-v1` backup before changes.
- Browse GameBanana in the Mod Center, track downloads and install compatible ZIP or RAR archives. You can enable, disable, verify or remove packs, or start with mods disabled. [Mega Mix+ mod directory](https://gamebanana.com/mods/games/16522)
- Switch virtual controller vibration on or off in the launcher or in-game menu. The Material 3 launcher supports two-pane foldable layouts and tabletop mode.
- The launcher starts in English. Choose English, Simplified Chinese, Traditional Chinese or Japanese in settings. The Japanese game uses Japanese when English is selected.

## Install and play

1. For a fresh install, use `PJDV-M39-Android-0.1.0-preview16-integrated.apk`. If you use preview10 or preview9-bench1, download this first upgrade manually and match your current package ID. For preview11 through preview15, use the APK matching your installed edition. If you have the original public preview9, keep it and its saves because the signing certificate changed. Install `PJDV-M39-Android-0.1.0-preview16-sidecar.apk` alongside it and select your game files in PJDV M39 Bench. Both APKs have identical features and exclude game images and keys.
2. In the launcher, open the game files screen and select your own Japanese MEGA39’s XCI and `prod.keys` through the Android file picker. Keep the XCI available at its selected location.
3. Choose native resolution, 720p or 1080p, and a 30 or 60 FPS target. 1080p/60 is experimental. Open the controller editor to move and resize individual controls. During play, the on-screen menu toggles the controller and performance overlay independently.
4. The Mod manager accepts ZIP, single-volume RAR4/RAR5 and extracted folders. Encrypted, split or linked RAR archives are unsupported. Compatible shared tables are merged. Conflicts leave the previous selection active. To try PC movie conversion, import the base game first and select a local archive or folder with game.romfs already available on the device. See the [pair checks](docs/MOD-PAIRS-preview16.md). AutoPlay for the verified Japanese 1.0.9 build uses an isolated save. Google Sans with Noto CJK fallback can supply glyphs for lyrics, song titles and costume names.

## Validation and development

On a Xiaomi 15 Ultra, preview6 completed Ghost Rule EXTREME with 715 COOLs and a PERFECT result. Screen presentation averaged 59.87 FPS across roughly 210 seconds at handheld 1× with 720p output. Preview7 passed six-mode settings and persistence checks on the foldable emulator and the native configuration checks on the Xiaomi. [Validation and build handoff](GEMINI_HANDOFF.md)

Use JDK 17 or 21, SDK Platform 35, Build Tools 35.0.0, NDK 28.2.13676358 and CMake 3.22.1. Set `ANDROID_HOME` and point `PJDV_DEP_WORK` at a dedicated path without spaces. Follow the commands in the [source build section](README.md#从源码构建). Add `-PbenchSidecar=true` to the Gradle command for a side-by-side build. The native build checks the Eden revision and stages the ARM64 library before Gradle assembles the APK. The Eden, Unicorn, LZ4 and font notices are available in the [source tree](app/src/main/assets/licenses).
