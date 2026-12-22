# PJDV M39 Android · Ghost Rule 真机测试

适用于预发布版 **0.1.0-preview13（versionCode 13）**，兼容 preview10、preview11 和 preview12 的跑分数据。公开的 preview9 没有本次的计时入口。[原 Fold7 记录](https://github.com/HachiMiku39/pjdv_mega39s_android/blob/main/docs/FOLD7-PREVIEW9.md) 中的 59.93 FPS 来自 720p 演奏，59.72 FPS 来自 1080p PV。两组负载不同，均不参与本工具的对比。

## 120 Hz 实验与标准跑分

标准对照请先关闭「音符与 UI 120 Hz（实验）」，使用 60 FPS 和默认滤镜。应用把高刷实验记录为 `ghost-rule-extreme-hr-v1`，标准测试为 `ghost-rule-extreme-v1`。桌面工具的常规采集与对比只接收标准测试，避免混合两种负载。

在同一设备、同一块屏幕上用日版 1.0.9 复测。只切换高刷开关，保持演奏模式、画质、装备和采样区间一致。分开记录主画面、额外音符帧和实际显示的节奏。刷新率设置、主帧加额外帧的提交数都不能单独证明屏幕稳定显示 120 FPS。发生音符错位、闪烁或节奏变差时，关闭实验选项重测。

## 设备要求

- **建议最低配置为骁龙 8 Gen 2（Snapdragon 8 Gen 2）或同等性能的芯片。** 较低配置也可以尝试，应用不会按芯片型号限制启动。
- Android 9（API 28）或更高版本、ARM64 和 Vulkan。
- **华为设备需要使用卓易通。** 我们尚未在华为设备上测试，无法保证安装成功或游戏能正常运行。

## 选哪个 APK

- **全新安装首选 `PJDV-M39-Android-0.1.0-preview13-integrated.apk`**，包名 `org.pjdv.android`。跑分和建议已内置，手机独立即可完成测试。
- 公开 preview9 和本版签名不同。请保留旧版与存档，使用 `PJDV-M39-Android-0.1.0-preview13-sidecar.apk` 并排安装。在 PJDV M39 Bench（`org.pjdv.android.bench`）里重新选择游戏文件。已装 preview10、preview11、preview12 或 preview9-bench1 的用户请选择与当前包名相同的 APK 更新。
- 两份都含启动入口、独立 AutoPlay、采集、结果曲线和导出功能，均为 ARM64 调试构建。无需另装模拟器。三个设备统一使用相同 APK，记录测试的系统、驱动和游戏版本。

## 只用手机或平板

1. 建议使用与历史对照相同的日版 1.0.9。保持前台横屏并全屏，Fold7 每轮只用一个屏幕，外屏合上横屏，内屏完全展开。半折、分屏和中途换屏都不纳入比较。三机采用相近的亮度、刷新策略、供电方式、环境温度和起始电池温度。不要录屏。
2. 在启动页准备好文件后，点「开始游戏」下方的 **《ゴーストルール》性能测试**（英文为 Ghost Rule · Benchmark），先选 **720p · 60**。临时会话使用日语游戏界面、默认字体、干净临时档、无 Mod、临时 AutoPlay。普通游戏档保持独立。请勿从普通游玩或普通 AutoPlay 按钮启动。可先进行一轮预热，首轮单独记录。
3. 从正式菜单进入节奏游戏，选择 **ゴーストルール / Ghost Rule → EXTREME → 默认初音服装 → 演奏**。请核对已进入演奏选项，不能选择 PV 鉴赏。选曲、难度、服装和结算由操作员确认。工具只监听真实按键，无法自动识别当前菜单、服装或谱面。
4. 到下一次按 A 就会开始演奏的最后确认页。若要做电脑对照，**现在先在电脑运行下方 capture**。点游戏内 **⋯ → 准备采集 → 准备采集**，看到提示后按一次游戏虚拟 **A** 或手柄对应的右面键。这个按下沿是同一设备单调时钟的零点。其余操作请留到结算后，尤其不要打开菜单、暂停或锁屏。
5. 观察第 24 秒时已经开始演奏，第 214 秒前尚未退出歌曲。约第 215 秒结束采集，再等正常结算。回看演奏判定、连击与成绩画面作为路径凭据。如果选错、加载过长、进了 MV、暂停、提前结束或未结算，请作废重测。相同时间段不保证不同设备的音乐位置绝对一致。
6. **⋯ → 查看采集结果** 可查看实际呈现统计，切换 FPS、Max ms、Batt °C、RSS MiB 并拖动图表。需要留档就点 **导出 JSON**，为每轮选择新文件名。下一次完成会覆盖应用内的 latest.json，退出游戏进程后弹窗不保留。Android 系统选择器用于主动导出，默认不联网。
7. 先做 720p 四组，再把四组都改为 **1080p · 60** 重新演奏。建议每组至少三轮，记录冷启动和预热轮次，同一组内看逐轮值与中位数。电池温度恢复到相近水平再起下一轮。不要把不同屏幕、画质、设备、供电状态或来源合成一个平均数。

## ADB 只读采集

电脑需要 Python 3.9+ 与 Android SDK Platform Tools，脚本无第三方依赖。在仓库或工具包根目录运行。已获授权且解锁的设备会在 `adb devices` 显示为 device。将下方大写占位符换成各机的 ADB 标识，每次只运行对应的一行。可用 `--adb /path/to/adb` 指定工具。默认监听原包名集成版，并排版要附加 `--package org.pjdv.android.bench`。

```sh
python3 tools/benchmark/bench.py capture -s XIAOMI_SERIAL --device xiaomi15u --panel single --height 720 -o captures/xiaomi-720-r1.json
python3 tools/benchmark/bench.py capture -s FOLD_SERIAL --device fold7 --panel cover --height 720 -o captures/fold-cover-720-r1.json
python3 tools/benchmark/bench.py capture -s FOLD_SERIAL --device fold7 --panel inner --height 720 -o captures/fold-inner-720-r1.json
python3 tools/benchmark/bench.py capture -s PAD_SERIAL --device redmi-pad-mini --panel single --height 720 -o captures/pad-720-r1.json
```

默认最多等待 300 秒，`--wait 600` 可延长等待。等终端出现等待提示后再按上述方式启动计时。采集结束后再退出游戏。每轮用新的 JSON 文件名，1080p 轮次将设备内选项、命令的 `--height` 和输出名同步换成 1080。设备标签由操作者提供，报告另列 Android 返回的原始型号。例如标为 Redmi Pad Mini 的测试机应核实区域型号，不要只根据营销名称推定与其他机型等同。

```sh
python3 tools/benchmark/bench.py report captures/*.json -o compare.html
```

双击 compare.html 即可离线查看。可用图例勾选曲线、触摸或左右键查看每秒值。按版本、采集来源、渲染档与供电状态分组。支持 preview9-bench1、preview10、preview11、preview12 和 preview13 的标准跑分数据。手动导出的 APK JSON 同样可用 report 打开。合成数据有单独标识和分组，不能作真机证据。只使用已人工核验演奏流程的 JSON。不要把应用内部的 active.json 当作报告。

## 指标与边界

| 项目 | 口径 |
| --- | --- |
| 统一负载 | Ghost Rule，EXTREME，演奏，默认服装，干净临时档，日语，AutoPlay，60 FPS 目标，正常速度 |
| 渲染目标 | 720p 为 1280×720 手持 1× 与 Catmull–Rom，1080p 为 1920×1080 主机 1× 与双线性。沿用 preview9 的图形路径，两个档位也涉及过滤器与主机配置的差异。无法由此推断每个 3D / 后处理通道的真实像素数 |
| 呈现尺寸 | 两档的 Surface 固定为 1920×1080，以 SurfaceHolder 的尺寸核对。另列实际 SurfaceView 视口和 Android 当前显示模式的物理像素，保留 16:9。Fold7 根据 SM-F966 系列及屏幕长短边比识别，≥2 外屏，<1.6 内屏，中间范围拒绝采集。由 --panel 复核 |
| ADB 主对照 | 约每 0.45 秒读取目标包 EdenTestActivity 唯一 BLAST 游戏层的 dumpsys SurfaceFlinger --latency。使用第二列 actual present 纳秒值，排除零和待完成值，去重排序。周期行只用于检查格式。层切换、会话切换、中断、非重叠的采样历史或不完整区间会拒绝比较或报错 |
| APK 本地呈现 | 驱动可用时读取 [VK_GOOGLE_display_timing 的实际呈现反馈](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetPastPresentationTimingGOOGLE.html)，[期望时刻设为零](https://docs.vulkan.org/refpages/latest/refpages/source/VkPresentTimeGOOGLE.html)。不使用提交次数、显示屏标称 Hz 或 UI 刷新次数替代。一般 HUD 的 VK submit 仅反映提交。本地反馈与系统图层分组显示 |
| 窗口与 FPS | 设备单调时间 [24 s, 214 s)，共 190 秒。首末样本与各自边界相差不超过 250 ms。汇总 FPS = (N−1) / (末帧秒−首帧秒)。曲线按每秒实际次数分桶。若驱动漏报个别帧，单靠时间戳不能与真实长帧完全区分，建议用 ADB 核对 |
| 帧间隔 | 仅使用窗口内相邻呈现帧。P95 / P99 用升序最近秩 ceil(p × 间隔数)，单位 ms。长帧为严格 > 50 ms，等于 50 ms 不计。每秒最慢帧按间隔终点归属 |
| 温度与内存 | APK 约每秒读取一次电池广播温度及 :eden_test 游戏进程 /proc/self/status 的 VmRSS，单位分别为 °C 和 MiB。记录电池首、末、峰值，RSS 样本均值与峰值，缺失为 —。这两项无法代表芯片温度或整机内存。ADB 复用相同会话的这些传感器数据 |

### 如何理解建议档位

游戏内结果页和启动页都显示建议。启动页按当前屏幕读取最近一轮摘要，Fold7 内外屏分开记录。只有点「应用建议」才会保存新的全局游戏设置。跑分不会自动切换档位。原分辨率指游戏原有的动态渲染策略。1080p / 60 FPS 仍属实验选项。

- 本轮达到稳定性目标时建议保留该分辨率和 60 FPS。参考条件为平均 ≥ 58.5 FPS，最慢 5 秒 ≥ 54 FPS，超过 50 ms 的间隔至多 9 次，P99 ≤ 33.4 ms，P95 ≤ 18 ms。每秒向前移动一次 5 秒窗口，按窗口内实际呈现帧数计算。若至少 95% 间隔落在 11.11 或 22.22 ms 附近（各占至少 35%，容差 0.65 ms），按常见 90 Hz 屏幕的节奏放宽至 P95 ≤ 22.88 ms。
- 1080p 有效但未达标时，应用优先采用同一屏幕、视口和版本在过去 1 小时内通过的 720p / 60 FPS。更新的 720p 测试未通过或数据不足时，撤销旧记录。某次 1080p 未通过不会延长有效期。该依据只记在本机，导出仅标注建议是否参考过近期测试。离线工具只给出单轮建议。
- 无近期通过记录且未达标时，若平均 < 32 FPS 或最慢 5 秒 < 26 FPS，建议原分辨率 / 30 FPS。其余情况下，1080p 的平均和最慢 5 秒分别达到 48 和 40 FPS 时建议 720p / 60 FPS，720p 分别达到 52 和 45 FPS 时建议原分辨率 / 60 FPS。其余建议 720p / 30 FPS。所有降档建议都需要实际游玩复核。
- 缺少可靠时间戳、窗口覆盖不全、最大间隔超过 2 秒或平均值超出 10–75 FPS 时不推荐档位。阈值是初版经验规则，尚待多机验证。离线报告按所选采集来源重新计算，不沿用另一来源的建议。

### 数据安全与故障处理

- ADB 只读白名单包括目标进程 pidof、游戏图层列表与时间戳、目标应用 benchmarks 下的 active.json 和 latest.json。不会发送按键、启动或结束 App、清历史、改设置、写设备或读日志、密钥、游戏包、存档。设备序列号只用于 ADB 寻址，不写入报告。
- APK 仅在主动开启基准后记录性能。游戏核心沿用正常运行所需的本地私有授权文件和临时目录，测试不加载玩家个人档，临时游戏进度不会写回。采集器不会读取或导出密钥。内部报告只保存当前状态、最近一轮和各屏最近一次跑分摘要，摘要报告无启动绝对时间、PID 或用户路径。
- 若系统禁止 shell 读取应用专属目录、隐藏图层或不返回实际时间戳，请改用应用内导出。若 Vulkan 不支持呈现反馈，仍可用 ADB 获取支持的系统图层时间戳。两者都不可用时只报告传感器，不提供帧率。进程中断或脚本返回非零时重测。切勿为此卸载旧版、清空玩家数据或提权。
- 所有操作在本机执行。报告网页不加载外部资源。提交测试记录前请复核设备型号、参与者和截图是否适合公开。

## 合成回归与构建

```sh
python3 -B -m unittest discover -s tests/benchmark -v
python3 tools/benchmark/bench.py demo captures/demo
python3 tools/benchmark/bench.py report captures/demo/*.json -o synthetic-check.html
```

demo 固定随机种子，生成四条虚构曲线，刻意包含长帧。测试使用模拟的 127 行滚动窗口、交叠、乱序、空值、无效时间戳、信号缺失和 60 FPS 等间距向量。C++ 和 Kotlin 回归分别见 tests/benchmark/timing.cpp 和 CheckMetrics.kt。

开发者按主仓库 README 的固定核心版本和构建步骤重编包含 timing JNI 的原生库。旧版 .so 缺少此次接口。再运行 `./gradlew :app:assembleDebug :app:lintDebug` 生成原包名集成版，或 `./gradlew -PbenchSidecar=true :app:assembleDebug :app:lintDebug` 生成并排版。两次输出路径相同，分别保存 APK。本次预发布尚待在三台真机完成上面的四组演奏，尤其复核 Fold7 屏幕判定和不同驱动的呈现反馈。
