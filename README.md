# PJDV M39 · Android

[English](README.en.md) · [下载 Android 预览版](https://github.com/HachiMiku39/pjdv_mega39s_android/releases) · [性能测试指南](docs/ANDROID-BENCHMARK.md) · [开发交接](GEMINI_HANDOFF.md) · [画风切换与测试说明](docs/ANDROID-VISUAL-STYLES.md)

PJDV M39 是《初音未来 Project DIVA MEGA39’s》的独立 Android 应用。APK 内置 [Eden v0.2.1 核心](https://github.com/eden-emulator/mirror/tree/58c1e20ee58efa3900ba616207d460886214480b)、Maxwell 着色器翻译和 Vulkan 渲染器。界面提供中文、日文和英文。

## 设备要求

- **建议最低配置为骁龙 8 Gen 2（Snapdragon 8 Gen 2）或同等性能的芯片。** 较低配置也可以尝试，应用不会按芯片型号限制启动。
- Android 9（API 28）或更高版本、ARM64 和 Vulkan。
- **华为设备需要使用卓易通。** 我们尚未在华为设备上测试，无法保证安装成功或游戏能正常运行。

## Android 0.1.0-preview16

- 多个 Mod 可合并兼容的模型、歌曲和文字资源。冲突时保留先启用的包。Electric Angel 与其简体中文变体只选一个。
- 在本地导入入口新增部分 PC 视频曲包的实验性转换，支持识别带曲目表和 VP9 视频的包。需要已导入的本体资源和设备编解码支持。依赖 Windows 插件的包仍不支持。
- 新的安装窗口显示当前处理步骤、进度和错误。建议更新前备份存档，更新后先核对已启用的组合。
- Mac 上用 Android 代码对 14 份实包做了 91 对双向测试。87 对通过挂载校验，4 对检测到冲突并保留原选择。本轮未做 Android 真机转码、演奏或成绩写入测试。

## Android 0.1.0-preview15

- 已适配的 Mod 曲包支持 1000 以上的曲号。曲库超过 300 首时，额外的最高分、连击和达成率会单独保存。
- 按启用的包、曲目数据和谱面区分存档。改变勾选顺序不会换档。若换包后看不到原成绩，请恢复相同的包名、曲包版本及难度。升级前请备份原存档和曲包。
- 修正选曲页低于 1% 时的达成率显示，例如 0.24% 曾被显示为 4.00%。AutoPlay 测试成绩仍不会写入普通档。
- 本版通过 410 条模拟曲目记录的本地测试和 APK 校验。尚未在 Android 真机完成整曲存档复测。Apple 版的 PV 1380 修正发生在曲包转换阶段，Android 需使用已修正的兼容包。

## Android 0.1.0-preview14

- 在启动页选择 MEGA39’s、Future Tone 或 Future Tone HD。游戏中也可以从右上角「⋯」预选下一档，返回启动页再开始游戏即可生效。
- Future Tone 改变角色材质和光照。HD 目前仅为《ゴーストルール》增加高清舞台，需自行选择 PC 版 stgpv266.farc。已启用的同名舞台 Mod 优先。
- 取消导入、校验失败或文件读取出错时保留之前的画风和舞台。独立跑分模式仍使用原版画风。
- Future Tone 和 HD 调亮了部分角色的皮肤暗部。实验性高刷会跳过未完成或界面异常的额外帧。如果仍有闪烁或卡顿，可在启动页关闭「音符与 UI 120 Hz（实验）」。
- 修正排行服务离线时错误提示 0056-2306 可能卡住结算的问题。使用 AutoPlay 测试时请在排行提示选择「不上传」。

## Android 0.1.0-preview13

- 修复 GameBanana 入口。点「Mod 中心 → 浏览 GameBanana」即可进入 Mega Mix+ 模组列表。
- 本地选包和内置浏览器下载均支持 ZIP、单卷 RAR4 和 RAR5。安装时分块解压并检查兼容性，无需外部解压工具。
- 加密、分卷、损坏或含文件链接的 RAR 会被拒绝。需要转换的 PC 资源包和依赖 Windows 插件的包会分别提示。

## Android 0.1.0-preview12

- 选择 60 FPS 后，可在显示设置中开启「音符与 UI 120 Hz（实验）」。此功能默认关闭，仅适用于日版 1.0.9。它在两帧之间为移动音符补绘画面，3D 场景仍以 60 FPS 为目标，音频、谱面计时和判定规则保持不变。
- 切到 30 FPS 后自动停用高刷合成。性能面板区分主帧和额外音符帧，跑分单独记录高刷测试。高刷屏不保证实际呈现 120 FPS，遇到卡顿或音符异常时可关闭该选项。
- 启动时自动检查 GitHub 更新。可查看中英文更新说明、下载当前版本对应的 APK，或选「稍后再说」。离线时也能启动。

## Android 0.1.0-preview11（本地测试版）

每次打开 PJDV M39，应用都会在后台检查 GitHub 上是否有新版本。网络不可用时仍可照常启动游戏。

- 有更新时，弹窗会显示该版本 README 中的更新内容，可切换中文和英文。
- 点「下载 APK」会打开当前安装版本对应的 GitHub 下载链接。普通版和并排版分别更新，安装由你确认。
- 点「稍后再说」即可继续使用当前版本。随时可以在「设备」页点「检查更新」。

## Android 0.1.0-preview10

**跑分已集成到 PJDV M39。** 只需安装一个 APK，手机上就能查看建议分辨率与帧率。桌面与启动页使用和 iOS、macOS 相同的图标原图。

1. 导入游戏后，在「开始游戏」下方点 **《ゴーストルール》性能测试**，选 720p 或 1080p。两档都以 60 FPS 为目标，使用独立临时 AutoPlay 存档，关闭 Mod。
2. 从游戏菜单选《ゴーストルール》、EXTREME 演奏和默认初音。在最后的开始确认页点「⋯ → 准备采集」，确认后按 A。保持前台，采样第 24 至 214 秒。
3. 在「⋯ → 查看采集结果」查看建议、平均呈现 FPS、最慢 5 秒、P95/P99、长帧、电池温度和内存。返回启动页也可查看最近一次建议。Fold7 内外屏分别记录。只有点 **应用建议** 才会更改画质设置。

达到稳定性目标时保留实测档位。降档建议需要另行验证。缺少可靠呈现时间戳时保留原设置，可用[只读 ADB 工具](tools/benchmark)交叉检查。小米 15 Ultra、Fold7 和 Redmi Pad Mini 的同条件实机对比仍待完成。示例图均为合成数据。

## Android 0.1.0-preview9

720p 档保留手持模式的场景渲染。显示区域大于 1280×720 时，Vulkan 用双三次插值将最终游戏帧放大到适合显示区域的 16:9 尺寸，上限为 1920×1080。Fold7 外屏横屏可按 1920×1080 显示游戏。1080p 档继续使用主机模式 1×，可用于比较人物和舞台的细节。

展开、折叠或调整窗口时，游戏会根据显示区域更新输出尺寸。游戏触点按实际画面位置换算，虚拟按键继续按自己的布局响应。

Fold7 外屏实测与采样方法见[《ゴーストルール》测试记录](docs/FOLD7-PREVIEW9.md)。

## Android 0.1.0-preview8

- 1080p 档使用主机模式的 1× 渲染配置。720p 和原分辨率继续可选 30 或 60 FPS，1080p／60 作为实验档。
- 已验证布局的日版 1.0.9 支持初始开放曲目难度、服装和饰品，首次游玩可跳过教程。更新已有进度时会先保存一份 `sys.dat.unlock-backup-v1`，保留成绩。
- Mod 中心内可浏览 GameBanana、查看下载队列并安装兼容的 ZIP 或 RAR，也可启停、校验、删除包或切换纯净模式。[Mega Mix+ 模组目录](https://gamebanana.com/mods/games/16522)
- 启动页和游戏内「⋯」提供虚拟手柄触觉反馈开关。新版使用 Material 3 布局，支持折叠屏双栏与悬停。
- 首次启动默认英语，设置可选英语、简体中文、繁体中文或日语。游戏跟随受支持的语言，日版游戏在英语设置下使用日语。

## 如何测试

1. 在「游戏文件」依次选取已有的日版游戏 XCI 和 `prod.keys`。PJDV 通过 Android 文件选择器原位读取 XCI，密钥单独保存到应用私有目录。文件提供方只授予临时权限时，下次打开需重新选取 XCI。
2. 在「游戏文件」中选择原分辨率、1280×720 或 1920×1080，再选 30 或 60 FPS。1080p／60 为试验档。原分辨率沿用游戏给各首歌设置的手持模式画质。帧率档设置显示目标，游戏和音频保持正常速度。
3. 打开「Mod 管理」，选择本地 ZIP、单卷 RAR4／RAR5 或已解压的包目录。不支持加密包、分卷包或含文件链接的 RAR。应用分析资源结构，兼容包导入后自动启用，下次启动游戏时生效。多个包可以同时开启。部分共用表可以合并，遇到无法合并的冲突时保留原组合。要尝试转换 PC 视频曲包，请先导入本体，确认本机已有 game.romfs，再从本地选取压缩包或目录。参见[双包测试表](docs/MOD-PAIRS-preview16.md)。
4. 「实验功能」提供本次启动的 AutoPlay 和限定歌词、曲名、服装名的字体选项。AutoPlay 仅匹配已验证的日版 1.0.9，使用独立测试存档。Google Sans 默认开启，汉字使用 Noto Sans CJK 补字；首次进入游戏时会从当前游戏和 Mod 数据生成歌词、曲名及服装名的字形。可随时在启动前关闭，或手动导入与当前语言和资源匹配的字体 ZIP。未验证的图集版本沿用游戏字体。
5. 需要调整按键时，打开「编辑手柄布局」。可逐个拖动 16 个按键和两个模拟摇杆，单独调节至 50%–200%，点击「保存」后进入游戏。
6. 点击「开始游戏」。游戏右上角的「⋯」可分别开关虚拟手柄和 FPS／CPU／内存浮窗。启动页另有手动检查 Eden 核心版本的入口，实际核心升级随新版 PJDV APK 一起安装。离线可使用已内置的核心。

小米 15 Ultra 的 preview6 实测中，《ゴーストルール》EXTREME 在手持 1×、720p 输出的 AutoPlay 整曲测试中取得 715 COOL、715 连击和 PERFECT。约 210 秒的屏幕呈现窗口平均为 59.87 FPS，出现两次超过 50 ms 的长帧。《Electric Angel (Arrange Cover)》已实际进入演奏。简中 Google Sans 字形覆盖了这份 Mod 的曲名和歌词，原包提供日文与英文文本。旧版启动探针的记录见[游戏内容测试](docs/GAME-CONTENT.md)。

## 安装

1. 全新安装选 `PJDV-M39-Android-0.1.0-preview16-integrated.apk`。从 preview10 或 preview9-bench1 首次升级需要手动下载并安装。已装 preview11 至 preview15 时，选和当前包名一致的版本覆盖安装。更早的公开 preview9 与本版签名不同，请保留旧应用及存档，选择 `PJDV-M39-Android-0.1.0-preview16-sidecar.apk` 并排安装，在 PJDV M39 Bench 中重新选择游戏文件。两版功能相同，均不含 XCI 或密钥。
2. 在 Android 文件管理器中打开 APK 安装。以下 ADB 命令仅适用于集成版。请连接一台已授权的设备，在下载目录执行。跑分采集脚本不会代为安装应用。

```sh
adb -d install -r PJDV-M39-Android-0.1.0-preview16-integrated.apk
adb -d shell am start -n org.pjdv.android/org.pjdv.android.MainActivity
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

如需并排安装版，请在 Gradle 命令中加上 `-PbenchSidecar=true`。

## 开发者界面冒烟测试（会临时修改设备设置）

日常性能测试请使用[只读采集流程](docs/ANDROID-BENCHMARK.md)。

用下面的命令从普通启动界面依次检查触点坐标、旋转、进入后台、返回和手动继续。解锁测试设备并将其保持在前台。运行脚本需要 Python 3 和已授权的单台 USB 真机。可省略 `--layer` 测试正常的发行行为；指定时使用与设备 ABI 匹配的 Khronos 官方验证层。日志与截图写入指定目录。脚本结束时恢复旋转与调试层设置。[Android 调试层说明](https://developer.android.com/ndk/guides/graphics/validation-layer)

```sh
python3 tools/smoke-usb.py --apk app/build/outputs/apk/debug/app-debug.apk \
  --layer /path/to/libVkLayer_khronos_validation.so --out /path/to/test-results
```
