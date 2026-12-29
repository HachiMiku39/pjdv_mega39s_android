# Android preview16 · 双包验证 / Pair checks

在 Mac 的 JVM 上使用应用的安装、合并、校验和存档规划代码。两份歌曲 ZIP 和十二份已适配的资源目录构成 91 对。三个 Leo/need 样本单独计数。每对按两种顺序分别启用，合计 182 次。没有采集用户存档。

The host JVM ran the app's installer, composition, verification and profile planning code on two song ZIPs and twelve prepared folders. Three Leo/need samples are counted separately. Each of the 91 pairs was enabled in both orders for 182 trials. No player saves were used.

- **✓ 87**　双向启用后，挂载校验通过且组合存档标识一致。Both orders passed mount verification and produced the same profile ID.
- **× 4**　两个顺序均报告冲突，先启用的包保持启用。Both orders reported a conflict. The first pack stayed enabled.
- 结果只适用于下表样本。未覆盖 Android 真机、视频转码、实际演奏、成绩写盘或任意多包组合。These results apply only to the samples listed. Device playback, video transcoding, score writes and arbitrary larger sets were outside this check.

## 样本 / Samples

| ID | Mod |
| --- | --- |
| D21 | GoogleSans-ElectricAngel-zh-Hans.zip |
| D22 | Electric Angel |
| R01 | Racing Miku 2024 Ver. |
| R02 | Leo/need Module Pack |
| R03 | Leo/need Module Pack |
| R09 | Kimagure Mercy Miku Module |
| R15 | Leo/need Module Pack |
| R16 | MORE MORE JUMP! Module Pack |
| R17 | Sekai Mini Pack 6 |
| R20 | Sekai Mini Pack 7 |
| R22 | Vivid BAD SQUAD Module Pack |
| R23 | Sekai Anniversary Module Pack |
| R25 | Virtual Singer Miku ( Sekai Miku ) |
| R26 | Nightcord at 25-00 Module Pack |

## 组合 / Pairs

| | D21 | D22 | R01 | R02 | R03 | R09 | R15 | R16 | R17 | R20 | R22 | R23 | R25 | R26 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| D21 | — | × | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| D22 | × | — | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| R01 | ✓ | ✓ | — | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| R02 | ✓ | ✓ | ✓ | — | ✓ | ✓ | ✓ | ✓ | × | ✓ | ✓ | ✓ | ✓ | ✓ |
| R03 | ✓ | ✓ | ✓ | ✓ | — | ✓ | ✓ | ✓ | × | ✓ | ✓ | ✓ | ✓ | ✓ |
| R09 | ✓ | ✓ | ✓ | ✓ | ✓ | — | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| R15 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | — | ✓ | × | ✓ | ✓ | ✓ | ✓ | ✓ |
| R16 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | — | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| R17 | ✓ | ✓ | ✓ | × | × | ✓ | × | ✓ | — | ✓ | ✓ | ✓ | ✓ | ✓ |
| R20 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | — | ✓ | ✓ | ✓ | ✓ |
| R22 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | — | ✓ | ✓ | ✓ |
| R23 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | — | ✓ | ✓ |
| R25 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | — | ✓ |
| R26 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | — |

## 首个冲突项 / First reported overlap

| A | B | A → B | B → A |
| --- | --- | --- | --- |
| D21 | D22 | `rom_ps4/rom/gm_pv_list_tbl.farc:pv_1` | `rom_ps4/rom/gm_pv_list_tbl.farc:pv_1` |
| R02 | R17 | `rom_switch/rom/objset/tenitm000.farc` | `rom_switch/rom/objset/tenitm000.farc` |
| R03 | R17 | `rom_switch/rom/objset/tenitm000.farc` | `rom_switch/rom/objset/tenitm000.farc` |
| R15 | R17 | `rom_switch/rom/objset/tenitm000.farc` | `rom_switch/rom/objset/tenitm000.farc` |

## 回归 / Regression

在 Mac 上运行 `bash tests/mod-archives/run.sh` 可使用合成资源复测三包组合、倒序、冲突、中断恢复和压缩格式。实包由测试者本地提供，仓库和安装包均不分发样本。

On Mac, run `bash tests/mod-archives/run.sh` for synthetic tests covering three-pack composition, reversed selection, conflicts, interrupted updates and archive handling. The real samples were supplied locally and are excluded from the repository and installers.
