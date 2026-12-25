"""Stage the release native core for the PJDV Android Gradle source set."""
import argparse
import os
import re
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

parser = argparse.ArgumentParser()
parser.add_argument("build", type=Path)
parser.add_argument("ndk", type=Path)
parser.add_argument("destination", type=Path)
args = parser.parse_args()
toolchains = list((args.ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-readelf"))
if len(toolchains) != 1:
    raise SystemExit("Cannot uniquely identify the NDK host toolchain")
reader = toolchains[0]
strip = reader.with_name("llvm-strip")
ndk_libs = reader.parents[1] / "sysroot/usr/lib/aarch64-linux-android"
core = args.build / "src/android/app/src/main/jni/libyuzu-android.so"
if not core.is_file():
    raise SystemExit(f"Missing core: {core}")


def info(path, option):
    return subprocess.check_output([reader, option, path], text=True)


exports = info(core, "--dyn-syms")
required_symbols = (
    "JNI_OnLoad",
    "Java_org_pjdv_android_GameDisplayBackend_takeOfflineNotice",
    "Java_org_pjdv_android_VisualStyleBackend_configure",
    "Java_org_pjdv_android_VisualStyleBackend_status",
    "Java_org_yuzu_yuzu_1emu_NativeLibrary_run",
    "Java_org_yuzu_yuzu_1emu_NativeLibrary_surfaceChanged",
)
if any(not re.search(r"\b" + name + r"$", exports, re.MULTILINE) for name in required_symbols):
    raise SystemExit("Built library does not export the expected Android session interface")
libraries = {core.name: core}
work = [core]
while work:
    lib = work.pop()
    if "AArch64" not in info(lib, "--file-header"):
        raise SystemExit(f"Incorrect ELF architecture: {lib}")
    segments = [line.split() for line in info(lib, "--program-headers").splitlines()
                if line.lstrip().startswith("LOAD ")]
    if not segments or any(int(row[-1], 0) < 16384 for row in segments):
        raise SystemExit(f"Library is not aligned for Android 16 KiB pages: {lib}")
    for name in re.findall(r"\(NEEDED\).*?\[(.*?)\]", info(lib, "--dynamic")):
        if (ndk_libs / "28" / name).is_file() or name in libraries:
            continue
        if name == "libc++_shared.so":
            dependency = ndk_libs / name
        else:
            matches = list(args.build.rglob(name))
            if len(matches) != 1:
                raise SystemExit(f"Unresolved dependency {name} for {lib.name}")
            dependency = matches[0]
        libraries[name] = dependency
        work.append(dependency)
args.destination.mkdir(parents=True, exist_ok=True)
with TemporaryDirectory(dir=args.destination.parent) as temporary:
    staged = Path(temporary)
    for name, lib in libraries.items():
        subprocess.run([strip, "--strip-unneeded", "-o", staged / name, lib], check=True)
    for name in libraries:
        os.replace(staged / name, args.destination / name)
        print(f"Staged {args.destination / name}")
