# Android 阶段 A 验证 · 2026-12-10

## 构建与安装

产物为 `0.1.0-preview1`，包名 `org.pjdv.android`，开发测试签名。Gradle 编译与 lint、APK 签名、ZIP 内原生库起始偏移、所有 ELF LOAD 段的 16 KB 对齐均有独立记录。在 4 KB 页的小米真机及 16 KB 页的 ARM64 Android 模拟器上安装。重新构建和 ADB 安装命令见[工程首页](../README.md)。

Lint 为 0 错误、7 项警告，其中 5 项为依赖更新提示，其余涉及 ChromeOS 架构覆盖和备份规则。APK 采用 v2 测试签名，大小 26,601,497 字节，SHA-256 为 `247574d7656dd7a262f0fdfbd4e999ce92383f4799067e9eca89630fcc4420eb`。从小米已安装的 base.apk 与折叠 AVD 读回相同 SHA-256。

## 小米 15 Ultra

手机报告型号 25019PNF3C、芯片 SM8750、Android 17（API 37），内存页 4096 字节。Vulkan 设备为 Qualcomm Adreno 830，API 1.3.284，驱动版本原始值 2150760523。测试分别使用原厂驱动的常规模式和临时启用的 Khronos 1.4.363.1 验证层。每次验证完成都会恢复手机原有的调试设置。

- 通过启动页进入原创 1280×720 动态测试场景。竖屏预览窗口为 1440×810，横屏布局下为 1857×1045。两种方向均拍到网格、波形和四色方向标记。
- 竖屏上点击预览宽度的四分之一、高度的二分之一。应用触点坐标为 (320, 360)。
- 旋转、按 Home、返回应用后都需手动继续。继续后 Vulkan 呈现计数增长，进程保持。测试期间未记录到 Vulkan 校验错误或应用崩溃。

## 折叠与 16 KB 页

Android 15（API 35）ARM64 折叠模拟器使用 SwiftShader Vulkan 和 16 KB 页。50 次设备状态切换轮流经过折叠、半开、展开。每轮应用收到状态变更并暂停，手动继续后出现新帧。切换请求到观测到就绪且暂停的耗时包含 ADB 轮询。50 次观测范围 81–227 ms，中位数 201 ms、P95 219 ms；PSS 采样范围 105758–108020 KiB。原始值见随包的 `evidence/fold-50.csv`。另做 0° → 90° → 270° → 0° 旋转，包含画布宽高相同的 180° 倒转，三次均提示手动继续，并核对四角色标方向。以上数据针对模拟器上的宿主预览。

## 显示和设备恢复

在模拟器上的隔离测试包中，让指定 Vulkan 调用返回 `VK_ERROR_OUT_OF_DATE_KHR` 或 `VK_ERROR_DEVICE_LOST`，其余调用仍走模拟器实际的 Vulkan 驱动。原实现会漏掉拆除旧交换链时才从 `vkDeviceWaitIdle` 返回的设备丢失。修复后，普通交换链过期只重建交换链；清理时或等待帧 fence 时丢失设备都会新建逻辑设备，原会话继续呈现。回归中实录 40 次呈现、3 个逻辑设备、4 个交换链。物理 GPU 复位仍需独立验证。

```sh
python3 tools/test-vk-recovery.py --serial emulator-5580 --out /path/to/new-recovery-results
```

## 待验收

Galaxy Z Fold7 的 One UI 内外屏连续性和 50 次实机开合、Redmi Pad Mini 及 Mali／Immortalis 原厂驱动仍需对应设备。游戏的 NVN 绘制、真实音频、谱面时钟、真机连续游玩及整曲 60 FPS 属于后续验收项目。本轮未对这些项目给出玩法或性能结论。
