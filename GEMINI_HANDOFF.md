# PJDV M39 Android 开发交接

**本地源码为 `v0.1.0-preview13`，versionCode 13。** [早期设计建议 · 实际帧率、Vulkan 超分与 120 Hz 音符实验](docs/GEMINI-ANDROID-120HZ.md)

Mod 中心使用 GameBanana 的 Mega Mix+ 模组列表。Android 的本地选择和网页下载共用 ZIP 与单卷 RAR4／RAR5 安装流程。见 [RAR 回归测试](tests/mod-archives/README.md)。

上一版已加入日版 1.0.9 的音符高刷实验。仅 60 FPS 档可用。请按[跑分说明](docs/ANDROID-BENCHMARK.md)分别采集普通和高刷演奏，记录主帧及额外帧，补充真机结果。

集成版包名为 `org.pjdv.android`，并排版为 `org.pjdv.android.bench`。公开 preview9 的签名与本版不同，已有用户应安装并排版。preview9-bench1 用户可升级对应包名。 Android 使用随 APK 一起编译的 Eden 核心与 Vulkan 后端。Apple 版可供比较玩法、输入和界面行为。[Android Release](https://github.com/HachiMiku39/pjdv_mega39s_android/releases) · [Apple 版](https://github.com/HachiMiku39/pjdv_mega39s_ios)

preview10 启动页集成[性能测试](docs/ANDROID-BENCHMARK.md)保持 1920×1080 呈现缓冲区，支持 720p 和 1080p 两种渲染配置。启动页显示最近一轮的建议档位，Fold7 内外屏独立记录，用户主动应用后才更新设置。骁龙 8 Gen 2 或同等芯片仅为建议最低配置。华为设备需要使用卓易通，未经测试，不保证运行。

preview9 的 720p 按游戏视口选取呈现缓冲区。保留场景档位、Vulkan 输出尺寸、屏幕呈现帧率三个独立指标。[Fold7 外屏实测](docs/FOLD7-PREVIEW9.md)

## 从源码接手

1. 检出发布标签，按 [README 的构建命令](README.md#从源码构建)准备 SDK、Unicorn、LZ4 和 Eden。Eden 源码使用独立工作目录，`tools/build_eden_core.sh` 会在那里应用仓库内的适配代码。Gradle 需要预先生成的 ARM64 核心。
2. 运行 `./gradlew :app:assembleDebug :app:lintDebug`，再对实际输出运行 `python3 tools/verify-apk.py app/build/outputs/apk/debug/app-debug.apk --sdk "$ANDROID_HOME"`。它检查签名、ARM64 库、16 KB 对齐和包内容。Release 的 SHA-256 用于核对下载物。自行编译的 APK 会使用本机签名。
3. 在有 Vulkan 的 ARM64 设备上安装，选择本地 XCI 和密钥，从启动页进入游戏。固定基线为日版 Title ID `0100F3100DA46000`、1.0.9。首次安装只需要 APK 和用户自己的游戏文件。原版存档与 AutoPlay 测试存档分别验证。

## 从哪里改

| 功能 | 源码入口 |
| --- | --- |
| 游戏进程、渲染 Surface 和生命周期 | [EdenGameActivity.kt](app/src/main/java/org/pjdv/android/EdenGameActivity.kt) |
| 核心版本、构建与补丁 | [build_eden_core.sh](tools/build_eden_core.sh) 和 [Eden 适配](tools/eden) |
| 分辨率、场景配置和呈现节奏 | [GameRenderMode.kt](app/src/main/java/org/pjdv/android/GameRenderMode.kt) 和 [prepare_display.py](tools/eden/prepare_display.py) |
| 已适配 Mod 的判断、导入与冲突 | [GameModAnalysis.java](app/src/main/java/org/pjdv/android/GameModAnalysis.java) 和 [GameModStore.java](app/src/main/java/org/pjdv/android/GameModStore.java) |
| AutoPlay 和字体 | [M39AutoPlayLaunch.java](app/src/main/java/org/pjdv/android/M39AutoPlayLaunch.java) 和 [EdenEffectiveFonts.java](app/src/main/java/org/pjdv/android/EdenEffectiveFonts.java) |
| 虚拟手柄布局与资源显示 | [VirtualPadEditorActivity.kt](app/src/main/java/org/pjdv/android/VirtualPadEditorActivity.kt) 和 [GamePerfHud.kt](app/src/main/java/org/pjdv/android/GamePerfHud.kt) |

## 已验证的范围

| 版本和环境 | 验证结果 |
| --- | --- |
| preview10，构建与合成回归 | 两种 APK 构建通过，Lint 为 0 错误、61 项警告。18 项 Python 测试、Kotlin 档位和计时检查、C++ 计时、JNI 接口及 WebKit 合成图表通过。三机同条件实测待完成。 |
| bench1，构建与合成回归 | 两种 APK 构建通过，Lint 为 0 错误、58 项警告。通过 15 项 Python 测试、Kotlin 和 C++ 计时检查。三机真机演奏待测。 |
| preview6，小米 15 Ultra / Adreno 830 | 《ゴーストルール》EXTREME、手持 1×、720p 输出，AutoPlay 正常结算。715 COOL、715 连击、730,510 分。约 210 秒屏幕呈现平均 59.87 FPS，P99 帧间隔 24.99 ms，出现两次超过 50 ms 的长帧。 |
| preview6，同一真机 | 已适配的《Electric Angel (Arrange Cover)》进入演奏。已核对曲名与首句歌词用到的 Google Sans／Noto CJK 字形。游戏显示的文本语言取决于 Mod 自带的翻译。 |
| preview7，折叠屏模拟器 | 原分辨率、720p、1080p 的 30/60 档均可选择，重启后保留。已验证单独移动与缩放虚拟按键，以及 Electric Angel ZIP 和 Rage Winter 2020 文件夹组合启用后重启。 |
| preview7，小米 15 Ultra | 六档原生配置调用通过，非法分辨率和帧率被拒绝。此次调用未采集实际游戏帧。 |

早期版本曾用一份干净的源码副本重建应用，复用了已构建的固定版本原生依赖，`:app:assembleDebug` 和 `:app:lintDebug` 通过，lint 记录 0 个错误、43 项警告。APK 的 168 个文件中，DEX、资源和游戏核心与小米测试包逐字节一致。两个 PJDV 原生库的 ELF 差异仅为 GNU build ID。另从固定上游版本重新应用适配，7 个修改文件和 5 个新增文件均与实测核心的源码一致。

## 下一轮真机验收

在小米 15 Ultra 上先测 720p/60，再用相同歌曲与条件测试其余五档。每档冷启动后进入《ゴーストルール》EXTREME，使用独立 AutoPlay 存档，从第一拍跑到结算。记录实际呈现帧率、P95/P99 帧间隔、超过 50 ms 的长帧、设备温度变化和结算结果。30 FPS 档还需检查音画同步。分别记录游戏内部场景分辨率、Surface 输出尺寸与屏幕呈现帧率。

随后加载已适配的 Electric Angel 歌曲和 Rage Winter 模型，检查曲目、服装、歌词缺字和进歌表现。带 Windows 插件或需要转换的原始 PC 包，在 Mod 管理页应有明确提示。早期独立 Vulkan 诊断场景的测试方法见 [GRAPHICS](docs/GRAPHICS.md) 和 [VALIDATION](docs/VALIDATION.md)。
