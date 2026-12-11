# Android 图形接入边界

初版使用原生 Vulkan 诊断场景验证设备。下表记录初版与 Apple 工程的差异。Android 宿主与 Apple 工程分别构建。参考基线为 Apple 仓库提交 `c8372a5`。[源码与实测说明](https://github.com/HachiMiku39/pjdv_mega39s_ios/tree/c8372a5b45189006e1a868e5536f49ec32a593c2)

| Apple 版提供的依据 | Android 的处理 |
| --- | --- |
| NVN 入口和状态定义集中在 `Runtime/dm/gfx/nvn`，Apple 的绘制后端使用 Metal | 后续依据真实调用对照缓冲、纹理、管线和同步语义。Android 的设备、队列和呈现目标由 Vulkan 管理。[NVN 源码](https://github.com/HachiMiku39/pjdv_mega39s_ios/tree/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/nvn) |
| Apple 运行时加载编译好的 Metal 着色器与反射缓存 | 本预览从原创 GLSL 在构建时编译为 SPIR-V。后续游戏着色器路径须单独验证描述符绑定、缓冲布局、采样与深度语义。[Apple 着色器资产](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Sources/ShaderAssets.swift) |
| 《Catch the Wave》暴露了视频有效区域与后处理采样坐标不一致的问题 | 预览使用非对称色标验证上下、左右、裁切及触点；后续视频链还需单测有效区域和合成。[Apple 视频回归记录](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Reports/CATCH-WAVE-VIDEO-ORIGIN-20261101.md) |
| 《39みゅーじっく！》曾出现透明材质、深度和景深异常；《ゴーストルール》在 Apple 版用于整曲跑分 | 后续对照离屏颜色、深度、透明混合和最终合成；曲内性能只在 Android 真正载入歌曲后采样。[Apple 画面对照](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/README.md) |
| `GuestImageLoader.c` 用到 Mach 虚拟内存接口，`GuestRuntime.swift` 管理 UIKit 会话 | Android 预览使用自己的 Activity、NDK 线程、Surface 生命周期；后续游戏逻辑的运行时接入需单独开发。[Apple 加载器](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Sources/GuestImageLoader.c) |

## Vulkan 后端的首批回归

以下是待实现的 Android 测试。Apple 的 `nvn_slots.tsv` 记录静态调用点数量。例如 `nvnCommandBufferBarrier` 有 33 个调用点，`nvnCommandBufferDrawElements` 有原型但表中计数为 0。实际优先级还需从目标场景采样。[入口清单](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/nvn/nvn_slots.tsv#L380-L468) · [类型声明](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/nvn/nvn_protos.h#L354-L385)

| 顺序 | 依据与 Vulkan 验收条件 |
| --- | --- |
| 1 · 提交与同步 | 先覆盖 `nvnQueueSubmitCommands`、`nvnCommandBufferBarrier`、`nvnQueueFenceSync`、`nvnSyncWait`。Apple 的一处命令回放对 `OP_BARRIER` 直接跳过。Vulkan 用原创测试图跑“写颜色附件 → 下一 pass 采样 → 读回”，显式设置 image layout、stage 和 access mask，再检验 fence 超时与完成两种结果。[命令记录与等待](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/nvn/hle_nvn.c#L416-L435) · [Apple 命令回放](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/nvn/nvn_mtl.m#L6678) |
| 2 · 纹理与深度 | 格式表区分 `NVN_FORMAT_RGBA8`、`RGBA8_SRGB`、`DEPTH24_STENCIL8` 和 ASTC 4×4。对各原厂驱动用 `vkGetPhysicalDeviceFormatProperties` 查询目标用法，再测试色阶、sRGB 采样、深度遮挡及含透明边缘的压缩块。用合成图比较 block-linear 解排布、行跨度和输出像素。[格式定义](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/nvn/include/nvn.h#L434-L518) · [现有合成纹理测试](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/tests/t_nvn.c#L215-L259) |
| 3 · 着色器与呈现 | Apple 的离线工具已能输出 Vulkan SPIR-V 和资源反射。以可分发的测试输入跑 `spirv-val`，核对描述符与 shader stage，再实测 `vkCreateGraphicsPipelines` 和像素读回。先复用 8×8 非对称裁切用例，再测 1280×720 附件内的 880×495 有效区域；后者有 iPhone Air 的同帧记录，可据此对齐视频与后处理采样。[转换器](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/tools/dmsh_xlate/Program.cs#L117-L144) · [裁切回归](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/gfx/tests/t_present_crop.m#L20-L48) · [真机抓帧证据](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Reports/CATCH-WAVE-VIDEO-ORIGIN-20261101.md#L11-L17) |

Apple 工程的上游 Runtime 附有 MIT 许可及独立第三方许可。这个预览的绘制代码和诊断图案单独实现，APK 使用标准 Android/Vulkan 接口，测试键、验证层和设备日志均在项目源码之外。[Runtime 许可](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/LICENSE)


## 独立运行原版游戏时的图形路径

游戏在 PJDV 自身的 Android 进程运行。原 SDK 查询 Horizon 的图形驱动与显示服务，创建图层、获取缓冲区和图形能力，然后开始构建 NVN 的设备、窗口与队列。PJDV 记录原程序调用的 NVN 入口，按实际注册的内存、纹理、着色器和命令解释绘制，把能够完整重放的窗口图像交给 Vulkan 显示。玩家私有目录中的三个标题着色器组合只覆盖已经识别的绘制路径。

Eden 提供另一种可对照的分层。它的 Maxwell 3D 引擎解读 GPU 方法，着色器编译器将中间表示生成为 SPIR-V，Vulkan 后端用这些指令创建着色器模块。PJDV 的运行记录只统计本进程。[Maxwell 命令处理](https://github.com/eden-emulator/mirror/blob/58c1e20ee58efa3900ba616207d460886214480b/src/video_core/engines/maxwell_3d.cpp) · [SPIR-V 生成](https://github.com/eden-emulator/mirror/blob/58c1e20ee58efa3900ba616207d460886214480b/src/shader_recompiler/backend/spirv/emit_spirv.cpp) · [Vulkan 着色器模块](https://github.com/eden-emulator/mirror/blob/58c1e20ee58efa3900ba616207d460886214480b/src/video_core/renderer_vulkan/vk_shader_util.cpp)

真机测试分别记录原程序进入 NVN 的次数、图形命令提交数、纯清屏次数和完整游戏图像呈现数。确认标题需要游戏实际送出图像并核对屏幕内容，确认可操作还需在该会话输入后观察菜单响应。
