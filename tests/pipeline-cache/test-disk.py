"""Run the native disk regression with the NDK header and the macOS C++ toolchain."""
import os
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
cpp = root / "app/src/main/cpp"
ndk = Path(os.environ["ANDROID_NDK_HOME"])
headers = next((ndk / "toolchains/llvm/prebuilt").glob("*/sysroot/usr/include"))
with tempfile.TemporaryDirectory(prefix="pjdv-cache-test-") as tmp:
    work = Path(tmp)
    includes = work / "include"
    includes.mkdir()
    for folder in ("vulkan", "vk_video"):
        (includes / folder).symlink_to(headers / folder, target_is_directory=True)
    executable = work / "test"
    subprocess.run(["c++", "-std=c++17", "-Wall", "-Wextra", "-I", str(includes), "-I", str(cpp),
                    str(cpp / "PipelineDiskCache.cpp"), str(root / "tests/pipeline-cache/disk.cpp"),
                    "-lz", "-o", str(executable)], check=True)
    subprocess.run([executable, work / "cache"], check=True)
