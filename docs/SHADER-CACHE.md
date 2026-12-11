# Android Alpha 着色器缓存

PJDV 将翻译后的 SPIR-V 与 Vulkan 驱动自己的管线缓存分层保存。Alpha 已在小米 15 Ultra 上验证应用侧的一级缓存。同一对游戏着色器在 Mac 上首次翻译后，小米可以验证并直接读回。完整游戏在手机上即时翻译所有 Maxwell 着色器仍是后续工作。

## Alpha 更新与启动规则

| 时机 | 默认行为 | 当前覆盖 |
| --- | --- | --- |
| 首次安装 | 为当前可用资源准备已知管线。在实际编译时显示 GPU、Vulkan 版本、1280 × 720、已完成数与进度。 | 启动页离屏准备宿主的两条管线。 |
| App 覆盖更新 | 检查版本及 ABI，重建失效管线。失败保留重试资格。 | 已在 Android 折叠模拟器实测升级。 |
| 系统或 GPU 驱动更新 | 每次新进程查询实际 GPU、驱动版本和 pipelineCacheUUID。兼容可复用，设备身份改变时重建。 | 设备身份、同尺寸损坏、旧世代与拒绝回退有自动回归。 |
| 转换器或编译配置更新 | 变更一级内容键，重新翻译所需阶段，并使受影响管线失效。 | 已验证真实样本和冷暖读取，手机端完整翻译器待接入。 |
| 安装或修改 Mod | 按实际改变的源阶段和绑定配置增量处理，复用其余阶段。 | 一级缓存测试通过，Android Mod 安装与曲内管线清单待接入。 |
| Fold 内外屏切换 | 仅重建显示所需资源。相同附件格式复用原有管线，新格式可增加一个变体。 | 已验折叠模拟器；Fold7 真机待测。 |
| 正常启动 | 用校验后的驱动数据创建本次进程的 Vulkan 句柄。 | 已在小米原厂驱动恢复缓存。 |
| 发生渲染异常 | 可手动重建、清除、导出脱敏错误记录。 | 设置位于「设备」页。导出保留最近 16 条结构化错误。 |

「更新后预编译」「打歌前预热」「自动管理缓存」默认开启。曲内新增管线需要运行时持续记录与增量缓存。歌前预热开关已保存，待本作 NVN 指令流和选歌会话接入后对真实谱面生效。显示的分母只包含实际排入当前预热批次的任务。[小米和折叠模拟器实测](GAME-CONTENT.md)

## 一级 · NVN / Maxwell → SPIR-V

[ShaderContentCache.java](../app/src/main/java/org/pjdv/android/ShaderContentCache.java) 运行于 Android API 28+ 及 JVM。每个条目保存一阶段的 SPIR-V 与对应反射。键对以下字段依次做 SHA-256，每段带 4 字节大端长度前缀：

1. 格式域 `pjdv-nvn-spirv-v1`、着色阶段（如 `vs`、`ps`）和翻译器身份。
2. 规范化选项字节，包含目标 Vulkan 环境、精度、控制流、绑定布局、能力配置及编译器实际读取的资源类型／C1 等事实。
3. 生效的机器码与控制段原始字节。在挑选游戏更新及 Mod 覆盖之后计算。

歌曲名、Mod 勾选顺序和文件路径不参与身份计算。若两套组合实际解析到同样的输入和编译条件，就能复用。修改一个 Mod 着色阶段仅使对应内容失效。代码未变但纹理类型等编译事实改变时会重新编译。翻译器、依赖或目标 ABI 更新会产生新键，旧条目可继续服务旧配置，直至正常淘汰。

