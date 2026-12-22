# Android Mod archive checks

Run `bash tests/mod-archives/run.sh` from the project root on Apple Silicon with JDK 21, Python 3 and Xcode command line tools. It builds the same JNI bridge as the APK with the Darwin libarchive configuration, enables JNI checks, and runs the existing folder and ZIP suites plus 33 archive checks. The Java heap limit is 48 MiB. Native allocations are outside that limit. Generated files stay in a new directory under `build/`.

The fixtures use synthetic resources and compressed samples from [libarchive](../../third_party/ModRAR/README.md). Tests cover short reads, mislabeled downloads, RAR4, RAR5, Unicode paths, damaged data, wrong titles, Windows dependencies, path conflicts and rollback after an interrupted read. The fixtures exercise the installer only. They contain no playable song or model.

For Android, copy the desired fixtures to Downloads in a test profile, open **Mods → ZIP / RAR** and choose Compressed5.rar, Compressed4.rar and Unicode.rar. Check that the active count increases by three. Select Corrupt5.rar, Split4.rar and Plugin.rar in turn. Confirm that each shows an error and that no existing entry disappears. Restart and select **Verify**. Use **Browse GameBanana** to check the [Mega Mix+ Mods listing](https://gamebanana.com/mods/games/16522). A complete website download requires a separate check with a compatible author's archive.
