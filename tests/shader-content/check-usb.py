"""Stage a test-only DEX, run the Android cache regression and optionally verify real host artifacts."""
import argparse
from pathlib import Path
import re
import subprocess
import sys


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--adb", required=True)
    p.add_argument("--dex", required=True, type=Path, help="DEX jar containing the production cache and both QA classes")
    p.add_argument("translation_args", nargs=argparse.REMAINDER,
                   help="optionally pass -- followed by the ordinary translate-sprite.py arguments")
    args = p.parse_args()
    adb = [args.adb, "-d"]
    remote = subprocess.check_output(adb+["shell","mktemp","-d","/data/local/tmp/pjdv-tier1.XXXXXX"],text=True).strip()
    if not re.fullmatch(r"/data/local/tmp/pjdv-tier1\.[A-Za-z0-9]{6}", remote):
        raise RuntimeError("unexpected temporary directory")
    dex = remote + "/qa.jar"
    try:
        subprocess.run(adb + ["push",str(args.dex),dex], check=True)
        subprocess.run(adb + ["shell","chmod","400",dex], check=True)
        subprocess.run(adb + ["shell","-T","CLASSPATH="+dex,"app_process","/system/bin","CacheRegression",remote],check=True)
        if args.translation_args:
            if args.translation_args[0] != "--":
                raise ValueError("separate translator parameters with --")
            tool = Path(__file__).resolve().parents[2]/"tools/shaders/translate-sprite.py"
            subprocess.run([sys.executable, str(tool), *args.translation_args[1:],
                            "--device-qa", args.adb, dex], check=True)
    finally:
        subprocess.run(adb+["shell","rm","-f",dex], check=True)
        subprocess.run(adb+["shell","rmdir",remote], check=True)


if __name__ == "__main__":
    main()
