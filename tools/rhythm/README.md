# Ghost Rule rhythm test

The current Android graphics target is a 1280×720 scene at 60 native game updates per second. 1920×1080 at 30 updates per second is a future profile.

## Verify the input chart

The stock v1.0.9 database names `rom/script/pv_266_extreme.dsc` as the EXTREME 9.0 chart for `pv_266`. This offline test reads the privately supplied chart and emits an aggregate profile. The result can identify the exact test input and dense gameplay windows. The parser handles the monotonic, unbranched DSC variant in this fixture and rejects unsupported command lengths, branching, nonmonotonic time and malformed endings. It does not modify the input.

```sh
javac -d "$QA_CLASSES" tools/rhythm/ChartProfile.java
java -cp "$QA_CLASSES" ChartProfile < "$PRIVATE_CHART"
```

On a connected authorized ARM64 phone, the same Java class can be compiled with Android D8 and run under the ADB shell in a private temporary QA directory, with the chart streamed through stdin. This Android check is independent of the app and its normal save space. The D8 test archive only needs the class.

| Stock EXTREME chart measurement | Mac and Xiaomi 15 Ultra |
| --- | --- |
| Source | 73,836 bytes, SHA-256 `c1a0c480d8042ef3a89081af241e939742f4aed98d1bf6e4ee28857207b59613` |
| MUSIC_PLAY to PV_END | 210.000 s |
| TARGET commands / distinct spawn times | 1,006 / 895 |
| First and last spawn relative to MUSIC_PLAY | 8.28571 s / 204.99999 s |
| Densest five-second spawn window (one maximum) | 57.14285–62.14285 s, 57 TARGET commands |

Holds and slide chains are included in the TARGET total. Judgement and combo totals must come from the guest result screen. [DSC command format](https://github.com/Hydr8gon/Project-DS/blob/master/notes.txt)

## In-game acceptance

Run the dedicated Android application and enable test AutoPlay before starting the song. Use an isolated disposable guest save, verify the ordinary save content digest before and after, and test at native 60 with frame generation disabled. The same stock chart should be observed opening in the active game session. Require actual guest judgement events, a fully completed song, and the original result screen before reporting AutoPlay. Confirm every graded hit is COOL and inspect long slides and holds separately.

Record guest-produced frames and actual display-presented frames separately, on the same monotonic clock and within the observed rhythm session. Record P95/P99 intervals, the number over 50 ms and the slowest rolling five seconds. Surface resize, backgrounding and thermal throttling should be recorded in the run. Chart density, screen refresh rate, pre-rendered video, synthetic scenes and launcher counters cannot establish these measurements. The reference Apple implementation applies separate source/display thresholds and requires completed, uninterrupted coverage. [Apple benchmark controller](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/host/pjdv_benchmark.c) · [Apple timing grades](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Sources/SongBenchmark.swift)

In `0.1.0-preview2`, `org.pjdv.android` has no guest chart, judgement or gameplay-present producer. The verified phone-side result currently covers the input chart only.

The Apple v1.0.9 implementation has a host test policy rather than an established retail AutoPlay menu setting. `AutoPlaySession.saveDirectory` first disables the policy, copies the normal save into a fresh `AutoPlay/<UUID>/GuestSave` and enables it only after successful setup. `pjdv_bench_bind_save` verifies the actual mounted directory. The port should bind the equivalent private per-run directory before guest boot. When leaving the test, disable AutoPlay before discarding that directory. The normalized result must be read back from the guest. The Android shell ran the unmodified portable v1.0.9 timing test successfully, including paused, too-early, unknown and nonfinite inputs. It did not start a game process or produce a score. [Test policy](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Runtime/dm/host/pjdv_autoplay.h) · [Save lifetime](https://github.com/HachiMiku39/pjdv_mega39s_ios/blob/c8372a5b45189006e1a868e5536f49ec32a593c2/Sources/GuestRuntime.swift)
