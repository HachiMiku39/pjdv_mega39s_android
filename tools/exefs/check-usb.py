"""Check extracted ExeFS on one Android device. Only QA code is written to the phone."""
import argparse
import hashlib
import io
import json
import pathlib
import re
import struct
import subprocess
import sys


def digest_stream(f, length):
    h = hashlib.sha256()
    while length:
        data = f.read(min(length, 1024 * 1024))
        if not data:
            raise ValueError("unexpected end of local file")
        h.update(data)
        length -= len(data)
    return h.hexdigest()


def sample():
    """All-literals LZ4 block followed by two raw segments."""
    raw = (b"demo", b"readonly", b"data")
    blocks = (bytes([len(raw[0]) << 4]) + raw[0], raw[1], raw[2])
    h = bytearray(256)
    h[:4] = b"NSO0"
    struct.pack_into("<I", h, 12, 0x39)
    offset = len(h)
    for i, block in enumerate(blocks):
        struct.pack_into("<III", h, 16 + 16*i, offset, i*4096, len(raw[i]))
        struct.pack_into("<I", h, 0x60 + 4*i, len(block))
        h[0xa0 + 32*i:0xc0 + 32*i] = hashlib.sha256(raw[i]).digest()
        offset += len(block)
    return bytes(h) + b"".join(blocks)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", help="default is the single connected USB device")
    parser.add_argument("--tools", required=True, type=pathlib.Path, help="build-probe.sh output")
    parser.add_argument("--expect-title", help="16 hex digits for the NPDM application ID")
    parser.add_argument("directories", nargs="*", type=pathlib.Path, help="local already-extracted ExeFS roots")
    opts = parser.parse_args()
    adb = [opts.adb] + (["-s", opts.serial] if opts.serial else ["-d"])
    remote = subprocess.check_output(adb + ["shell", "mktemp", "-d", "/data/local/tmp/pjdv-exefs.XXXXXX"], text=True).strip()
    if not re.fullmatch(r"/data/local/tmp/pjdv-exefs\.[A-Za-z0-9]{6}", remote):
        raise RuntimeError("invalid temporary QA directory")
    staged = []

    def run(fmt, source, length, expect_error=None):
        cmd = adb + ["shell", "-T", f"CLASSPATH={remote}/exefsprobe.jar", "app_process", "/system/bin",
                     "org.pjdv.qa.ExeFsProbe", f"{remote}/libexefsprobe.so", fmt, str(length)]
        kwargs = {"input": source.getvalue()} if isinstance(source, io.BytesIO) else {"stdin": source}
        # adb shell v2 returns the remote process status; stderr/stdout stay separate.
        p = subprocess.run(cmd, capture_output=True, timeout=90, **kwargs)
        result = p.stdout.decode(errors="replace")
        error = p.stderr.decode(errors="replace")
        if expect_error:
            if p.returncode != 2 or expect_error not in error:
                raise RuntimeError(f"expected {expect_error}, got {p.returncode}: {error}")
        elif p.returncode or "file " not in result:
            raise RuntimeError(f"probe failed ({p.returncode}): {error} {result}")
        return result.splitlines()

    try:
        for filename in ["exefsprobe.jar", "libexefsprobe.so"]:
            dest = remote + "/" + filename
            staged.append(dest)
            subprocess.run(adb + ["push", str(opts.tools / filename), dest], stdout=sys.stderr, check=True)
            subprocess.run(adb + ["shell", "chmod", "400", dest], check=True)

        blob = sample()
        run("nso", io.BytesIO(blob), len(blob))
        corrupt = bytearray(blob)
        corrupt[-1] ^= 1
        run("nso", io.BytesIO(corrupt), len(corrupt), "segment SHA-256 mismatch")
        corrupt = bytearray(blob)
        struct.pack_into("<I", corrupt, 0x24, 0)
        run("nso", io.BytesIO(corrupt), len(corrupt), "overlapping memory segments")
        corrupt = bytearray(blob)
        struct.pack_into("<I", corrupt, 0x60, 3)
        run("nso", io.BytesIO(corrupt), len(corrupt), "invalid LZ4 block")
        run("npdm", io.BytesIO(bytes(128)), 128, "expected NPDM META")
        print(json.dumps({"synthetic_checks": 5}), flush=True)

        for group, directory in enumerate(opts.directories):
            for name in ("main.npdm", "rtld", "main"):
                path = directory / name
                size = path.stat().st_size
                with path.open("rb") as f:
                    lines = run("npdm" if name == "main.npdm" else "nso", f, size)
                with path.open("rb") as f:
                    sha = digest_stream(f, size)
                    f.seek(0)
                    header = f.read(256)
                    for line in lines:
                        if not line.startswith("segment "):
                            continue
                        _, kind, _off, _mem, _packed, _raw, encoding, status, got = line.split()
                        i = ("text", "ro", "data").index(kind)
                        if status == "header_verified" and got != header[0xa0+32*i:0xc0+32*i].hex():
                            raise RuntimeError(f"{name}/{kind} differs from source header")
                        if encoding == "plain":
                            off, _, raw = struct.unpack_from("<III", header, 0x10+16*i)
                            f.seek(off)
                            if digest_stream(f, raw) != got:
                                raise RuntimeError(f"{name}/{kind} differs from independently read raw segment")
                if f"file {size} {sha}" not in lines:
                    raise RuntimeError(f"Android received different bytes for {name}")
                if opts.expect_title and name == "main.npdm" and f"title {opts.expect_title.upper()}" not in lines:
                    raise RuntimeError("unexpected NPDM application ID")
                print(json.dumps({"input": group, "module": name, "checks": lines}), flush=True)
    finally:
        if staged:
            subprocess.run(adb + ["shell", "rm", "-f"] + staged, check=True)
        subprocess.run(adb + ["shell", "rmdir", remote], check=True)


if __name__ == "__main__":
    main()
