#!/usr/bin/env python3
"""Check the preview APK's signature, arm64 ELF segments and 16 KiB packaging."""

import argparse
import gzip
import hashlib
import os
import re
from pathlib import Path, PurePosixPath
import struct
import subprocess
from zipfile import ZIP_STORED, ZipFile


def verify_library(archive, apk, entry):
    with archive.open(entry) as stream:
        header = stream.read(64)
        if header[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", header, 18)[0] != 183:
            raise ValueError(f"{entry.filename} is not a little-endian arm64 ELF64")
        offset = struct.unpack_from("<Q", header, 32)[0]
        size, count = struct.unpack_from("<HH", header, 54)
        if size < 56 or not count:
            raise ValueError(f"Invalid program header table in {entry.filename}")
        stream.seek(offset)
        loads = []
        for _ in range(count):
            segment = stream.read(size)
            if struct.unpack_from("<I", segment)[0] != 1:
                continue
            position, address = struct.unpack_from("<QQ", segment, 8)
            align = struct.unpack_from("<Q", segment, 48)[0]
            if align < 16384 or (address - position) % 16384:
                raise ValueError(f"{entry.filename} has an incompatible PT_LOAD")
            loads.append(align)
    if not loads or entry.compress_type != ZIP_STORED:
        raise ValueError(f"{entry.filename} is missing load segments or is compressed")
    with apk.open("rb") as raw:
        raw.seek(entry.header_offset)
        local = raw.read(30)
    name_size, extra_size = struct.unpack_from("<HH", local, 26)
    data_offset = entry.header_offset + 30 + name_size + extra_size
    if data_offset % 16384:
        raise ValueError(f"{entry.filename} starts at unaligned ZIP offset {data_offset}")
    print(f"{entry.filename}: ELF PT_LOAD minimum {min(loads)} bytes, ZIP offset {data_offset}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--sdk", type=Path, default=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT"))
    parser.add_argument("--distribution", action="store_true",
                        help="Require a non-debuggable build and the matching GitHub update asset name")
    options = parser.parse_args()
    if not options.sdk:
        parser.error("Set ANDROID_HOME or pass --sdk")
    build_tools = options.sdk / "build-tools" / "35.0.0"
    apk = options.apk.resolve(strict=True)
    subprocess.run([build_tools / "apksigner", "verify", "--verbose", apk], check=True)
    subprocess.run([build_tools / "zipalign", "-c", "-P", "16", "4", apk], check=True)
    if options.distribution:
        tool = build_tools / "aapt2"
        manifest = subprocess.check_output([tool, "dump", "xmltree", apk, "--file", "AndroidManifest.xml"],
                                           text=True)
        if re.search(r"android:(debuggable|testOnly)\([^)]*\)=true", manifest):
            raise ValueError("Refusing to distribute a debuggable or test-only APK")
        badging = subprocess.check_output([tool, "dump", "badging", apk], text=True)
        package = re.search(r"^package: name='([^']+)' .*versionName='([^']+)'", badging, re.M)
        editions = {"org.pjdv.android": "integrated", "org.pjdv.android.bench": "sidecar"}
        if not package or package[1] not in editions or "application-debuggable" in badging:
            raise ValueError("Unexpected distribution application or build flags")
        expected = f"PJDV-M39-Android-{package[2]}-{editions[package[1]]}.apk"
        if apk.name != expected:
            raise ValueError(f"Update client expects {expected}")
    with ZipFile(apk) as archive:
        required = {"lib/arm64-v8a/libpjdv_rar.so", "lib/arm64-v8a/libpjdv_preview.so", "lib/arm64-v8a/libpjdv_bootstrap.so",
                    "lib/arm64-v8a/libyuzu-android.so"}
        for locale in ("ja", "en", "ko", "zh-Hans", "zh-Hant"):
            with archive.open(f"assets/font-recipes/{locale}.pfnz") as font:
                if font.read(2) != b"\x1f\x8b":
                    raise ValueError(f"Unexpected Google Sans recipe format: {locale}")
        for license_name in ("GoogleSans-OFL.txt", "NotoSansCJK-OFL.txt"):
            if f"assets/licenses/{license_name}" not in archive.namelist():
                raise ValueError(f"Missing font license {license_name}")
        if archive.read("assets/licenses/libarchive.txt") != (Path(__file__).resolve().parents[1] /
                "third_party/ModRAR/COPYING").read_bytes():
            raise ValueError("Missing or incorrect libarchive license")
        if "assets/licenses/Eden-GPL3.txt" not in archive.namelist():
            raise ValueError("Missing embedded Eden core license")
        for entry in archive.infolist():
            path = PurePosixPath(entry.filename.lower())
            if (path.suffix in {".xci", ".nsp", ".nca", ".keys", ".nso", ".nro", ".npdm", ".dsc", ".romfs"}
                or set(path.parts).intersection({"gameresources", "gameprogram", "exefs", "romfs", "rom_switch",
                                                  "game-sprites-v1", "pjdvsaves"})
                or path.name in {"libpjdv_material_probe.so", "stgpv266.farc"}):
                raise ValueError(f"Unexpected game data or instrumentation in app: {entry.filename}")
        for name, length in (("m39_default_sys.dat", 0x15264c), ("m39_default_pl.dat", 195768)):
            path = "assets/" + name
            expected = gzip.decompress((Path(__file__).resolve().parents[1] /
                                        "app/src/main/assets" / (name + ".gz")).read_bytes())
            if path in archive.namelist():
                data = archive.read(path)
            else:
                data = gzip.decompress(archive.read(path + ".gz"))
            if len(data) != length or data != expected:
                raise ValueError(f"Invalid benchmark template {name}")
        libs = [entry for entry in archive.infolist() if entry.filename.startswith("lib/") and entry.filename.endswith(".so")]
        missing = required.difference(entry.filename for entry in libs)
        if missing:
            raise ValueError(f"Missing standalone runtime libraries: {sorted(missing)}")
        for entry in libs:
            if entry.filename.split("/")[1] != "arm64-v8a":
                raise ValueError(f"Unexpected ABI in {entry.filename}")
            verify_library(archive, apk, entry)
            if entry.filename.endswith("/libyuzu-android.so"):
                # Catch a stale pre-style core copied into the Gradle intermediate directory.
                with archive.open(entry) as stream:
                    symbols = {b"Java_org_pjdv_android_VisualStyleBackend_" + op + bytes(1)
                               for op in (b"status", b"configure")}
                    symbols.add(b"Java_org_pjdv_android_GameDisplayBackend_takeOfflineNotice" + bytes(1))
                    carry = b""
                    while symbols and (block := stream.read(262144)):
                        data = carry + block
                        symbols = {symbol for symbol in symbols if symbol not in data}
                        carry = data[-96:]
                    if symbols:
                        raise ValueError("Rebuild the integrated core with visual styles and offline notice support")
    checksum = hashlib.sha256()
    with apk.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            checksum.update(block)
    print(f"SHA-256 {checksum.hexdigest()}  {apk.name}")


if __name__ == "__main__":
    main()
