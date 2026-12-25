"""Scan a local Xiaomi 15 Ultra rhythm capture for one-frame life-bar dropouts and scene flashes.

Use 1536x688 landscape screenrecord video, 16:9 centered game and the arcade
layout. Frame indices start at zero. Video observations do not measure FPS.
"""
import argparse
from collections import deque
from pathlib import Path
import subprocess


def flare(a, b, c):
    # Luma on the white/green segment, ignoring changes lasting multiple frames.
    return min(a, c) > 180 and b < 145


def luma(path, region, size):
    cmd = ["ffmpeg", "-nostdin", "-loglevel", "error", "-xerror", "-i", str(path),
           "-an", "-vf", region + ":flags=area,format=gray",
           "-fps_mode", "passthrough", "-pix_fmt", "gray", "-f", "rawvideo", "-"]
    with subprocess.Popen(cmd, stdout=subprocess.PIPE) as proc:
        while chunk := proc.stdout.read(size):
            if len(chunk) != size:
                raise ValueError("Partial decoded frame")
            yield sum(chunk) / size
        if proc.wait():
            raise RuntimeError("ffmpeg decode failed")


def scene(samples):
    # A rapid brightness reversal is a review cue, not proof of a renderer bug.
    window = deque(maxlen=3)
    dark, swings = [], []
    total = 0
    for total, value in enumerate(samples, start=1):
        if value < 5:
            dark.append(total - 1)
        window.append(value)
        if len(window) == 3:
            a, b, c = window
            if min(a, c) - b >= 25 or b - max(a, c) >= 25:
                swings.append(total - 2)
    return total, dark, swings


def scan(path):
    info = subprocess.check_output(
        ["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
         "stream=width,height", "-of", "csv=p=0", str(path)], text=True)
    if info.strip().splitlines()[:1] != ["1536,688"]:
        raise ValueError("Expected 1536x688 portrait-free Xiaomi capture")
    window = deque(maxlen=3)
    frames = eligible = 0
    hits = []
    for value in luma(path, "crop=550:10:262:40,scale=55:2", 110):
        window.append(round(value))
        frames += 1
        if len(window) < 3:
            continue
        eligible += int(min(window[0], window[2]) > 180)
        if flare(*window):
            hits.append(frames - 2)
    if not eligible:
        raise ValueError("No valid life-bar reference frames")
    return frames, eligible, hits


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scene", action="store_true",
                        help="Also flag near-black frames and sharp luma reversals in the scene")
    parser.add_argument("video", nargs="+", type=Path)
    args = parser.parse_args()
    for video in args.video:
        frames, eligible, hits = scan(video)
        print(f"{video.name}: {frames} frames, {eligible} with bright neighbours, "
              f"{len(hits)} suspect dropouts, indices {hits}")
        if args.scene:
            count, dark, swings = scene(luma(video, "crop=1120:496:208:96,scale=48:22", 48 * 22))
            if count != frames:
                raise ValueError("Scene and life-bar sample counts differ")
            print(f"  near-black (<5): {len(dark)}, first indices {dark[:12]} | "
                  f"luma reversals (>=25): {len(swings)}, first indices {swings[:12]}")
