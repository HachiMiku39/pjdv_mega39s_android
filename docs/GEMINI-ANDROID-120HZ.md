# PJDV M39 Android 高刷与性能优化交接

交给 Gemini 的下一轮开发建议。基于本地 `0.1.0-preview11`、versionCode 11、Android API 28+、Eden v0.2.1（`58c1e20e`）和 Vulkan。本文未修改 APK。下文的候选档位和验收门槛都需要实机验证。

**先让《ゴーストルール》EXTREME 的主画面稳定在 60 FPS，再让运动中的音符、目标环和指针以最高 120 Hz 更新。** 保留现有游戏时钟、音频、判定、计分和存档行为。先在 720p 测，确认有余量再开放 1080p。Android 设备可以请求高刷，能否持续产生并显示有效的新画面，要看屏幕模式、驱动、负载和温度。

## 交给 Gemini 的第一项任务

先交一个只增加观测能力的本地候选，保持默认画质、速度和呈现策略。给游戏页增加仅供测试的「实际刷新率／主画面／额外音符帧／实际上屏」诊断，跑分结果区分普通 60 和高刷实验。用下面的合成向量验证，再在真机从启动页选曲，对照 720p 和 1080p 的同一段演奏。交付可复现的测量记录、第一处瓶颈和单项修改前后对照，再决定是否接入超分或高刷合成。不要同时更换升频策略、着色器和显示调度。

当前工作目录有尚未提交的更新检测、跑分和手柄改动。先检查差异、保留本地工作。使用 [固定核心构建脚本](../tools/build_eden_core.sh) 和 [适配脚本](../tools/eden/prepare_display.py) 维护原生补丁，避免改动只存在于临时 Eden 检出目录。原生接口变化后重新生成 ARM64 库，再编 APK。

## 一、先把四种读数分开

| 指标 | 取数方式 | 需要排除的误判 |
| --- | --- | --- |
| 屏幕刷新 | 记录请求值、系统回报的当前模式、刷新回调间隔与换屏事件 | 面板支持 120 Hz 不表示 App 正在输出 120 帧 |
| 主画面 | 每个源画面分配 source ID，另数真正更新的 3D 场景 | 同一背景可多次合成，不能算成多次 3D 绘制 |
| 音符更新 | 在存在运动音符时，统计具有新时间和新几何、且成功显示的中间画面 | 重复帧、静止 UI、被丢弃的提交不算有效更新 |
| 实际呈现 | 首选 Vulkan 的实际呈现时间戳，缺失时以 ADB 获取游戏图层的 SurfaceFlinger 数据 | Vulkan 提交、UI 回调和面板 Hz 都不能替代上屏计时 |

[GamePerfHud.kt](../app/src/main/java/org/pjdv/android/GamePerfHud.kt) 的 `VK submit` 统计成功或次优的队列提交。保留该标注。若取不到呈现时间，显示「无上屏数据」，禁用对应评级。将每次提交的 `session / surfaceGeneration / swapchain / presentID` 与 `sourceID / kind / noteTime` 关联。只在开发采集开启时增加详细追踪。

现有 [Vulkan 计时补丁](../tools/eden/prepare_display.py) 仅保存 `actualPresentTime`，做高刷前须保留 `presentID` 和帧类型。在同一交换链集中读取 [Vulkan 呈现历史](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetPastPresentationTimingGOOGLE.html)，分发给统计与调度；若试用 Swappy，先核对它是否也消费该历史。按代次隔离、去重排序，处理延迟返回、溢出和采样尾部。SurfaceFlinger 可以独立复核总呈现率，单靠它无法判定哪一帧是新音符。

### 跑分有一处必须先改

