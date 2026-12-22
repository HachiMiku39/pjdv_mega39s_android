#!/usr/bin/env python3
"""PJDV M39 preview13. Standard library only. No device-side commands that write."""
import argparse
import json
import math
from pathlib import Path
import random
import re
import shlex
import subprocess
import sys
import time

NS = 1_000_000_000
LEFT, RIGHT = 24 * NS, 214 * NS
LIMIT = 2**63 - 1
PROFILE = dict(schema=1, profile="ghost-rule-extreme-v1", selection="operator",
               song="Ghost Rule", difficulty="EXTREME", mode="rhythm", autoplay=True,
               mods=False, outfit="default", language="ja", scale=1, target_fps=60, window_s=[24, 214],
               surface_px=[1920, 1080])
PACKAGES = ("org.pjdv.android.bench", "org.pjdv.android")
LABELS = {"xiaomi15u": "Xiaomi 15 Ultra", "fold7": "Galaxy Z Fold7",
          "redmi-pad-mini": "Redmi Pad Mini"}
PANELS = ("single", "cover", "inner")
HERE = Path(__file__).resolve().parent


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def layers(text, package=PACKAGES[0]):
    # Match the actual AutoPlay SurfaceView, not its container, launcher or regular game.
    pattern = re.compile(
        r"^(?:RequestedLayerState\{)?((?:[0-9a-fA-F]{1,16}\s+)?SurfaceView\[" + re.escape(package) + "/"
        r"(?:org\.pjdv\.android\.|\.?)EdenTestActivity\]\(BLAST\)#\d+)(?:\s|\}|$)")
    return {m[1] for line in text.splitlines() if (m := pattern.match(line.strip()))}


def latency(text):
    lines = text.strip().splitlines()
    require(lines and lines[0].isdecimal() and int(lines[0]) > 0,
            "SurfaceFlinger latency unavailable, denied or malformed")
    rows = set()
    for line in lines[1:]:
        fields = line.split()
        if len(fields) == 3 and all(v.isdecimal() for v in fields):
            actual = int(fields[1])
            if 0 < actual < LIMIT:
                rows.add(actual)
    return rows


class History:
    """An unbridged ring-buffer gap is missing evidence, not a long frame."""
    def __init__(self, start):
        self.start = start
        self.frames = set()
        self.previous = set()
        self.problems = set()

    def feed(self, text):
        batch = {stamp - self.start for stamp in latency(text)}
        if not batch:
            return
        if self.previous and not self.previous.intersection(batch):
            if max(self.previous) < RIGHT and min(batch) >= LEFT:
                self.problems.add("history-gap")
        if not self.previous and min(batch) > LEFT:
            self.problems.add("late-collector")
        self.previous = batch
        self.frames.update(t for t in batch if LEFT <= t < RIGHT)


