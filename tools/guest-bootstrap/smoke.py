#!/usr/bin/env python3
"""Exercise the standalone app's guest-start button on an authorized USB device."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "org.pjdv.android"
ACTIVITY = PACKAGE + "/.MainActivity"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--check-return", action="store_true",
                        help="Exit an active game startup, verify the launcher returns, then start again.")
    parser.add_argument("--require-present", action="store_true", help="Fail unless the original game presents a complete image.")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)

    def adb(*parts):
        return subprocess.run([args.adb, "-d", *parts], check=True, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, timeout=30).stdout

    def shell(*parts):
        return adb("shell", *parts).decode().strip()

    def foreground():
        activity = shell("dumpsys", "activity", "activities")
        return any(ACTIVITY in line and ("topResumedActivity" in line or "mResumedActivity" in line)
                   for line in activity.splitlines())

    # Restart only our local development application. Scope the log to the new process and launch time.
    start_time = shell("date", "+%m-%d_%H:%M:%S").replace("_", " ") + ".000"
    shell("am", "start", "-S", "-W", "-n", ACTIVITY)
    for _ in range(75):
        pid = shell("pidof", PACKAGE)
        if pid.isdigit() and foreground():
            break
        time.sleep(.2)
    else:
        raise RuntimeError("PJDV is not the foreground application")
    proc = shell("run-as", PACKAGE, "cat", f"/proc/{pid}/cmdline").rstrip("\x00")
    if proc != PACKAGE:
        raise RuntimeError("Unexpected application process")

    def find_button(tag):
        for _ in range(5):
            data = adb("exec-out", "uiautomator", "dump", "/dev/tty")
            begin, end = data.find(b"<?xml"), data.rfind(b"</hierarchy>")
            if begin < 0 or end <= begin:
                continue
            tree = ET.fromstring(data[begin:end + len(b"</hierarchy>")])
            button = next((n for n in tree.iter("node") if n.get("package") == PACKAGE
                           and n.get("resource-id") == tag and n.get("enabled") == "true"), None)
            if button is not None:
                return button
        raise RuntimeError("Control not found in the PJDV foreground: " + tag)

    def tap(tag):
        left, top, right, bottom = map(int, re.findall(r"-?\d+", find_button(tag).get("bounds")))
        shell("input", "tap", str((left + right)//2), str((top + bottom)//2))

    def start_guest():
        for attempt in range(2):
            tap("pjdv_guest_start")
            for _ in range(30):
                log = adb("logcat", "-d", "--pid", pid, "-T", start_time, "-s", "PJDVGuest:I").decode()
                if "guestSurface=attached" in log:
                    return
                time.sleep(.1)
            if not foreground() or shell("pidof", PACKAGE) != pid:
                break
        raise RuntimeError("The application's game surface was not attached after pressing Start")

    start_guest()
    if args.check_return:
        shell("input", "keyevent", "KEYCODE_BACK")
        find_button("pjdv_guest_start")
        if not foreground() or shell("pidof", PACKAGE) != pid:
            raise RuntimeError("The game did not return to the same launcher process")
        start_time = shell("date", "+%m-%d_%H:%M:%S").replace("_", " ") + ".000"
        start_guest()

    deadline = time.monotonic() + 90
    presented = None
    while time.monotonic() < deadline:
        log = adb("logcat", "-d", "--pid", pid, "-T", start_time, "-v", "threadtime", "PJDVGuest:I",
                  "PJDVGuestGPU:I", "AndroidRuntime:E", "*:S").decode()
        if "FATAL EXCEPTION" in log or shell("pidof", PACKAGE) != pid:
            raise RuntimeError("PJDV crashed or its process was replaced")
        entries = [line for line in re.findall(r"PJDVGuest:\s+(entry=rtld .+)", log)
                   if "stop=stopped_by_player" not in line]
        presented = re.search(r"firstGameImagePresented run=(\d+) slot=(\d+)", log)
        if entries or presented:
            break
        time.sleep(.3)
    else:
        raise RuntimeError("The in-process guest did not report a startup result")
    if not foreground():
        raise RuntimeError("PJDV lost the foreground during guest startup")
    fields = dict(item.split("=", 1) for item in entries[-1].split()) if entries else {}
    if not presented and (int(fields["instructions"]) <= 0 or int(fields["modules"]) < 2):
        raise RuntimeError("The app did not execute the imported guest")
    report = {"scope": "guest_startup", "process": proc, "pid": int(pid), "activity": ACTIVITY, "launcherReturnChecked": args.check_return, "startup": fields,
              "firstPresentedImage": {"run": int(presented[1]), "slot": int(presented[2])} if presented else None}
    (args.out/"startup.json").write_text(json.dumps(report, indent=2) + "\n")
    (args.out/"startup.log").write_text(log)
    (args.out/"startup.png").write_bytes(adb("exec-out", "screencap", "-p"))
    print(json.dumps(report))
    if args.require_present and not presented:
        raise RuntimeError("The guest stopped before presenting a complete image")


if __name__ == "__main__":
    main()