每个 `.pjs` 文件包含格式版本、内容键、长度、SPIR-V 及反射各自的完整 SHA-256。读盘先限大小，再校验哈希、SPIR-V 指令尺寸及入口阶段。生产者仍须执行面向目标环境的验证。GPU 所需能力、描述符布局和真实画面另行实测。[Vulkan 对着色器模块的要求](https://docs.vulkan.org/refpages/latest/refpages/source/VkShaderModuleCreateInfo.html) · [SPIR-V 规范](https://registry.khronos.org/SPIR-V/specs/unified1/SPIRV.html)

默认使用应用缓存目录 `pjdv-shaders/tier1`，预算 64 MiB，最多 2048 个已发布条目。单模块上限 16 MiB，反射上限 1 MiB。按访问时间清理旧条目。在专属目录内加跨进程文件锁，完整写入临时文件、同步后原子替换。写盘期间另需容纳一个临时条目。中断遗留的临时文件在下一次写入或手动清除时回收。存储不可用或条目超预算时，本次成功编译的结果仍可用于内存中的管线。

| 后台接口 | 行为 |
| --- | --- |
| `lookup(...)` | 校验并返回命中，缺失或损坏返回空。未装翻译器的设备可用。 |
| `getOrCompile(..., compiler)` | 命中复用；首次或损坏时使用调用方的真实翻译器。相同键的并发请求仅需成功编译一次。 |
| `rebuild(..., compiler)` | 重新运行真实翻译器，成功后替换。编译失败保留此前有效版本。 |
| `snapshot()` / `clear()` | 读取已发布条目和字节数／预算，或清除本层。清除不需打开游戏或读取原始资源。 |

Alpha 将磁盘与编译操作放在后台。选歌时可先准备菜单和即将使用的阶段。动态发现的新阶段应排入有界队列，由一次编译结果唤醒同键请求；在相关绘制可安全继续前，保持“准备中”或报出缺失原因。当前类提供同步的后台调用契约。游戏内的 NVN 调度器、根据歌曲预测的预热队列及 Android 全量翻译器均待接入。手动重编应在可读源和已安装编译器齐备时运行。

## 二级 · Vulkan 管线与设备差异

同一份可移植 SPIR-V 可能需要不同的布局适配或扩展开关。一级翻译如果依赖 GPU 能力，应将实际采用的能力配置写入选项。与设备无关的产物通常可跨设备使用。实际提交给驱动的最终 SPIR-V、反射／描述符布局、渲染状态、应用管线 ABI 与驱动头标识共同决定二级复用范围。公开 ABI 的 `VkPipelineCacheHeaderVersionOne` 含 `vendorID`、`deviceID` 和 `pipelineCacheUUID`。驱动不匹配时在设备上重建二级，一级可继续按键查询。[Khronos 管线缓存指南](https://docs.vulkan.org/guide/latest/pipeline_cache.html) · [Vulkan 管线缓存头](https://docs.vulkan.org/refpages/latest/refpages/source/VkPipelineCacheHeaderVersionOne.html)

运行时切换游戏／Mod 着色配置时，交给下一级的 manifest 指纹应覆盖最终模块 SHA-256、转换及布局版本和必要配置。设备厂牌只能作为性能分组；启用特性应依据 Vulkan 实际报告的功能和格式、绑定资源上限与真机测试。小米 Adreno 830 样本验证了原厂驱动，Mali 等设备需单独核验。

## 实测与复跑

1. 本地 `dmsh_xlate` 对 `sprite/sprite_pc.bnsh` 索引 0 的两阶段执行真正的离线转换。默认优化配置下，片元阶段触发了翻译器 IR 类型转换错误。已有导入器针对该阶段记录了 debug IR 回退配置。使用该配置后，两阶段均通过 Vulkan 1.1 的 `spirv-val`。两份产物各为 4224 和 9340 字节。后续相同请求均命中。
2. 通过 USB 把这一对缓存条目及原始输入流送入小米后台。使用相同的 Android 生产类重新计算键并读取，两阶段均为 `HIT`，SPIR-V 字节的 SHA-256 与主机一致。手机侧未运行桌面翻译器。
3. 真实两阶段继续通过已有 Android sprite 驱动探针的 set 适配和能力裁剪，输出分别为 3672 和 8532 字节。其摘要与此前在 Adreno 830 完成 4096 个像素读回比对的模块一致。[驱动实测](../tests/sprite-pipeline/README.md)
4. JVM 与小米后台都跑过缓存回归，覆盖并发、暖命中、Mod 局部变化、版本和配置升级、等大小损坏、强制重编失败、配额与清除。[回归程序](../tests/shader-content/CacheRegression.java)

实际输入、已编译的游戏着色器和缓存均留在个人测试目录。以下命令在 Android 工程根目录执行，`PRIVATE_SHADER_SOURCE` 需要包含本地生成的 `jobs.json`、可用时的 `jobs-retry.json`、`shader_map.tsv`、机器码与控制段。

```sh
python3 tools/shaders/translate-sprite.py --source "$PRIVATE_SHADER_SOURCE" \
  --dotnet "$DOTNET" --translator "$LOCAL_DMSH_DLL" --spirv-tools "$SPIRV_TOOLS" \
  --cache "$PRIVATE_QA/tier1" --out "$PRIVATE_QA/translated"
python3 tests/sprite-pipeline/prepare.py --map "$PRIVATE_SHADER_SOURCE/shader_map.tsv" \
  --cache "$PRIVATE_QA/translated" --tools "$SPIRV_TOOLS" --out "$PRIVATE_QA/prepared"
mkdir -p "$PRIVATE_QA/classes"
javac --release 8 -d "$PRIVATE_QA/classes" \
  app/src/main/java/org/pjdv/android/ShaderContentCache.java tests/shader-content/*.java
java -cp "$PRIVATE_QA/classes" CacheRegression "$PRIVATE_QA"
```

同一组用例可在 USB 真机的后台执行。下列命令还会核对两个真实缓存条目。只测合成样本时，可省去 `--` 及其后的翻译参数。

```sh
"$ANDROID_HOME/build-tools/35.0.0/d8" --min-api 28 \
  --lib "$ANDROID_HOME/platforms/android-35/android.jar" --output "$PRIVATE_QA/check.jar" \
  "$PRIVATE_QA/classes/"*.class "$PRIVATE_QA/classes/org/pjdv/android/"*.class
python3 tests/shader-content/check-usb.py --adb "$ANDROID_HOME/platform-tools/adb" \
  --dex "$PRIVATE_QA/check.jar" -- --source "$PRIVATE_SHADER_SOURCE" --dotnet "$DOTNET" \
  --translator "$LOCAL_DMSH_DLL" --spirv-tools "$SPIRV_TOOLS" \
  --cache "$PRIVATE_QA/tier1" --out "$PRIVATE_QA/translated"
```