def percentile(ordered, p):
    return ordered[(len(ordered) * p + 99) // 100 - 1]


def stats(times, problems):
    bad = set(problems)
    if len(times) < 2 or times[0] > LEFT + NS // 4 or times[-1] < RIGHT - NS // 4:
        bad.add("incomplete-window")
    if bad:
        return {"frames": len(times), "problems": sorted(bad)}
    gaps = sorted(b - a for a, b in zip(times, times[1:]))
    return dict(frames=len(times), problems=[], fps=len(gaps) * NS / (times[-1] - times[0]),
                p95=percentile(gaps, 95) / 1e6, p99=percentile(gaps, 99) / 1e6,
                over50=sum(g > 50_000_000 for g in gaps), maximum=max(gaps) / 1e6)


def check_profile(raw):
    for k, expected in PROFILE.items():
        require(type(raw.get(k)) is type(expected) and raw[k] == expected, "workload mismatch: " + k)
    require(raw.get("render_px") in ([1280, 720], [1920, 1080]), "unknown render profile")
    require(raw.get("filter") == ("catmull-rom" if raw["render_px"][1] == 720 else "bilinear"),
            "filter mismatch")
    for k in ("display_px", "viewport_px"):
        pair = raw.get(k)
        require(isinstance(pair, list) and len(pair) == 2 and
                all(type(v) is int and 0 < v <= 32768 for v in pair), "bad " + k)
    require(raw.get("panel") in PANELS, "unknown panel")
    require(isinstance(raw.get("model"), str) and 0 < len(raw["model"]) <= 80, "missing model")
    require(raw["model"].upper().startswith("SM-F966") == (raw["panel"] in ("cover", "inner")),
            "model and panel disagree")
    width, height = raw["display_px"]
    ratio = max(width, height) / min(width, height)
    if raw["panel"] == "inner":
        require(ratio < 1.6, "inner display aspect mismatch")
    if raw["panel"] == "cover":
        require(ratio >= 2, "cover display aspect mismatch")
    require(raw.get("app") in ("0.1.0-preview13", "0.1.0-preview12", "0.1.0-preview11", "0.1.0-preview10", "0.1.0-preview9-bench1"), "wrong APK build")


def device_match(meta, label, panel, height):
    check_profile(meta)
    require(meta["panel"] == panel and meta["render_px"][1] == height, "panel or quality mismatch")
    require(label in LABELS and (label == "fold7") == (panel != "single"),
            "device label and panel disagree")
    # Keep the raw model visible: regional aliases must not silently rename hardware.
    model = meta["model"].upper()
    if model.startswith("25079RPD"):
        require(label == "redmi-pad-mini", "tablet label mismatch")
    if model.startswith("25010PN30"):
        require(label == "xiaomi15u", "phone label mismatch")


def clean_run(raw):
    """Whitelist fields. No serial, paths, file contents, boot clock, PID or arbitrary log fields."""
    check_profile(raw)
    source = raw.get("source")
    require(source in ("vulkan", "surfaceflinger", "synthetic"), "unknown data source")
    require(raw.get("synthetic") is (source == "synthetic"), "inconsistent provenance")
    meta = {k: raw[k] for k in (*PROFILE, "app", "model", "render_px", "filter", "panel",
                                "viewport_px", "display_px", "source", "synthetic")}
    if "device" in raw:
        device_match(raw, raw["device"], raw["panel"], raw["render_px"][1])
        meta["device"] = raw["device"]
    times = raw.get("times_ns")
    require(isinstance(times, list) and len(times) <= 32768 and
            all(type(t) is int and LEFT <= t < RIGHT for t in times), "bad relative timestamps")
    times = sorted(set(times))
    problems = raw.get("problems")
    require(isinstance(problems, list) and all(p in (
        "no-complete-vulkan-history", "history-gap", "incomplete-window", "late-collector",
        "layer-changed", "no-surface-feedback", "collector-interrupted") for p in problems),
        "bad diagnostics")
    meta["times_ns"] = times
    meta["problems"] = stats(times, problems)["problems"]
    telem = raw.get("telemetry")
    require(isinstance(telem, list) and len(telem) <= 1000, "bad telemetry")
    meta["telemetry"] = []
    for point in telem:
        item = {}
        for k, lo, hi in (("s", 24, 214), ("battery_c", -40, 121), ("rss_mib", 0, 1_000_000)):
            value = point.get(k)
            require((value is None and k != "s") or
                    (type(value) in (int, float) and lo <= value < hi), "bad sensor: " + k)
            item[k] = value
        plugged = point.get("plugged")
        require(plugged is None or type(plugged) is bool, "bad charging state")
        item["plugged"] = plugged
        meta["telemetry"].append(item)
    meta["telemetry"].sort(key=lambda item: item["s"])
    if "diagnostics" in raw:
        diag_raw = raw["diagnostics"]
        require(isinstance(diag_raw, dict), "bad diagnostics object")
        diag = {}
        for k in ("requested_hz", "main_frames", "extra_note_frames", "dropped_meta_count"):
            if k in diag_raw:
                v = diag_raw[k]
                require(type(v) is int and v >= 0, "bad diagnostic: " + k)
                diag[k] = v
        for k in ("display_mode_hz", "start_display_mode_hz"):
            if k in diag_raw:
                v = diag_raw[k]
                require(type(v) in (int, float) and math.isfinite(v) and 0 <= v <= 1000,
                        "bad diagnostic: " + k)
                diag[k] = float(v)
        for k in ("swapchain_changed", "timing_ext", "timing_failed"):
            if k in diag_raw:
                v = diag_raw[k]
                require(type(v) is bool, "bad diagnostic: " + k)
                diag[k] = v
        meta["diagnostics"] = diag
    return meta


def assess(times, detail, height):
    """Recompute from the selected source, never reuse an assessment from another clock."""
    if detail["problems"] or not 10 <= detail["fps"] <= 75 or detail["maximum"] > 2000:
        return None
    bins = [0] * 190
    for t in times:
        bins[t // NS - 24] += 1
    worst = min(sum(bins[i:i+5]) for i in range(186)) / 5
    gaps = [b-a for a,b in zip(times,times[1:])]
    one = sum(10_461_111 <= g <= 11_761_111 for g in gaps)
    two = sum(21_572_222 <= g <= 22_872_222 for g in gaps)
    alt = (one+two)*100 >= len(gaps)*95 and min(one,two)*100 >= len(gaps)*35
    fps = detail["fps"]
    stable = (fps >= 58.5 and worst >= 54 and detail["over50"] <= 9 and detail["p99"] <= 33.4
              and detail["p95"] <= (22.88 if alt else 18))
    if stable:
        target = (height,60)
    elif fps < 32 or worst < 26:
        target = (0,30)
    elif height == 1080 and fps >= 48 and worst >= 40:
        target = (720,60)
    elif height == 720 and fps >= 52 and worst >= 45:
        target = (0,60)
    else:
        target = (720,30)
    return dict(tested=height,measured=fps,worst_5s=worst,
                suggestion=dict(height=target[0],fps=target[1],verified=stable))


HR_PROFILE = "ghost-rule-extreme-hr-v1"


def assess_high_refresh(times, detail, height, config):
    """Separate evaluator for high-refresh experiments. Never writes into 60 FPS v1 advice."""
    if config.get("swapchain_changed"):
        return dict(profile=HR_PROFILE, tested=height, main_passes_60=False,
                    high_refresh_ready=False, fallback_reason="swapchain-or-panel-changed")
    if detail["problems"] or not 10 <= detail["fps"] <= 260 or detail["maximum"] > 2000:
        return None
    bins = [0] * 190
    for t in times:
        bins[t // NS - 24] += 1
    worst = min(sum(bins[i:i+5]) for i in range(186)) / 5
    gaps = [b - a for a, b in zip(times, times[1:])]
    one = sum(10_461_111 <= g <= 11_761_111 for g in gaps)
    two = sum(21_572_222 <= g <= 22_872_222 for g in gaps)
    alt = (one + two) * 100 >= len(gaps) * 95 and min(one, two) * 100 >= len(gaps) * 35
    fps = detail["fps"]
    main_passes_60 = (fps >= 58.5 and worst >= 54 and detail["over50"] <= 9 and detail["p99"] <= 33.4
                      and detail["p95"] <= (22.88 if alt else 18))
    notes_target_hz = int(config.get("notes_target_hz", 120))
    display_mode_hz = float(config.get("display_mode_hz", 60.0))
    extra_note_frames = int(config.get("extra_note_frames", 0))
    fallback = config.get("fallback_reason")
    if fallback is None:
        if notes_target_hz > 60 and extra_note_frames == 0 and fps > 75:
            fallback = "no-independent-note-frames"
        elif display_mode_hz >= 100 and notes_target_hz > 60 and fps < 75:
            fallback = "panel-high-hz-output-60"
        elif 85 <= display_mode_hz <= 95 and notes_target_hz >= 120:
            fallback = "panel-90hz-cap"
        elif notes_target_hz > 60 and extra_note_frames == 0:
            fallback = "no-independent-note-frames"
        elif not main_passes_60:
            fallback = "main-cadence-below-60-target"
    ready = (fallback is None and notes_target_hz > 60 and extra_note_frames > 0
             and fps >= 108.0 and detail["p99"] <= 16.7)
    return dict(profile=HR_PROFILE, tested=height, measured=fps, worst_5s=worst,
                p95=detail["p95"], p99=detail["p99"], over50=detail["over50"],
                main_frames=int(config.get("main_frames", 0)),
                extra_note_frames=extra_note_frames,
                display_mode_hz=display_mode_hz,
                requested_hz=int(config.get("requested_hz", 60)),
                notes_target_hz=notes_target_hz,
                composition=config.get("composition", "native"),
                main_passes_60=main_passes_60,
                high_refresh_ready=ready,
                fallback_reason=fallback)


def summarize(raw):
    r = clean_run(raw)
    times = r.pop("times_ns")
    detail = stats(times, r.pop("problems"))
    r.update(detail)
    r["assessment"] = assess(times, detail, r["render_px"][1])
    points = r.pop("telemetry")
    for key in ("battery_c", "rss_mib"):
        values = [p[key] for p in points if p[key] is not None]
        r[key] = dict(count=len(values), first=values[0], last=values[-1],
                      mean=sum(values) / len(values), peak=max(values)) if values else {}
    states = {p["plugged"] for p in points if p["plugged"] is not None}
    r["power"] = ("mixed" if len(states) > 1 else "plugged" if True in states
                  else "battery" if states else "unknown")
    r["label"] = LABELS.get(r.get("device"), r["model"])
    # Buckets describe the second in which each interval ends. No outside boundary frames.
    series = [[s, 0, None, None, None, None] for s in range(24, 214)]
    if not r["problems"]:
        for row in series:
            row[5] = 0
        for t in times:
            series[t // NS - 24][1] += 1
        for a, b in zip(times, times[1:]):
            row = series[b // NS - 24]
            row[2] = max(row[2] or 0, (b-a) / 1e6)
            row[5] = (row[5] or 0) + int(b-a > 50_000_000)
    else:
        for row in series:
            row[1] = None
    for p in points:
        series[int(p["s"]) - 24][3:5] = [p["battery_c"], p["rss_mib"]]
    r["series"] = series
    return r


class ADB:
    """Strict read-only allowlist. Device identity is used for routing only."""
    def __init__(self, exe, serial, package=PACKAGES[0]):
        require(package in PACKAGES, "unexpected package")
        self.package = package
        self.base = "/sdcard/Android/data/" + package + "/files/benchmarks/"
        self.exe, self.serial = exe, serial

    def shell(self, *args):
        if args not in (("cat", self.base+"active.json"), ("cat", self.base+"latest.json"),
                        ("dumpsys", "SurfaceFlinger", "--list"),
                        ("pidof", self.package+":eden_test")):
            require(len(args) == 4 and args[:3] == ("dumpsys", "SurfaceFlinger", "--latency")
                    and args[3] in layers(args[3], self.package), "command denied")
        result = subprocess.run([self.exe, "-s", self.serial, "shell", shlex.join(args)],
                                timeout=6, text=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        if result.returncode:
            raise OSError("ADB read failed: " + args[0])
        return result.stdout

    def marker(self):
        return json.loads(self.shell("cat", self.base+"active.json"))


def capture(adb, label, panel, height, wait):
    require((label == "fold7") == (panel != "single"), "choose cover/inner only for Fold7")
    print("Waiting for ⋯ → Arm and final A in PJDV …", flush=True)
    deadline = time.monotonic() + wait
    while time.monotonic() < deadline:
        try:
            m = adb.marker()
            if (m.get("state") == "running" and type(m.get("pid")) is int and
                    adb.shell("pidof", adb.package+":eden_test").strip() == str(m["pid"])):
                break
        except (FileNotFoundError, PermissionError):
            raise
        except (OSError, json.JSONDecodeError):
            pass
        time.sleep(.5)
    else:
        raise ValueError("No live benchmark marker. Check ADB access or export JSON from ⋯.")
    device_match(m, label, panel, height)
    start = m["start_ns"]
    require(type(start) is int and start > 0, "invalid session origin")
    hist = History(start)
    print("Capturing", m["model"], panel, height, "→ 1080p. Keep the game visible.", flush=True)
    current, check_at = None, 0.
    timeout = time.monotonic() + 235
    while time.monotonic() < timeout:
        poll_at = time.monotonic()
        if poll_at >= check_at:
            state = adb.marker()
            require((state.get("start_ns"),state.get("pid")) == (start,m["pid"]),
                    "session changed")
            if state["state"] == "done":
                break
            require(state["state"] == "running", "run aborted or storage unavailable")
            require(adb.shell("pidof", adb.package+":eden_test").strip() == str(m["pid"]),
                    "AutoPlay process stopped or changed")
            found = layers(adb.shell("dumpsys", "SurfaceFlinger", "--list"), adb.package)
            require(len(found) == 1, "expected one AutoPlay BLAST surface; use the exported Vulkan report")
            selected = next(iter(found))
            require(current is None or selected == current, "game layer changed; repeat the run")
            current, check_at = selected, poll_at + 2
        hist.feed(adb.shell("dumpsys", "SurfaceFlinger", "--latency", current))
        time.sleep(max(0, poll_at + .45 - time.monotonic()))
    else:
        raise ValueError("No completion marker; no result")
    final = json.loads(adb.shell("cat", adb.base+"latest.json"))
    require(adb.marker() == state and all(m.get(k) == final.get(k) for k in (*PROFILE, "filter",
            "app", "model", "panel", "display_px", "viewport_px", "render_px")), "report changed")
    require(final["source"] == "vulkan" and final["synthetic"] is False, "unexpected APK report")
    return clean_run(dict(final, device=label, source="surfaceflinger", times_ns=sorted(hist.frames),
                          problems=sorted(hist.problems)))


def synthetic(i, height=720):
    """Generated test vectors only. No measured phone data or published FPS values."""
    label, panel = [("xiaomi15u", "single"), ("fold7", "cover"), ("fold7", "inner"),
                    ("redmi-pad-mini", "single")][i]
    rng = random.Random(137 + i)
    t = LEFT
    times = []
    while t < RIGHT:
        times.append(t)
        spike = (45_000_000 + rng.randrange(35_000_000)) if rng.random() < .002 else 0
        t += 16_700_000 + rng.randrange(-600_000,600_000) + spike + i*65_000
    telemetry = [dict(s=s+.08, battery_c=round(29 + i + (s-24)/46 + rng.random()*.2, 1),
                      rss_mib=round(2010+i*70+45*math.sin(s/20)+rng.random()*14),
                      plugged=False) for s in range(24,214)]
    return dict(PROFILE, app="0.1.0-preview13", model=("SM-F966" if label == "fold7" else "")+"DEMO",
                device=label, panel=panel, source="synthetic", synthetic=True, problems=[],
                render_px=[height*16//9,height], filter="catmull-rom" if height == 720 else "bilinear",
                display_px=[[2880, 1440], [2520,1080], [2160,1968], [3000,1880]][i],
                viewport_px=[[2560,1440], [1920,1080], [2160,1215], [3000,1688]][i],
                times_ns=times, telemetry=telemetry)


def report(runs, path):
    data = [summarize(run) for run in runs]
    encoded = json.dumps(data, ensure_ascii=True, allow_nan=False).replace("<", r"\u003c")
    template = (HERE/"report.html").read_text(encoding="utf8")
    path.write_text(template.replace("/*RUN_DATA*/[]", encoded), encoding="utf8")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    grab = actions.add_parser("capture", help="observe one manually started in-app benchmark")
    grab.add_argument("-s", "--serial", required=True)
    grab.add_argument("--adb", default="adb")
    grab.add_argument("--package", choices=PACKAGES, default="org.pjdv.android")
    grab.add_argument("--device", choices=LABELS, required=True)
    grab.add_argument("--panel", choices=PANELS, required=True)
    grab.add_argument("--height", type=int, choices=[720,1080], default=720)
    grab.add_argument("--wait", type=int, default=300)
    grab.add_argument("-o", "--out", type=Path, required=True)
    view = actions.add_parser("report", help="export an offline comparison")
    view.add_argument("files", nargs="+", type=Path)
    view.add_argument("-o", "--out", type=Path, required=True)
    demo = actions.add_parser("demo", help="make four deterministic synthetic cases")
    demo.add_argument("folder", type=Path)
    a = parser.parse_args(argv)
    if a.action == "demo":
        a.folder.mkdir(exist_ok=True, parents=True)
        data = [synthetic(i) for i in range(4)]
        for i, run in enumerate(data):
            (a.folder/("synthetic-%d.json" % i)).write_text(json.dumps(run), encoding="utf8")
        report(data, a.folder/"synthetic.html")
        print("SYNTHETIC ONLY", a.folder/"synthetic.html")
    elif a.action == "capture":
        require(a.out.suffix == ".json" and not a.out.exists(), "choose a fresh .json path")
        a.out.parent.mkdir(exist_ok=True, parents=True)
        run = capture(ADB(a.adb,a.serial,a.package), a.device, a.panel, a.height, a.wait)
        with a.out.open("x", encoding="utf8") as handle:
            json.dump(run, handle)
        summary = summarize(run)
        summary.pop("series")
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        if run["problems"]:
            return 2
    else:
        require(a.out.suffix == ".html", "output must be HTML")
        report([json.loads(f.read_text(encoding="utf8")) for f in a.files],a.out)
        print(a.out)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, TypeError, AttributeError, subprocess.SubprocessError) as error:
        print("Benchmark stopped:", error, file=sys.stderr)
        sys.exit(2)
