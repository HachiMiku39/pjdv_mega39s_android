# Android ExeFS integrity check

This USB diagnostic streams extracted `main.npdm`, `rtld`, and `main` through a background Android shell process. Android parses NPDM and NSO, decodes LZ4 blocks using the NDK, and hashes each decoded segment and the whole input file. It checks declared NSO digests when present. For uncompressed segments the host independently reads and hashes the original range. NPDM results identify the application via ACI0 and check it against the ACID title range. Signature authenticity and guest execution are outside this test.

The phone receives a read-only DEX file and native decoder in a new shell-private temporary directory. Game bytes travel over stdin. The utility cleans up its own two files on completion. Each segment has a 32 MiB bound, each module has a 128 MiB bound, and BSS contributes zero allocated bytes. This tool is independent of the distributed application.

## Run

Use JDK 21, Python 3.9+, Android SDK 35 with Build Tools 35.0.0, NDK r28c, and the `lib/` directory from [LZ4 v1.10.0](https://github.com/lz4/lz4/tree/v1.10.0/lib) including its BSD 2-Clause license. The build verifies the upstream source hashes and writes a copy of its license next to the decoder.

```sh
sh tools/exefs/build-probe.sh "$ANDROID_HOME" "$ANDROID_NDK_HOME" "$LZ4_SOURCE/lib" "$QA_OUT"
python3 tools/exefs/check-usb.py --adb "$ANDROID_HOME/platform-tools/adb" \
  --tools "$QA_OUT" --expect-title 0100F3100DA46000 \
  "/path/to/base/ExeFS" "/path/to/update/ExeFS"
```

Run without ExeFS directories to exercise the synthetic valid file and corruption regressions. The CLI checks the selected USB device by default, or accepts `--serial`. Every completed module reports file and virtual offsets, stored and decoded bytes, compression, digest status, and SHA-256. A missing digest in the source is reported as `header_absent`. A rejected module exits with an error.

## Xiaomi 15 Ultra, 2026-12-10

Both NPDM files identified `0100F3100DA46000`. The base `main` and both `rtld` files supplied nine compressed segments in total. All nine matched the digests from their NSO headers. The v1.0.9 update `main` supplied three plain segments with no embedded digests. Their hashes matched independent host-side reads. All six complete file hashes matched, and all five synthetic checks passed. The update main declared 3,184,666,920 BSS bytes. The check read that value as a virtual extent.
