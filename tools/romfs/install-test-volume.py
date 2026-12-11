#!/usr/bin/env python3
"""Transfer one player's own extracted game volume into the debuggable PJDV app."""
import argparse
import pathlib
import re
import shlex
import subprocess
import sys
import tempfile

PKG = "org.pjdv.android"
BASE = "files/GameProgram/"
FINAL = BASE + "game.romfs"

def main():
    p=argparse.ArgumentParser()
    p.add_argument("root",type=pathlib.Path)
    p.add_argument("--adb",required=True)
    p.add_argument("--expected-size",required=True,type=int)
    args=p.parse_args()
    repo=pathlib.Path(__file__).resolve().parents[2]
    def remote(*parts):
        command=shlex.join(["run-as",PKG,*parts])
        return subprocess.check_output([args.adb,"-d","shell","-T","-n",command],text=True).strip()

    if not args.root.is_dir() or args.expected_size <= 0: p.error("Missing volume or size")
    subprocess.run([args.adb,"-d","get-state"],check=True)
    with tempfile.TemporaryDirectory(prefix="pjdv-romfs-transfer-") as classes:
        subprocess.run(["javac","--release","8","-Xlint:-options","-d",classes,
            str(repo/"app/src/main/java/org/pjdv/android/ExtractedRomFs.java"),
            str(repo/"tools/romfs/StreamRomFs.java")],check=True)
        remote("mkdir","-p",BASE)
        temp=remote("mktemp",BASE+".romfs-incoming-XXXXXX")
        if not re.fullmatch(r"files/GameProgram/\.romfs-incoming-[\w]+",temp):
            raise RuntimeError("Unexpected staging path")
        done=False
        try:
            sink=shlex.join(["run-as",PKG,"sh","-c",'cat > "$1"',"write-volume",temp])
            with subprocess.Popen([args.adb,"-d","shell","-T",sink],stdin=subprocess.PIPE) as writer:
                try:
                    with subprocess.Popen(["java","-cp",classes,"org.pjdv.android.StreamRomFs",str(args.root)],
                            stdout=writer.stdin,stderr=subprocess.PIPE,text=True) as source:
                        writer.stdin.close()
                        digest=None
                        for line in source.stderr:
                            print(line,end="",flush=True)
                            if line.startswith("sha256="): digest=line[7:].strip()
                        if source.wait()!=0 or not digest or not re.fullmatch("[0-9a-f]{64}",digest):
                            raise RuntimeError("Incomplete source stream")
                    if writer.wait()!=0: raise RuntimeError("USB volume write failed")
                finally:
                    if writer.stdin and not writer.stdin.closed: writer.stdin.close()
            size=int(remote("stat","-c","%s",temp))
            if size!=args.expected_size: raise RuntimeError(f"Incomplete volume: {size}")
            print("Verifying SHA-256 on the device",flush=True)
            other=remote("sha256sum",temp).split()[0]
            if other!=digest: raise RuntimeError("Device digest differs")
            remote("chmod","400",temp)
            remote("mv","-f",temp,FINAL)
            done=True
            print(f"Installed {size} bytes; SHA-256 {digest}",flush=True)
        finally:
            if not done:
                # Only the private mktemp file from this invocation is disposable.
                try: remote("rm","-f",temp)
                except subprocess.SubprocessError: print("Incomplete staging file retained",file=sys.stderr)

if __name__=="__main__": main()
