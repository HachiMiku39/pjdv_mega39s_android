# 小米 15 Ultra 游戏内容验证

设备为小米 15 Ultra，Android 17，Adreno 830，Vulkan 1.3.284，原厂驱动。测试使用玩家本机的日版《MEGA39’s》资源和原有的 42,716,664,832 字节 XCI。APK 使用独立应用 ID `org.pjdv.android`。测试数据存放在 APK 和源码目录以外。

| 独立测试项目 | 实测结果 |
| --- | --- |
| XCI 读取 | 在 Android 文档只读授权下读取 8,704 字节目录数据。update、normal 为空，secure 有 64 个 NCA 条目。杀进程重启后仍可读取原 URI，私有 files 目录实测为 8 KiB。 |
| 曲库 | 读取 762,981 字节的基础 pv_db.txt，界面列出 105 个有名称的编号。输入 266 后显示「ゴーストルール / Ghost Rule」。此数字包含教程条目，只适用于这一个索引。 |
| 影片 | 小米系统文件选择器选中的 SEGA 标志影片显示第一帧并在 4,523 ms 收到播放完成回调。原版片头使用 Qualcomm 的 c2.qti.avc.decoder，媒体尺寸 1280 × 720，从首次呈现到 93,142 ms 的完成回调均已观测。 |
| 游戏着色器 | Android 原生独立测试程序使用真实 sprite_pc 顶点与片元着色器、测试四边形与自制四色纹理。Adreno 驱动完成离屏绘制，读回的 4,096 个像素均符合预期。 |
| 游戏程序数据 | Android 后台测试程序读取两套 ExeFS 的 rtld、main 和 NPDM，核验基线及更新版 Title ID 和段摘要。机制与验收边界见工具记录。 |

[真实着色器复测](../tests/sprite-pipeline/README.md) · [ExeFS 检查](../tools/exefs/README.md)

## preview4 独立启动

在小米 15 Ultra 上，通过 PJDV 自身的「启动游戏运行时」按钮执行日版 1.0.9。进程为 `org.pjdv.android`，由前台 Activity 提供游戏专用 Surface。随 APK 提供的内容仅为运行时，测试机上的原始程序与 14,935,157,552 字节的只读 RomFS 单独存放。

原版执行从 `rtld` 走到 `nnMain`。在处理账户服务之前，测得 3 个 guest 线程、67 次成功 IPC 和 6 次来自游戏的存储读取，共 590,400 字节。此时尚无游戏 NVN 提交或屏幕呈现。另一次挂载检查通过应用自己的 UID 读取了 `pv_db.txt` 和《ゴーストルール》EXTREME 谱面，两个文件与电脑原件的 SHA-256 相符。

在同一台小米前台继续测试时，原程序打开了账户存档、图形驱动和显示图层。原 SDK 调用 `GetCharacteristics` 使用独立的 160 字节输出区，旧版检查了未使用的嵌入式指针，错误地拒绝了该请求。此前真机记录到 SDK 读取地址 `0x10`；按真实 IPC 格式修正后，SDK 继续查询 GPU 状态、申请虚拟地址区间和显存。一次复测记录到 129 次 IPC、1 次 `nvnBootstrapLoader` 入口、135 个受跟踪的 NVN 函数解析，以及 0 次游戏帧呈现。返回启动页并在同一进程重新启动通过。着色器或启动层的数量均不能用来计算打歌帧率。

## preview3 的独立启动

启动测试从「游戏文件 → 启动游戏运行时」进入。USB 测试同时核对前台 Activity、实际进程名和本次进程的启动日志，结果与截图存入指定的本地目录。需要预先在 PJDV 内选好自己的 ExeFS。

```sh
python3 tools/guest-bootstrap/smoke.py --adb "$ADB" --out "$QA_DIR"
```

小米上的日版 1.0.9 加载了 6 个程序模块。游戏元数据指定 2 MiB 主线程栈，启动阶段有约 3.19 GB 的稀疏虚拟内存需要清零。改为按实际写入分配物理页后，原版加载器走过这一阶段。SDK 首次调用系统信息查询时，真机和开发机均记录了 29,325,496 条实际执行的客体指令。

