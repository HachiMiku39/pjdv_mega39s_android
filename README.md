# PJDV M39 · Android

[English](README.en.md) · [下载 Android 预览版](https://github.com/HachiMiku39/pjdv_mega39s_android/releases/tag/v0.1.0-preview9) · [Gemini 开发交接](GEMINI_HANDOFF.md)

PJDV M39 是《初音未来 Project DIVA MEGA39’s》的独立 Android 应用。应用将 Eden v0.2.1 的模拟核心、Maxwell 着色器翻译和 Vulkan 渲染器编入 ARM64 APK。PJDV 提供 Android 启动器、Surface、输入和私有数据目录。支持 Android 9（API 28）及以上，界面提供中文、日文和英文。[固定版本的核心源码](https://github.com/eden-emulator/mirror/tree/58c1e20ee58efa3900ba616207d460886214480b)

## Android 0.1.0-preview9

720p 档保留手持模式的场景渲染。显示区域大于 1280×720 时，Vulkan 用双三次插值将最终游戏帧放大到适合显示区域的 16:9 尺寸，上限为 1920×1080。Fold7 外屏横屏可按 1920×1080 显示游戏。1080p 档继续使用主机模式 1×，可用于比较人物和舞台的细节。

展开、折叠或调整窗口时，游戏会根据显示区域更新输出尺寸。游戏触点按实际画面位置换算，虚拟按键继续按自己的布局响应。

Fold7 外屏实测与采样方法见[《ゴーストルール》测试记录](docs/FOLD7-PREVIEW9.md)。

## Android 0.1.0-preview8

- 1080p 档使用主机模式的 1× 渲染配置。720p 和原分辨率继续可选 30 或 60 FPS，1080p／60 作为实验档。
- 已验证布局的日版 1.0.9 支持初始开放曲目难度、服装和饰品，首次游玩可跳过教程。更新已有进度时会先保存一份 `sys.dat.unlock-backup-v1`，保留成绩。
- Mod 中心内可浏览 GameBanana、查看下载队列并安装兼容 ZIP，也可启停、校验、删除包或切换纯净模式。[Mega Mix+ 模组目录](https://gamebanana.com/games/16522)
- 启动页和游戏内「⋯」提供虚拟手柄触觉反馈开关。新版使用 Material 3 布局，支持折叠屏双栏与悬停。
- 首次启动默认英语，设置可选英语、简体中文、繁体中文或日语。游戏跟随受支持的语言，日版游戏在英语设置下使用日语。

## 如何测试

1. 在「游戏文件」依次选取已有的日版游戏 XCI 和 `prod.keys`。PJDV 通过 Android 文件选择器原位读取 XCI，密钥单独保存到应用私有目录。文件提供方只授予临时权限时，下次打开需重新选取 XCI。
2. 在「游戏文件」中选择原分辨率、1280×720 或 1920×1080，再选 30 或 60 FPS。1080p／60 为试验档。原分辨率沿用游戏给各首歌设置的手持模式画质。帧率档设置显示目标，游戏和音频保持正常速度。
3. 打开「Mod 管理」，选择本地 ZIP 或已解压的包目录。应用分析资源结构，兼容包导入后自动启用，下次启动游戏时生效。多个包可以同时开启。两个包替换同一资源时，原组合继续使用，新包保留为停用。需要转换的 PC 模型／歌曲包和依赖 Windows 插件的包会分别提示。
4. 「实验功能」提供本次启动的 AutoPlay 和限定歌词、曲名、服装名的字体选项。AutoPlay 仅匹配已验证的日版 1.0.9，使用独立测试存档。Google Sans 默认开启，汉字使用 Noto Sans CJK 补字；首次进入游戏时会从当前游戏和 Mod 数据生成歌词、曲名及服装名的字形。可随时在启动前关闭，或手动导入与当前语言和资源匹配的字体 ZIP。未验证的图集版本沿用游戏字体。
5. 需要调整按键时，打开「编辑手柄布局」。可逐个拖动 16 个按键和两个模拟摇杆，单独调节至 50%–200%，点击「保存」后进入游戏。
6. 点击「开始游戏」。游戏右上角的「⋯」可分别开关虚拟手柄和 FPS／CPU／内存浮窗。启动页另有手动检查 Eden 核心版本的入口，实际核心升级随新版 PJDV APK 一起安装。离线可使用已内置的核心。

小米 15 Ultra 的 preview6 实测中，《ゴーストルール》EXTREME 在手持 1×、720p 输出的 AutoPlay 整曲测试中取得 715 COOL、715 连击和 PERFECT。约 210 秒的屏幕呈现窗口平均为 59.87 FPS，出现两次超过 50 ms 的长帧。《Electric Angel (Arrange Cover)》已实际进入演奏。简中 Google Sans 字形覆盖了这份 Mod 的曲名和歌词，原包提供日文与英文文本。旧版启动探针的记录见[游戏内容测试](docs/GAME-CONTENT.md)。

## 安装

下载或复制 `PJDV-M39-Android-0.1.0-preview9-arm64-debug.apk` 到设备后打开安装。使用 ADB 时，解锁手机、开启 USB 调试并允许这台电脑，然后执行以下命令。安装包采用开发测试签名。

```sh
adb -d install -r PJDV-M39-Android-0.1.0-preview9-arm64-debug.apk
adb -d shell am start -n org.pjdv.android/.MainActivity
```

## 从源码构建

使用 JDK 17 或 21、Android SDK Platform 35、Build Tools 35.0.0、NDK 28.2.13676358 和 CMake 3.22.1。把 `ANDROID_HOME` 设为本机 SDK 路径。首次构建先准备固定版本的 ARM64 执行库和 LZ4。将 `PJDV_DEP_WORK` 指向外置盘上不含空格的专用构建目录。

```sh
export PJDV_GUEST_DEPS="$PJDV_DEP_WORK/guest-unicorn"
python3 tools/guest-bootstrap/prepare.py --sdk "$ANDROID_HOME" --work "$PJDV_DEP_WORK" --out "$PJDV_GUEST_DEPS"
git clone --branch v0.2.1 --depth 1 https://github.com/eden-emulator/mirror.git "$PJDV_DEP_WORK/eden-src"
# 主机需安装 glslangValidator，或通过 GLSLANGVALIDATOR 指定其路径。
sh tools/build_eden_core.sh "$PJDV_DEP_WORK/eden-src" "$PJDV_DEP_WORK/eden-build"
./gradlew :app:assembleDebug :app:lintDebug
python3 tools/verify-apk.py app/build/outputs/apk/debug/app-debug.apk
```

`app/src/main/cpp` 下的 GLSL 由 NDK 的 glslc 编译为 SPIR-V。APK 仅含 arm64-v8a 原生库。打包检查同时验证签名、ELF 加载段和 APK 内原生库的 16 KB 对齐。[Android 原生库页大小说明](https://developer.android.com/guide/practices/page-sizes)

## 复测真机

用下面的命令从普通启动界面依次检查触点坐标、旋转、进入后台、返回和手动继续。解锁测试设备并将其保持在前台。运行脚本需要 Python 3 和已授权的单台 USB 真机。可省略 `--layer` 测试正常的发行行为；指定时使用与设备 ABI 匹配的 Khronos 官方验证层。日志与截图写入指定目录。脚本结束时恢复旋转与调试层设置。[Android 调试层说明](https://developer.android.com/ndk/guides/graphics/validation-layer)

```sh
python3 tools/smoke-usb.py --apk app/build/outputs/apk/debug/app-debug.apk \
  --layer /path/to/libVkLayer_khronos_validation.so --out /path/to/test-results
```
