# Galaxy Z Fold7 · Ghost Rule · preview9

测试设备为三星 SM-F966U，使用合盖外屏横屏，物理分辨率为 2520×1080。游戏保留 16:9，两侧各留 300 像素，1920×1080 的游戏图层与屏幕按像素对齐。两轮均使用同一份已签名 preview9 APK 和日版 1.0.9 XCI，从玩家可见的菜单选择《ゴーストルール》。测试版采用与 preview8 相同的签名覆盖安装，沿用了原有的游戏文件授权。

The Fold7 cover display measured 2520×1080 in landscape. Android presented the 1920×1080 game buffer at its native pixel dimensions, centered with 300 pixels on either side. Both runs used the signed release candidate and the same Japanese 1.0.9 XCI. Ghost Rule was selected through the in-game menus.

## 帧率采样 / Frame timing

数据来自 Android SurfaceFlinger 的实际呈现时间戳，每约 0.5 秒轮询游戏图层，并按时间戳去重。取确认开始后第 24 至 214 秒，两条路径均已进入歌曲，排除前面的加载和结尾的菜单。P99 表示 99% 的相邻呈现帧间隔不超过该值。每种模式测一次。

Frame intervals are consecutive, deduplicated presentation timestamps from the game surface. The measurements cover seconds 24–214 after confirming the song. The loading screen and post-song menus are excluded. Each mode was run once.

| Mode | Frames | FPS | P99 | >50 ms | Max interval |
| --- | ---: | ---: | ---: | ---: | ---: |
| 720p / EXTREME AutoPlay | 11,388 | 59.93 | 24.87 ms | 2 | 82.87 ms |
| 1080p / PV | 11,343 | 59.72 | 24.87 ms | 3 | 99.48 ms |

720p EXTREME 完整结算为 715 COOL、715 连击、PERFECT，达成率 101.21%。AutoPlay 使用临时存档。1080p 纯 MV 播放结束后，游戏显示「重开／返回曲目选择」。

The 720p EXTREME run reached the results screen with 715 COOLs, a 715 combo, PERFECT and 101.21% completion in an isolated AutoPlay save. The 1080p PV completed and showed the replay / return to song selection menu.

720p 档的主场景采用手持配置，Vulkan 使用 Catmull–Rom 双三次过滤呈现到外屏。1080p 档采用主机模式 1×。表中的帧率属于最终屏幕呈现，不能用于推定每个 3D 或后处理通道的尺寸。1080p 的纯 PV 数据只代表该播放模式。此次没有同镜头 iOS 画质对照。

The 720p setting uses the handheld scene profile and bicubic presentation. The 1080p setting uses the docked 1× profile. Display frame times do not establish the resolution of individual geometry or post-processing passes. The 1080p PV figures apply to PV playback. No matched iOS capture was taken in this run.
