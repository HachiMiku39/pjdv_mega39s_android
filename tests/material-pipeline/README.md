# Private Android material test

The instrumentation runner targets the installed debug build of `org.pjdv.android`. It checks both the process name and UID before calling Vulkan through JNI. Its native library is included exclusively in the instrumentation APK. The original shader binaries remain in a private QA directory and the debug app's cache. Neither APK contains these binaries.

## Reproduce on a device

Use the project's Android NDK 28.2.13676358 and the four locally prepared SPIR-V files. Their hashes are checked before driver compilation. Building the instrumentation requires a macOS or Linux NDK host. Install the signed PJDV debug APK on the device once. The test briefly restarts its process.

```sh
./gradlew --offline :app:assembleDebugAndroidTest
for material in sprite skin; do
    python3 tests/sprite-pipeline/prepare.py --material "$material" \
        --map "$SHADER_MAP" --cache "$PRIVATE_SPIRV" \
        --tools "$NDK_SHADER_TOOLS" --out "$PRIVATE_QA_DIR"
done
python3 tests/material-pipeline/run.py --adb "$ADB" --serial "$DEVICE_SERIAL" \
    --inputs "$PRIVATE_QA_DIR" --result "$PRIVATE_QA_DIR/instrumentation.txt"
```

## What the two checks cover

* **Face material compilation.** The `skin_defaults` vertex and fragment pair is associated with a 5,961-index face draw in Ghost Rule. The reference is frame 4303, pass 97885, in the private 720p Mac capture. The Vulkan probe uses a 1280×720 viewport, two RGBA16F color attachments and D32 depth. The capture logs vertex declarations 0 through 5. The shader's additional inputs 6 and 7 receive explicit float4 declarations for pipeline linkage. The probe does not bind a face mesh, material textures, or real draw-time constants, and submits zero skin draws.
* **Sprite colors.** The `sprite_pc` vertex and fragment pair draws an authored test pattern into a 64×64 RGBA8 target. Readback checks all 4,096 pixels, including the cleared border, individual RGB channels and alpha. The probe also queries optimal-tiling support for the original face material's BC1 diffuse and BC5 normal formats.

On the Xiaomi 15 Ultra with Adreno 830 driver 2150760523, the face pipeline linked with a 27,406-byte Vulkan cache, the four format checks passed, and the sprite test recorded zero mismatches. Character appearance, stage lighting, song playback and game FPS require frames produced by the live game runtime.