- [GameBenchmark.kt](../app/src/main/java/org/pjdv/android/GameBenchmark.kt) 当前固定 `target_fps=60`，两档基准使用 1920×1080 Surface。原始档、720p 和 1080p 代表不同场景策略，配置值不证明每个 3D 通道确实按该尺寸绘制。
- [BenchmarkMetrics.kt](../app/src/main/java/org/pjdv/android/BenchmarkMetrics.kt) 的 `suggest()` 与 [bench.py](../tools/benchmark/bench.py) 的 `assess()` 均用 75 FPS 作为普通测试上界。Python 还检查构建版本、档位与过滤器。更新时同步覆盖 Kotlin、Python、图表、导出与历史记录。
- 保留 `ghost-rule-extreme-v1` 的原有 60 档以便回归。新增独立的高刷实验配置，记录 `source_target_fps`、`requested_hz`、`display_mode_hz`、`notes_target_hz`、`composition`、`filter`、实际场景尺寸、采样来源与回退原因。按设备、屏幕、软件版本和负载分组，禁止高刷结果污染 60 档的推荐缓存。
- [计时缓冲](../tools/eden/pjdv_timing.h) 容量为 32,768。190 秒 × 120 帧为 22,800 条，实际要按从按下 A 到结束采集的约 215 秒和延迟记录留余量。元数据应设上限，超过后标无效。额外图层独立采样，不得把两层帧数相加。

**本轮离线验证**　现有 Python 跑分测试 18 项、C++ 计时测试、Kotlin 计时和建议测试通过。另给 Kotlin 和 Python 输入 190 秒等间隔合成数据，两端结果一致。此表仅说明评分行为。

| 合成输入 | 时间戳数 | P99 间隔 | 现有 720p 推荐 |
| --- | ---: | ---: | --- |
| 60 FPS | 11,400 | 16.67 ms | 720p / 60 |
| 90 FPS | 17,100 | 11.11 ms | 无 |
| 120 FPS | 22,800 | 8.33 ms | 无 |

新增测试应覆盖 120 Hz 屏幕只到达 60 帧、重复帧伪高刷、漏掉中间帧、迟到的旧会话回调、90 Hz 面板、切到外屏和驱动不提供时间戳。

## 二、120 Hz 的实现顺序

### 1. 让系统知道游戏需要高刷

