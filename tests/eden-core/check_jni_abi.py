#!/usr/bin/env python3
"""Check the JNI class cache resolved at library load against compiled PJDV classes."""
import argparse
import re
import subprocess
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('eden', type=Path)
parser.add_argument('classes', type=Path)
parser.add_argument('--javap', default='javap')
args = parser.parse_args()
android = args.eden / 'src/common/android'
source = (android / 'id_cache.cpp').read_text().split('jint JNI_OnLoad', 1)[1].split('void JNI_OnUnload', 1)[0]
find = re.compile(r'FindClass\(\s*"([^"]+)"\)')
variables = dict(re.findall(r'(?:const jclass )?(\w+_class|yuzu_input_device_interface)\s*=\s*env->FindClass\(\s*"([^"]+)"\)', source))
variables.update({'s_native_library_class': 'org/yuzu/yuzu_emu/NativeLibrary',
                  's_disk_cache_progress_class': 'org/yuzu/yuzu_emu/disk_shader_cache/DiskShaderCacheProgress',
                  's_keyboard_config_class': 'org/yuzu/yuzu_emu/applets/keyboard/SoftwareKeyboard$KeyboardConfig',
                  's_keyboard_data_class': 'org/yuzu/yuzu_emu/applets/keyboard/SoftwareKeyboard$KeyboardData',
                  's_software_keyboard_class': 'org/yuzu/yuzu_emu/applets/keyboard/SoftwareKeyboard',
                  'native_library': 'org/yuzu/yuzu_emu/NativeLibrary'})

for file in [android / 'applets/software_keyboard.cpp', android / 'applets/web_browser.cpp', args.eden / 'src/common/fs/fs_android.cpp']:
    source += '\n' + file.read_text()
app_classes = {name for name in find.findall(source) if name.startswith('org/yuzu/')}
classes = {}
for name in sorted(app_classes):
    dotted = name.replace('/', '.')
    output = subprocess.check_output([args.javap, '-p', '-s', '-classpath', str(args.classes), dotted], text=True)
    members = set()
    for decl, signature in re.findall(r'^  ([^\n]+);\n    descriptor: ([^\n]+)', output, re.M):
        token = decl.split('(')[0].split()[-1]
        members.add(('<init>' if token == dotted else token, signature, ' static ' in ' ' + decl + ' '))
    classes[name] = members

calls = re.compile(r'Get(StaticMethod|Method|Field)ID\(\s*(\w+)\s*,\s*"([^"]+)"\s*,\s*((?:"[^"]*"\s*)+)\)')
checked = 0
for kind, var, member, pieces in calls.findall(source):
    cls = variables.get(var)
    if not cls or cls not in classes:
        if var not in variables:
            raise SystemExit(f'Unrecognized JNI cache variable {var} ({member})')
        continue
    signature = ''.join(re.findall(r'"([^"]*)"', pieces))
    if (member, signature, kind == 'StaticMethod') not in classes[cls]:
        raise SystemExit(f'JNI ABI mismatch: {cls} {member} {signature} ({kind})')
    checked += 1
if checked < 55 or len(app_classes) < 9:
    raise SystemExit(f'Unexpected source structure: checked {checked} in {len(app_classes)}')
print(f'{checked} required JNI members across {len(app_classes)} application classes match.')
