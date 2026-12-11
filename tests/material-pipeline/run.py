"""Run the private material probes under the installed PJDV debug app's UID."""
import argparse
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", required=True, type=Path)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--inputs", required=True, type=Path, help="Private scratch directory containing four prepared stages")
    parser.add_argument("--result", type=Path, required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    apk = root / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    adb = [str(args.adb), "-s", args.serial]
    cache = "cache/qa-material-pipeline"
    names = ["skin-vs.spv", "skin-ps.spv", "sprite-vs.spv", "sprite-ps.spv"]
    for name in names:
        if not (args.inputs / name).is_file():
            parser.error(f"Missing private input {name}")
    subprocess.run(adb + ["install", "-r", "-t", str(apk)], check=True)
    subprocess.run(adb + ["shell", "run-as", "org.pjdv.android", "mkdir", "-p", cache], check=True)
    for name in names:
        with (args.inputs / name).open("rb") as stage:
            subprocess.run(adb + ["shell", "-T", "run-as", "org.pjdv.android", "tee", cache + "/" + name],
                           stdin=stage, stdout=subprocess.DEVNULL, check=True)
    result = subprocess.run(adb + ["shell", "am", "instrument", "-w", "-r",
                            "org.pjdv.android.test/org.pjdv.android.qa.MaterialProbeRunner"],
                            capture_output=True, text=True, timeout=45)
    output = result.stdout + result.stderr
    print(output, end="")
    args.result.write_text(output, encoding="utf-8")
    if result.returncode or not {"skinPipeline=VK_SUCCESS", "spritePattern=PASS",
                                 "INSTRUMENTATION_CODE: -1"}.issubset(output.splitlines()):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
