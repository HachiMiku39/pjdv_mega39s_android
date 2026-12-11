# Title graphics checks

The Apple runtime's 720p trace registers a two-image RGBA8 window. The first recorded initialization interval includes 1,032 procedure queries, a device, a queue, and a window. Frame 1 registers 249 shader programs through `nvnProgramSetShadersExt`. The trace aggregates some counters by function, so it does not determine the order of every initialization call.

| Captured Apple frame | Visible content | Sprite programs in that frame |
| --- | --- | --- |
| 535 | Opening advisory | Four `sprite_pctdn` indexed draws |
| 1229 | SEGA logo video | `sprite_pctdn` and `sprite_pct_movie` |
| 2035 | Title prompt | `sprite_pctdn` and `sprite_pct2` |

Frame 535 pass 11219 draws into window image 2 at 1280×720. It also reads a separate 1280×720 RGBA8 scene texture. The advisory's two BC5 atlases measure 2048×1024 and 2048×512 and expose two mip levels. Its vertex stream is 24 bytes per vertex, with three floats for position, four unsigned bytes for color and two floats for UV. The two-UV program uses a 32-byte stride.

## Regression checks

The Android consumer matches a registered VI buffer to a completed NVN window command using its backing allocation and the single queue sequence produced inside the guest's own present call. It checks one 1280×720 RGBA plane, pitch, crop and transforms. For a nonempty producer fence, every syncpoint must belong to an allocated GPU channel and have reached the requested value. The Vulkan compositor must finish reading the frame before the game may reuse the VI slot. If the host queue is full, the same VI buffer remains queued. The Binder regression in `../guest-services/vi-layer.cpp` exercises these checks. See the [native buffer declaration](https://github.com/switchbrew/libnx/blob/master/nx/include/switch/nvidia/graphic_buffer.h) and [queue input declaration](https://github.com/switchbrew/libnx/blob/master/nx/include/switch/display/buffer_producer.h).

- `abi.cpp` tests resolution through the original guest SDK, guest return values, threads, slot ownership and presentation of complete transferred images.
- `clear.cpp` checks command order, nested command lists, partial clears, simultaneous submissions and overlapping texture and counter writes. A live, acquired 1280×720 RGBA8 window texture can reach the compositor when its last complete write was an observed full-color clear and all later operations preserve it. The first two recorded Apple submissions have no draws but include depth clears, counter reports, texture uploads and nested command handles. Unknown dependencies suppress that presentation. A later draw after the black clear at frame 535 suppresses clear-only presentation for that frame.
- `geometry.cpp` tests registered shader identities, owned GPU address ranges, three sprite layouts, signed base vertex and the lifetimes of called and copied command handles. It exercises a copied texture view and sampler descriptor, explicit float register inputs, a 64-byte transform and a bounded packaged atlas. Its memory fixture verifies API decoding.
- `title-shaders.cpp` links the three genuine, privately supplied shader pairs through Vulkan. The vertex declarations match the traced streams. The command below links the six modules prepared by `../sprite-pipeline/prepare.py`, with the external Vulkan headers and loader supplied by the test machine.

```sh
clang++ -std=c++17 -I "$VULKAN_HEADERS" title-shaders.cpp "$VULKAN_LOADER" -o "$PRIVATE_OUTPUT/title-shaders"
"$PRIVATE_OUTPUT/title-shaders" "$PRIVATE_SHADER_CACHE"
```

The Android app observes the SDK's actual shader lookup, memory, descriptor, draw and queue calls. A title-atlas draw targeting an acquired window slot can enter an isolated Vulkan pass when its original indices, vertices, vertex transform, texture bytes, sampler state, shader modules and fragment constants are available. The target shares the game renderer's GPU and queue. Logcat records a successful GPU submission under `PJDVGuestGPU` as `isolatedSpriteDrawSubmitted=1`. The pass outputs the raw material to a private attachment. The live compositor requires a complete guest window submission. Earlier scene passes, GPU updates to texture contents, and the subsequent UI composition still require verification on the actual title. An isolated submission, a linked pipeline and a displayed gameplay frame have separate meanings.
