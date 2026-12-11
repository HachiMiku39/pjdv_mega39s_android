#!/usr/bin/env python3
"""Exercise the production JNI worker and real Vulkan presentation using an emulator-only fault APK."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
from xml.etree import ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP_ID = "org.pjdv.android.qa.vkrecovery"
ANDROID = "{http://schemas.android.com/apk/res/android}"
WRAPS = ("vkCreateDevice", "vkCreateSwapchainKHR", "vkAcquireNextImageKHR", "vkQueuePresentKHR", "vkDeviceWaitIdle", "vkWaitForFences")


def make_project(target):
    for name in ("gradle", "gradlew", "gradlew.bat", "gradle.properties", "settings.gradle.kts", "build.gradle.kts", "app"):
        src, dst = ROOT / name, target / name
        if src.is_dir():
            shutil.copytree(src, dst, ignore=shutil.ignore_patterns("build", ".cxx", "._*", ".DS_Store"))
        else:
            shutil.copy2(src, dst)
    config = target / "app/build.gradle.kts"
    text = config.read_text()
    key = 'applicationId = "org.pjdv.android"'
    assert text.count(key) == 1, "Verify the private application ID before installing"
    config.write_text(text.replace(key, f'applicationId = "{APP_ID}"'))
    main = target / "app/src/main"
    shutil.copy2(ROOT / "tests/vk-recovery/faults.cpp", main / "cpp")
    shutil.copy2(ROOT / "tests/vk-recovery/RecoveryActivity.kt", main / "java/org/pjdv/android")
    with (main / "cpp/CMakeLists.txt").open("a") as build:
        build.write('\ntarget_sources(pjdv_preview PRIVATE faults.cpp)\n')
        build.write('target_link_options(pjdv_preview PRIVATE ' + ' '.join('-Wl,--wrap='+symbol for symbol in WRAPS) + ')\n')
    manifest = main / "AndroidManifest.xml"
    doc = ET.parse(manifest)
    ET.SubElement(doc.getroot().find("application"), "activity", {
        ANDROID + "name": "org.pjdv.android.RecoveryActivity", ANDROID + "exported": "true"})
    ET.register_namespace("android", ANDROID[1:-1])
    doc.write(manifest, encoding="utf-8", xml_declaration=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", required=True, type=Path, help="New evidence directory")
    args = parser.parse_args()
    if not args.serial.startswith("emulator-"):
        parser.error("Use an emulator serial")
    sdk = Path(os.environ["ANDROID_HOME"]).resolve(strict=True)
    adb = [sdk / "platform-tools/adb", "-s", args.serial]
    def device(*cmd):
        return subprocess.check_output([*adb, *cmd], text=True).strip()
    if device("shell", "getprop", "ro.kernel.qemu") != "1" and device("shell","getprop","ro.boot.qemu") != "1":
        parser.error("Device is not an Android emulator")
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(dir=out) as temp:
        project = Path(temp)
        make_project(project)
        env = os.environ.copy()
        env.setdefault("PJDV_GUEST_DEPS", str(ROOT.parent / "PJDV-Android-Tools/guest-unicorn"))
        with (out / "build.log").open("w") as log:
            subprocess.run([project / "gradlew", ":app:assembleDebug", "--console=plain"], cwd=project, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
        device("install", "-r", str(project / "app/build/outputs/apk/debug/app-debug.apk"))
        try:
            device("shell", "am", "force-stop", APP_ID)
            device("shell", "am", "start", "-W", "-n", APP_ID + "/org.pjdv.android.RecoveryActivity")
            pid = device("shell", "pidof", APP_ID)
            deadline = time.monotonic() + 90
            while True:
                log = device("logcat", "-d", "--pid=" + pid, "-s", "PJDVFaultQA:I", "PJDVPreview:I", "PJDVValidation:W", "AndroidRuntime:E")
                if "presented=40" in log or time.monotonic() >= deadline:
                    break
                time.sleep(1)
            (out / "recovery.log").write_text(log + "\n")
            required = ("inject acquire OUT_OF_DATE", "create swap=2 device=1", "inject present OUT_OF_DATE",
                        "inject drain DEVICE_LOST", "create swap=3 device=2", "inject fence DEVICE_LOST",
                        "presented=40 devices=3 swaps=4")
            for marker in required:
                if marker not in log:
                    raise SystemExit("FAIL missing " + marker + "; see " + str(out / "recovery.log"))
            if "FATAL EXCEPTION" in log or "E PJDVValidation" in log:
                raise SystemExit("FAIL Android/Vulkan error; see " + str(out / "recovery.log"))
            print("PASS: swap-only recovery, device loss during drain and device loss during draw; 40 presentations")
        finally:
            device("shell", "am", "force-stop", APP_ID)
            device("uninstall", APP_ID)


if __name__ == "__main__":
    main()