小米前台启动测试记录了游戏完成 `sm:` 注册并请求 `lm`。接入本地日志服务后，最终版通过测试 APK 在 `org.pjdv.android` 内调用与启动按钮相同的生产代码，完成 50 次已支持的系统调用。运行停在 `subsdk2+0xf2fec`，原游戏此时请求 `apm` 性能管理服务，累计执行 29,381,675 条指令。此时没有游戏场景帧或节奏判定。无界面复测命令如下。

```sh
adb -d install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -d shell am instrument -w -r -e pjdvCheck guest-start org.pjdv.android.test/org.pjdv.android.qa.MaterialProbeRunner
```

图形测试在同一个 Android 应用包的进程内另行运行。《ゴーストルール》的脸部顶点和片元着色器在 Adreno 830 上创建了 Vulkan 管线。用精灵着色器画出的测试色卡通过 4,096 像素读回。进游戏后仍需核对实际人物网格、材质、灯光及整曲帧时间。谱面解析与判定逻辑的测试条件见下列记录。[材质与颜色](../tests/material-pipeline/README.md) · [谱面与 AutoPlay](../tools/rhythm/README.md)

## preview2 历史对照

选用 Eden 的官方 Android 标准 ARM64 版 0.2.1。该项目的源码镜像持续维护，Vulkan 后端对 Qualcomm 驱动有单独的能力判断，并使用管线缓存。比较 GitHub 热度时，应分别看源码镜像和历史发行仓库的星数，以及提交日期。PJDV 的构建及运行独立于 Eden。[官方组织](https://github.com/eden-emulator) · [源码镜像](https://github.com/eden-emulator/mirror) · [Vulkan 设备判断](https://github.com/eden-emulator/mirror/blob/v0.2.1/src/video_core/vulkan_common/vulkan_device.cpp) · [管线缓存](https://github.com/eden-emulator/mirror/blob/v0.2.1/src/video_core/renderer_vulkan/vk_pipeline_cache.cpp) · [官方稳定版](https://git.eden-emu.dev/eden-emu/eden/releases/tag/v0.2.1)

Eden 在同一台小米上载入原 XCI，识别日版 Title ID 0100F3100DA46000，显示带「Press A button」的原游戏标题。相应的游戏运行和帧率仅属于该次 Eden 会话。PJDV 的独立应用尚待从原游戏发出的实际 NVN 命令连接到 Vulkan 管线，再验证菜单和节奏玩法。

## 图形缓存的设备回归

| 场景 | 结果 |
| --- | --- |
| 小米冷启动 | 启动页在无需连接显示表面的情况下完成了两条宿主管线。原厂驱动返回 12,805 字节，带应用校验头的文件为 13,002 字节。 |
| 小米暖启动 | 新进程读取同一驱动缓存，记录 restored。Vulkan 的管线句柄生命周期属于单个进程，因此仍需用驱动缓存创建句柄。 |
| 小米手动维护 | 在「设备」点击清除后缓存文件消失。手动重建后出现 rebuilt 和 2/2，驱动数据恢复至 12,805 字节。 |
| Android 覆盖更新 | 仅在折叠模拟器将开发包版本号从 2 实际覆盖升级到测试号 3。启动页记录 mismatch，随后 rebuilt、2/2。 |
| 折叠变化 | 同一模拟器进程中从展开切至合拢、半开、再次展开。Vulkan 重建对应几何尺寸的交换链，没有额外的管线编译事件。SwiftShader 驱动返回了一个 32 字节缓存头。 |

上述管线是宿主场景和输出管线。驱动返回缓存数据与全曲性能之间的关系，仍需用已接通的原游戏渲染器和输入时钟另行验收。当前未测 Galaxy Z Fold7 真机。

最终 preview2 在小米上的已安装 APK 与外置 SSD 安装包的 SHA-256 一致。启动时，即使 App 版本号相同，渲染器指纹变化也能触发重建。再次杀进程启动后，在游戏文件页即读取到已有驱动缓存。高级设置已实际导出包含缓存状态和最近错误数组的 JSON。独立故障注入 APK 验证了交换链失效、设备等待和绘制阶段的设备丢失恢复，最终完成 40 次呈现。
