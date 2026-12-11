# ARM64 bootstrap

The Android app loads title-matched ExeFS files into an ARM64 CPU inside its own process. The app reads NSO segments from the selected files, verifies optional segment SHA-256 values, decompresses LZ4 data and initializes registers from the main-thread settings in `main.npdm`. The runtime records a guest PC and a stop reason. CPU startup, host shader warmup and playable game frames are separate milestones.

## Preview4 foreground execution

The Android launcher opens its own 16:9 game surface, restores the imported program and passes the read-only game volume into the same ARM64 process. The guest initializes through its original loader. Entry counters watch the resolved `nnMain` and `nvnBootstrapLoader` addresses. The GPU counter increments only after presenting a submitted game window image. The application keeps the display active during a foreground run, pauses the guest on focus loss and provides a return action. A headless probe retains its startup budget.

Each guest thread has its own CPU and floating-point register context, stack and TLS. Events share state across duplicated handles. Waiting threads retain their synchronization objects until completion. FSP reads only the selected RomFS, with bounded copies into writable guest memory. Domain-session clones share service objects and close independently. The renderer uses Android Vulkan. The Apple port provides a working comparison for the original startup order and NVN behavior. Eden was read as a reference for Horizon services. [Apple project](https://github.com/HachiMiku39/pjdv_mega39s_ios) · [Eden source revision](https://github.com/eden-emulator/mirror/tree/58c1e20ee58efa3900ba616207d460886214480b) · [libnx filesystem interfaces](https://github.com/switchbrew/libnx/blob/master/nx/source/services/fs.c).

## Building

Run `python3 tools/guest-bootstrap/prepare.py --sdk "$ANDROID_HOME" --work /path/without/spaces` from the project with Python 3.9 or later, Android NDK 28.2.13676358 and Android SDK CMake 3.22.1. The script checks exact source digests and builds only the AArch64 target. Native build products and downloaded source stay outside the checkout. To build offline, supply `--unicorn-archive` for the original PyPI source archive and `--lz4-dir` for the three original LZ4 upstream files. The default output is the sibling `PJDV-Android-Tools/guest-unicorn`. For another location, use `--out` and set `PJDV_GUEST_DEPS` to that directory before the first Gradle configure.

The engine is Unicorn 2.1.4 (GPLv2). The library incorporates QEMU components with their own notices. LZ4 1.10.0 uses the upstream BSD two-clause license. Corresponding source is pinned by SHA-256 in `prepare.py`; the source archive, build instructions and APK notices should be retained alongside any distribution. The APK includes license texts and author credits under `assets/licenses/`. [Unicorn tagged source](https://github.com/unicorn-engine/unicorn/tree/2.1.4) · [Unicorn 2.1.4 source archive](https://pypi.org/project/unicorn/2.1.4/#files) · [LZ4 tagged source](https://github.com/lz4/lz4/tree/v1.10.0)

## Startup boundary

The bootstrap maps text, read-only data, writable data, main stack and TLS in a 39-bit guest address space. BSS pages are allocated when first touched. A recognized zero-fill loop clears any existing backing while preserving unallocated zero pages. An ELF string-hash loop uses the read-only symbol data to evaluate hash prefixes. Each optimization leaves the final loop iteration and its flags to the original instructions. Both are enabled only for the verified DIVA `rtld` file (SHA-256 `15bc8ea67f381a95ad0c9f3e0f7fc4c8af2164bd2d0582cbfacc8f106fdcd99e`). A different loader requires independent validation.

Headless probes and foreground startup before `nnMain` have a wall-clock and instruction budget. The instruction counter counts entries into original guest instructions, including calls made by guest-created threads. The separate bulk-zero counter counts bytes. The two fast paths are disabled after creating a second thread or establishing a memory alias. Unimplemented system calls retain the original guest PC and stop reason. [libnx ARM64 SVC wrappers](https://github.com/switchbrew/libnx/blob/master/nx/source/kernel/svc.s)

The process service allowlist is read from the ACI and checked against the ACID in the supplied NPDM. For the verified game this permits `pctl` and returns the Horizon `sm::NotAllowed` result for `pctl:s`. The launcher creates an offline player identifier on first use and stores it in the app's private preferences. The game obtains the identifier through the normal preselected-user launch parameter and uses it to open its save. The title's base and update control metadata both specify a required startup user and an unlocked account switch. The host uses the data volume's real RomFS directory and file hash tables to open content by name. [libnx account startup](https://github.com/switchbrew/libnx/blob/master/nx/source/services/acc.c) · [Service manager result codes](https://github.com/Atmosphere-NX/Atmosphere/blob/master/libraries/libvapours/include/vapours/results/sm_results.hpp)

`tests/guest-bootstrap/semantics.cpp` covers the two optimized loops using synthetic data, including already-written and never-allocated BSS pages. `BootstrapRegression.java` provides an additional opt-in end-to-end test on a local JP ExeFS. See `tests/guest-bootstrap/run-macos.sh` for the host test entry point. These tests generate no game fixtures.

To run the host checks with a local macOS arm64 `libunicorn.a` from the same upstream version, set `PJDV_HOST_QA` to an external scratch directory and `PJDV_HOST_UNICORN` to the archive path, then execute `sh tests/guest-bootstrap/run-macos.sh`. Optionally append directories containing your own extracted JP base/updated ExeFS. To exercise the resource and offline-player path with an existing raw image, also set `PJDV_HOST_ROMFS` to that image. The runner opens the image read-only and allocates a temporary player save directory inside the test output. Each source remains read-only and each Java test closes its streams. The Android CPU library in `PJDV_GUEST_DEPS` supplies headers, not the host archive.

## Earlier single-thread regression · 2026-12-10

The same production Java/JNI source was compiled for the Mac host with native Unicorn 2.1.4 and run against two local ExeFS directories. Both used the original NPDM main-thread configuration (2 MiB stack, priority 44, core 0). Each full case executed six ARM64 modules in the order `rtld`, `main`, `subsdk0`, `subsdk1`, `subsdk2`, `sdk`.

| Input | Outcome | Instructions entered | Bytes zeroed through sparse optimization |
| --- | --- | ---: | ---: |
| JP base | `sm::GetService("apm")` reached in `subsdk2`; performance service unavailable | 30,031,350 | 199,571,456 |
| JP v1.0.9 | Same service and SDK call site | 29,381,675 | 3,187,393,536 |
| `rtld` alone | Unresolved entry, 10 memory queries and 3 debug messages | 4,829 | 0 |

Synthetic regressions covered SysV hash prefixes across a 4 KiB boundary, a cache hit on immutable input, zeroing previously written and untouched BSS pages, an unchanged prefix guard byte, original instructions for a nonzero vector fill, and a single-thread signal that clears a valid key while rejecting unaligned, read-only and unmapped keys. Malformed NSO input, duplicate module names, and misaligned stack sizes all produced input errors. The dependency build was repeated in an empty external directory with macOS system Python 3.9.6, verified offline inputs, Android NDK 28.2.13676358 and CMake 3.22.1.

## Multithreaded regression · 2026-12-10

| Configuration | Result |
| --- | --- |
| JP base, ExeFS only, no RomFS or offline player | Two guest threads, 51 completed IPC calls, application called `svcBreak` after reporting its termination result |
| JP v1.0.9, same inputs | Same two threads, IPC count and termination path |
| JP v1.0.9, complete local resource view and offline test player | Reached `nnMain`, opened the process RomFS, consumed the 136-byte preselected-player parameter, opened the matching account save, then requested 3.75 MiB of transfer memory |
| JP v1.0.9, full local volume after transfer-memory support | The game created its AM copyright overlay, selected its language, initialized the application GPU driver and opened its handheld VI layer. The real SDK entered `nvnBootstrapLoader` and queried the GPU. This check also observed six reads from the mounted game volume totaling 590,400 bytes. |
| Synthetic storage and service wire tests | Verified in-bounds file data, path rejection, hash chain failures, read-only memory, domain IDs, three-byte focus parameters, and one-time consumption of launch data |

The active test image exposes the original extracted tree as a read-only byte view. The host probe opens requested bytes from the source files. The Android device uses a file descriptor. These startup checkpoints do not measure song playback or screen frame rate.
