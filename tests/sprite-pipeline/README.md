# Android 原厂驱动上的 sprite_pc 管线

这项测试使用本地已有 Switch 着色器翻译缓存里的 `sprite/sprite_pc.bnsh` 第 0 个顶点／片元组合。源文件、处理后的 SPIR-V 和运行用的二进制均保存在个人测试目录。设备使用这对真实着色器执行一次离屏绘制并读回像素，无需切换前台窗口。

2026-12-10 实测，小米 15 Ultra 的 Adreno 830 使用原厂驱动 2150760523，Vulkan 1.3.284，`shaderFloat64 = 0`，单个 uniform buffer 范围上限为 65536 字节。该游戏版本现有的 808 个模块均通过 `spirv-val --target-env vulkan1.1` 的独立校验。双阶段组合另经以下处理和真机检查。

- 编译前做死代码优化并保留资源绑定。对每项可选能力声明逐项尝试移除，每次都用指定目标环境校验；这对模块最终均只需 `OpCapability Shader`。工具遇到确实需要其他能力的模块会停止。
- 这个组合的绑定 1 在顶点阶段是 uniform buffer，在片元阶段是 combined image sampler。保持顶点阶段在 descriptor set 0，将片元阶段映射到 set 1，并用对应的两套布局创建管线。
- 原厂驱动返回 `vkCreateGraphicsPipelines = VK_SUCCESS`。本次内存管线缓存为 10033 字节。
- 为顶点常量槽 3 设置单位矩阵。颜色属性按 shader 接口传入 0–255 的整数位型。片元槽 4 选择模式 2，绑定支持缓冲区和自制的红、绿、蓝、灰 2×2 纹理。在 64×64 的 RGBA8 目标上绘制两个三角形，清屏边缘宽 8 像素。
- 提交一次 `vkCmdDraw` 并等待 fence，实际读回 2304 个非清屏像素，符合 48×48 覆盖预期。按每个像素的所属区域和透明度检查 4096 个像素，允许 RGB 舍入误差 2，得到 0 个不匹配。四处中心像素分别为 `(255,0,0,255)`、`(0,255,0,255)`、`(0,0,255,255)`、`(128,128,128,255)`。
- 这套图形输入由测试程序构造。游戏菜单仍需 guest 执行、NVN 调用和实际游戏资源绑定。

## 在有本地缓存的 Mac 复测

`PJDV_SHADER_CACHE` 指向包含 `.spv` 与同名 `.res.json` 的目录，`PJDV_SHADER_MAP` 指向对应的 TSV 文件。将 `PJDV_QA` 设为外置卷上单独的测试目录。`ANDROID_NDK_HOME` 指向该项目使用的 NDK，`adb` 在 PATH 中。

```sh
host=darwin-x86_64
shader_tools="$ANDROID_NDK_HOME/shader-tools/$host"
python3 tests/sprite-pipeline/prepare.py --tools "$shader_tools" \
  --map "$PJDV_SHADER_MAP" --cache "$PJDV_SHADER_CACHE" --out "$PJDV_QA"
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android28-clang++" \
  -std=c++17 -O2 -static-libstdc++ -Wl,-z,max-page-size=16384 \
  tests/sprite-pipeline/probe.cpp -lvulkan -o "$PJDV_QA/pjdv-sprite-probe"
device_qa=$(adb -d shell mktemp -d /data/local/tmp/pjdv-sprite-XXXXXXXX)
adb -d push "$PJDV_QA/pjdv-sprite-probe" "$PJDV_QA/sprite-vs.spv" "$PJDV_QA/sprite-ps.spv" "$device_qa/"
adb -d shell "$device_qa/pjdv-sprite-probe" "$device_qa/sprite-vs.spv" "$device_qa/sprite-ps.spv"
adb -d shell rm "$device_qa/pjdv-sprite-probe" "$device_qa/sprite-vs.spv" "$device_qa/sprite-ps.spv"
adb -d shell rmdir "$device_qa"
```