[Android 官方刷新率指南](https://developer.android.com/games/optimize/display-refresh-rate-change) 说明 Android 15 对游戏默认采用 60 Hz，要主动申请更高帧率。请求可能受系统策略限制。[NDK 原生窗口接口](https://developer.android.com/ndk/reference/group/a-native-window) 的 `ANativeWindow_setFrameRate` 从 API 30 可用，带切换策略的版本从 API 31 可用。

项目已经有原生请求路径。Eden 的 `src/android/app/src/main/jni/emu_window/emu_window.cpp` 会更新窗口帧率提示，优先无缝切换。PJDV 通过 `GetFrameRateHint()` 传入当前 30/60 档。建议在此统一管理请求，避免 Kotlin 与原生重复设置。

- [GameRenderMode.kt](../app/src/main/java/org/pjdv/android/GameRenderMode.kt) 保留六个现有组合。单独增加「音符与界面高刷（实验）」开关，默认关闭。主画面仍选 60。保持游戏速度 100%，JNI 的主帧档仍只接受 30/60。
- 在 [EdenGameActivity.kt](../app/src/main/java/org/pjdv/android/EdenGameActivity.kt) 的 `reconcile()`、前后台和 Surface 生命周期中更新高刷资格。新 Surface 重新申请，旧 Surface 失效时停止排帧。Fold7 内外屏分别判断，不能复用上个屏幕的刷新率结论。系统拒绝、无合适模式或用户开启省电模式则回到原 60 档。
- [PresentClock](../tools/eden/pjdv_display_policy.h) 只在目标为 30 时减少部分最终呈现工作。将其参数改成 120 不会产生中间画面。当前 30 档也未证明已省掉一半 3D 成本。
- 应用自己的菜单、虚拟手柄动画可以按显示回调刷新。游戏里已经烘进画面的音符、分数、歌词需另行处理。仅让 Android 覆盖层跑高刷，不应对外宣称游戏 UI 已达 120 FPS。

### 2. 先证明能拿到不含旧音符的背景

这是最关键的可行性检查。先抓一帧多押、长滑键和快速切镜，在 Eden Vulkan 端标记绘制顺序、颜色附件、深度、混合、裁剪、纹理及资源生命周期。验证能否在原音符合成之前保留干净背景，并取得音符几何与当前歌曲时间。参考 [Apple 版音符时序](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/v0.3.0b7/Sources/MacRenderer/MacNoteCadence.h) 和 [合成规则](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/v0.3.0b7/Sources/MacRenderer/MacNoteComposition.h)，Android 需要重新验证 Vulkan 上的绘制边界。

- 每约 16.67 ms 产生主画面，在有运动音符且 GPU 有余量时，约 8.33 ms 后复用背景，按目标显示时刻更新音符、环和指针。优先复用同一 Vulkan Surface。不要把新音符叠在已有旧音符的成品图上。
- 输入、音频、判定、长按和得分只走原逻辑。中间画面只读不可变快照，不能提前显示命中、改分或推迟主帧。分数、连击、判定文字按真实事件更新。
- 主帧优先，错过截止时间直接丢弃额外帧。用有限帧槽、GPU 同步和代次校验防止纹理被过早复用。暂停、重试、硬切、换屏、丢失 Surface 时清空历史。在没有可靠分层、时间不连续、资源未就绪时退回原帧。
- 只能取得整张最终图像时，保留原生 60，暂缓游戏内音符重绘。整画面光流插帧只单独评估 PV，测试拖影、遮挡、镜头跳变和额外延迟，不用于演奏判定。

## 三、提高真实帧率，按瓶颈选方法

| 观察到的现象 | 首选实验 | 验证方式 |
| --- | --- | --- |
| 平均接近 60，但 8、25、33 ms 间隔交替出现 | 记录 acquire、GPU 完成、提交、实际上屏和队列深度。先修节拍，后对照 [Android Frame Pacing / Swappy](https://developer.android.com/games/sdk/frame-pacing)。一次只用一个调度器 | 同场景比较 P95、P99、最慢五秒与输入延迟。避免双重限帧和队列堆积 |
| GPU 忙，720p 比 1080p 快 | 保持 720p 渲染，做 1080p 输出。先对照 Catmull–Rom 与 Eden 已有 FSR，再试 [高通 SGSR v1](https://github.com/SnapdragonGameStudios/snapdragon-gsr/blob/main/sgsr/v1/README.md) | 固定场景、相同 Surface，对照 GPU 耗时、铁网、发丝、肤色、歌词描边和运动闪烁。换过滤器也有成本 |
| GPU 等待，降低分辨率帮助小 | 用 [Perfetto 等性能工具](https://developer.android.com/games/optimize/gameperformance) 查 CPU 线程阻塞、锁竞争、指令翻译、资源上传和等待栅栏。优先复用缓冲区与描述符，合并重复状态 | 给每次改动单独留对照曲线，检查主线程、渲染线程及音频回调 |
| 第一次出现某个特效才卡 | 记录慢管线和缓存命中，优先预热实测高频管线，限制编译线程数和内存。分开测首次与重复进入 | 对齐长帧与编译事件，记录首次开曲时长、随后卡顿减少量和内存峰值 |
| 连续打歌后降速 | 接入 [Android Thermal API](https://developer.android.com/games/optimize/adpf/thermal) 和可用时的 [Performance Hint](https://developer.android.com/ndk/reference/group/a-performance-hint)。先停额外音符帧，再减后处理，最后才调整场景分辨率 | 记录系统热状态和电池温度，二者分列。持续过热才降级，冷却后再恢复，避免来回切换 |

**超分接入点。** 现有 720p 使用手持 1× 和 Catmull–Rom，1080p 使用主机 1×。二者还可能改变游戏自身的绘制负载。判断纯超分收益时固定手持 1×，只换过滤器。固定版本 Eden 的 `src/video_core/renderer_vulkan/present/layer.cpp` 在 FSR 模式下调用 `fsr.cpp` 的 EASU 和 RCAS；最终窗口适配阶段仍可能显示为双线性，需要核对实际通道和耗时。若输入已包含 UI，先检查文字是否过锐、音符是否有白边，再考虑默认开启。等有可靠深度、运动向量、抖动与镜头切换信号后，再研究 [Arm ASR 时域超分](https://developer.arm.com/mobile-graphics-and-gaming/arm-accuracy-super-resolution)。

**缓存接入点。** 对照 Eden 的 `vk_pipeline_cache.cpp`、`LoadDiskResources`、`vulkan.bin` 和 `vulkan_pipelines.bin`。先确认正式游戏走到哪些代码，再复用项目现有的[缓存设计](SHADER-CACHE.md)。不能把预览场景的预编译进度当成演奏已预热。区分通用翻译缓存和驱动管线缓存；后者检查[厂商、设备与管线缓存 UUID](https://docs.vulkan.org/refpages/latest/refpages/source/VkPipelineCacheHeaderVersionOne.html)，附加记录驱动、构建与转换器版本。原子写入，损坏时放弃受影响缓存。折叠屏切换仅重建必要的显示资源，避免无条件清空全部管线。

## 四、真机验收与交付

统一用《ゴーストルール》EXTREME、默认初音、同一游戏版本、日语、无 Mod、临时 AutoPlay。启动页 → 性能测试 → 游戏菜单选曲和难度 → 最后确认页准备采集 → 玩家按下 A。从 A 按下后第 24 秒到第 214 秒前统计，按[现有测试说明](ANDROID-BENCHMARK.md)记录整曲结算。禁止后台预选歌曲来代替玩家验收。

| 测试轮次 | 变量 | 结论边界 |
| --- | --- | --- |
| A | 720p、60 FPS、Catmull–Rom，固定 1080p Surface | 当前性能基线 |
| B | 1080p、60 FPS、原始主机 1×，同一 Surface | 比较完整画质档位，不能单独归因于像素数 |
| C | 与 A 相同，依次只换 Eden FSR、SGSR | 超分成本与画质，选一个通过的方案 |
| D | 与 A 相同，先只请求高刷，再加独立音符合成 | 分离屏幕切换本身与增加有效帧的影响 |
| E | 使用通过的组合，连续三曲、切屏和后台恢复，最后真人试打 | 长时间稳定性、丢键、滑键、多押、音画同步和热回退 |

- 覆盖 [小米 15 Ultra](https://www.mi.com/global/product/xiaomi-15-ultra/specs/)、[Fold7](https://news.samsung.com/global/samsung-galaxy-z-fold7-raising-the-bar-for-smartphones) 外屏与展开内屏，及用户的 Redmi 平板。平板按 Android 返回的型号、可选模式与 GPU 记录，不能用[国际版标称最高刷新率](https://www.mi.com/global/product/xiaomi-pad-mini/specs/)代替当前模式。骁龙 8 Gen 2 仍为建议最低配置，按实际能力开关功能。
- 每种设备和屏幕先跑 A、B，分别记录首次和预热后的结果。比较时交换顺序、控制初始温度与供电，每个候选至少三轮有效复测。Fold7 中途换屏单独测恢复，不计入同条件性能对比。避免录屏。原有 [Fold7 记录](FOLD7-PREVIEW9.md) 中 59.93 FPS 是 720p 演奏，59.72 FPS 是 1080p PV，不能作为同负载对照。
- 普通 60 沿用现有评分。高刷建议先设实验门槛：主帧仍通过 60 档，密集运动区间中至少 90% 的可插入时隙成功显示独立更新，额外帧未导致主帧长间隔、输入延迟或漏键恶化。分母以事先标注的可更新时隙计，过载丢弃也要计入分母。无运动音符的空白段不要求 120 帧。报告同时给出整段和密集段结果，未达到目标则保留为实验选项。
- 回归包括低电量、热限制、暂停、重开、进后台、断开手柄、折叠切换、交换链重建、重复进歌。检查资源释放、线程退出和迟到回调。首次运行保留现有存档与 Mod，测试完成恢复用户原设置。不得导出密钥、游戏文件、存档、绝对路径或设备序列号。
- 提交源码差异、现有和新增的测试结果、脱敏数据、同镜头对照、已知限制及回退方法。无真机记录时写「待测」。先给本地候选，不自动发布或替换用户正在用的版本。

**参考边界。** [Apple 版 b7 真机记录](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/v0.3.0b7/Reports/RELEASE-0.3.0b7.md) 中，M4 iPad 的主帧提交约 59.8 FPS，18 次上屏采样中位数为 78.1 FPS。Android 可以借鉴分层方法，但这组读数无法预测 Android 性能。
