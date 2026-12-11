#!/usr/bin/env python3
"""Prepare the pinned Android ARM64 guest engine in an external build directory."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request

UNICORN_SOURCE = 'https://files.pythonhosted.org/packages/source/u/unicorn/unicorn-2.1.4.tar.gz'
UNICORN_SHA = '00567a70e323f749b419cd86bee4f9115beab7ebba32194581c090cbb7c59cff'
LZ4_SOURCE = 'https://raw.githubusercontent.com/lz4/lz4/v1.10.0/lib/'
LZ4_SHA = {'lz4.h': '26b82efc53d1570f3b54eef02e9c4764c1ad374ff03cac04e2ced5ea4d4c552f',
           'lz4.c': '9396f7de527bc8435de9c7569fb7998e56545a84b4f3c2d808c0235c01774539',
           'LICENSE': '8b58c446121a109ccf32edc094bba3010a3d85e4ee3702950db55e4d3e87736c'}


def prepare_input(url, digest, cached, local):
    if local:
        source = local
    else:
        source = cached
        if not source.exists():
            with urllib.request.urlopen(url, timeout=60) as data, tempfile.NamedTemporaryFile(dir=cached.parent, delete=False) as out:
                tmp = Path(out.name)
                try:
                    shutil.copyfileobj(data, out)
                except BaseException:
                    tmp.unlink(missing_ok=True)
                    raise
            if hashlib.sha256(tmp.read_bytes()).hexdigest() != digest:
                tmp.unlink()
                raise SystemExit(f'Checksum failed for {url}')
            os.replace(tmp, cached)
    if hashlib.sha256(source.read_bytes()).hexdigest() != digest:
        raise SystemExit(f'Checksum failed for {source}')
    return source


def main():
    repo = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True, help='Android SDK with NDK 28.2.13676358 and CMake 3.22.1')
    parser.add_argument('--work', type=Path, required=True, help='External scratch path without spaces (upstream configure restriction)')
    parser.add_argument('--out', type=Path, default=repo.parent / 'PJDV-Android-Tools/guest-unicorn')
    parser.add_argument('--unicorn-archive', type=Path, help='Use a local matching PyPI source archive')
    parser.add_argument('--lz4-dir', type=Path, help='Use local upstream lz4.c, lz4.h and LICENSE')
    args = parser.parse_args()
    work = args.work.resolve()
    if ' ' in str(work):
        parser.error('--work requires a path without spaces')
    work.mkdir(parents=True, exist_ok=True)
    # Some QEMU configure probes do not quote the compiler path. The symlink also covers SDKs on volumes with spaces.
    sdk = work / 'sdk'
    if not sdk.exists():
        sdk.symlink_to(args.sdk.resolve(), target_is_directory=True)
    if sdk.resolve() != args.sdk.resolve():
        parser.error('--work already refers to another SDK')
    source = prepare_input(UNICORN_SOURCE, UNICORN_SHA, work / 'unicorn-2.1.4.tar.gz', args.unicorn_archive)
    with tarfile.open(source, 'r:gz') as archive:
        for entry in archive:
            path = Path(entry.name)
            if path.is_absolute() or '..' in path.parts or path.parts[0] != 'unicorn-2.1.4' or not (entry.isfile() or entry.isdir()):
                raise SystemExit('Unexpected source archive member')
            dest = work / path
            if work not in dest.resolve().parents:
                raise SystemExit('Source path escaped the build directory')
            if entry.isdir():
                dest.mkdir(parents=True, exist_ok=True)
            else:
                dest.parent.mkdir(parents=True, exist_ok=True)
                with archive.extractfile(entry) as inp, dest.open('wb') as out:
                    shutil.copyfileobj(inp, out)
                dest.chmod(0o755 if entry.mode & 0o111 else 0o644)
    src = work / 'unicorn-2.1.4/src'
    build = work / 'arm64-v8a'
    cmake = sdk / 'cmake/3.22.1/bin/cmake'
    subprocess.run([str(cmake), '-S', str(src), '-B', str(build), '-G', 'Ninja',
        f'-DCMAKE_MAKE_PROGRAM={cmake.parent}/ninja',
        f'-DCMAKE_TOOLCHAIN_FILE={sdk}/ndk/28.2.13676358/build/cmake/android.toolchain.cmake',
        '-DANDROID_ABI=arm64-v8a', '-DANDROID_PLATFORM=android-28', '-DUNICORN_ARCH=aarch64',
        '-DUNICORN_BUILD_TESTS=OFF', '-DUNICORN_INSTALL=OFF', '-DBUILD_SHARED_LIBS=OFF',
        '-DUNICORN_LEGACY_STATIC_ARCHIVE=ON', '-DCMAKE_BUILD_TYPE=Release'], check=True)
    subprocess.run([str(cmake), '--build', str(build), '--parallel', '8'], check=True)
    include = args.out / 'include'
    lib = args.out / 'lib'
    licenses = args.out / 'licenses'
    for directory in [include, lib, licenses]:
        directory.mkdir(parents=True, exist_ok=True)
    shutil.copytree(src / 'include/unicorn', include / 'unicorn', dirs_exist_ok=True)
    shutil.copy2(build / 'libunicorn.a', lib)
    for name in LZ4_SHA:
        local = args.lz4_dir / name if args.lz4_dir else None
        f = prepare_input(LZ4_SOURCE + name, LZ4_SHA[name], work / ('lz4-' + name), local)
        shutil.copy2(f, licenses / 'LZ4.txt' if name == 'LICENSE' else include / name)
    for name in ['AUTHORS.TXT', 'CREDITS.TXT', 'qemu/COPYING', 'qemu/COPYING.LIB', 'qemu/LICENSE']:
        shutil.copy2(src / name, licenses / Path(name).name)
    print(f'Prepared ARM64 dependencies in {args.out}')


if __name__ == '__main__':
    main()
