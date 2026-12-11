#!/usr/bin/env python3
"""Exercise the preview through Android's launcher and UI on one authorized USB phone."""
import argparse
from contextlib import contextmanager
from pathlib import Path
import hashlib
import json
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "org.pjdv.android"
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--adb", default="adb")
parser.add_argument("--apk", type=Path, required=True)
parser.add_argument("--out", type=Path, required=True)
parser.add_argument("--layer", type=Path, help="Official arm64 libVkLayer_khronos_validation.so")
args = parser.parse_args()
args.out.mkdir(parents=True, exist_ok=True)


def adb(*parts, data=None, binary=False):
    result = subprocess.run([args.adb, "-d", *map(str, parts)], input=data,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            check=True, timeout=75)
    return result.stdout if binary else result.stdout.decode().strip()


def shell(*parts):
    return adb("shell", *parts)


def wait_ui(texts=(), description=None, pattern=None):
    for _ in range(7):
        xml = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        start, end = xml.find("<?xml"), xml.find("</hierarchy>")
        if start >= 0 and end > start:
            for n in ET.fromstring(xml[start:end + len("</hierarchy>")]).iter("node"):
                if n.get("package") != PACKAGE:
                    continue
                if n.get("text") in texts or (description and n.get("content-desc") in description) or (pattern and re.search(pattern,n.get("text",""))):
                    return n
        time.sleep(.35)
    raise RuntimeError("Expected preview control not visible: " + str(texts or description))


def bounds(n):
    return list(map(int, re.findall(r'-?\d+', n.get('bounds', ''))))


def tap(n, fractions=(.5,.5)):
    x,y,r,b = bounds(n)
    shell("input", "tap", round(x+(r-x)*fractions[0]), round(y+(b-y)*fractions[1]))


@contextmanager
def validation():
    if not args.layer:
        yield
        return
    filename = 'libVkLayer_khronos_validation.so'
    if 'present' in shell("run-as " + PACKAGE + " sh -c 'if test -e " + filename + "; then echo present; fi'"):
        raise RuntimeError("An external layer already exists in app storage; preserve it before this test")
    settings = {'gpu_debug_app': PACKAGE, 'gpu_debug_layers': 'VK_LAYER_KHRONOS_validation',
                'enable_gpu_debug_layers':'1'}
    original = {k:shell('settings','get','global',k) for k in settings}
    changed = []
    try:
        adb('shell','-T',f"run-as {PACKAGE} sh -c 'cat > {filename}'",data=args.layer.read_bytes())
        for k,v in settings.items():
            if original[k] != v:
                shell('settings','put','global',k,v)
                if shell('settings','get','global',k)!=v:
                    raise RuntimeError("Android did not grant per-app validation setting "+k)
                changed.append(k)
        yield
    finally:
        for k in reversed(changed):
            if original[k]=='null': shell('settings','delete','global',k)
            else: shell('settings','put','global',k,original[k])
        shell('run-as',PACKAGE,'rm','-f',filename)


start_labels = ("Start preview","开始预览","プレビューを開始")
pause_labels = ("Pause","暂停","一時停止")
resume_labels = ("Resume","继续","再開")
surfaces = ("Vulkan color and orientation test surface","Vulkan 色彩与方向测试画面","Vulkan の色と向きのテスト画面")
key = PACKAGE+'/.MainActivity'
old_rot = shell('wm','user-rotation').split()
evidence = {"apk_sha256": hashlib.sha256(args.apk.read_bytes()).hexdigest()}
print(adb('install','-r',args.apk), flush=True)
try:
    with validation():
        shell('am','force-stop',PACKAGE)
        shell('wm','user-rotation','lock','0')
        start_time = shell('date','+%s')
        shell('input','keyevent','KEYCODE_WAKEUP')
        shell('am','start','-W','-n',key)
        tap(wait_ui(("Preview", "预览", "プレビュー")))
        tap(wait_ui(start_labels))
        wait_ui(pause_labels)
        time.sleep(2.3)
        pid = shell('pidof',PACKAGE).split()[0]
        view = wait_ui(description=surfaces)
        evidence['portrait_surface'] = bounds(view)
        tap(view,(.25,.5))
        coord = wait_ui(pattern=r"#\d+\s+(\d+),\s*(\d+)").get("text")
        x,y = map(int,re.search(r"#\d+\s+(\d+),\s*(\d+)",coord).groups())
        assert abs(x-320)<=2 and abs(y-360)<=2,(x,y)
        evidence["touch"] = [x,y]
        (args.out/'preview-portrait.png').write_bytes(adb('exec-out','screencap','-p',binary=True))
        shell('wm','user-rotation','lock','1')
        resume = wait_ui(resume_labels)
        tap(resume)
        wait_ui(pause_labels)
        time.sleep(2.3)
        evidence['landscape_surface'] = bounds(wait_ui(description=surfaces))
        (args.out/'preview-landscape.png').write_bytes(adb('exec-out','screencap','-p',binary=True))
        shell('input','keyevent','KEYCODE_HOME')
        time.sleep(1.0)
        shell('am','start','-W','-n',key)
        tap(wait_ui(resume_labels))
        wait_ui(pause_labels)
        time.sleep(2.3)
        assert shell('pidof',PACKAGE).split()[0]==pid, 'Activity process replaced'
        tap(wait_ui(pause_labels))
        wait_ui(resume_labels)
        log = adb('logcat','-d','-v','threadtime','-T',start_time+'.000','--pid',pid,'PJDVPreview:I','PJDVValidation:V','AndroidRuntime:E','*:S')
        (args.out/'preview.log').write_text(log+'\n')
        counts=[int(v) for v in re.findall(r'state=rendering generation=\d+ frames=(\d+)',log)]
        assert len(counts)>=2 and max(counts)>0, 'Missing native present evidence'
        assert 'FATAL EXCEPTION' not in log and 'VUID-' not in log, 'Review validation or crash log'
        if args.layer:
            assert 'validation=on' in log, 'Native Vulkan layer was not active'
        for key_name in ('portrait_surface','landscape_surface'):
            x,y,r,b = evidence[key_name]
            assert abs((r-x) * 9 - (b-y)*16)<=16, 'Viewport is not 16:9'

        evidence.update(model=shell('getprop','ro.product.marketname'), android=shell('getprop','ro.build.version.release'),
                        api=shell('getprop','ro.build.version.sdk'), page_bytes=shell('getconf','PAGE_SIZE'),
                        last_logged_presents=max(counts), retain_process=True, rotation_pause=True,
                        home_pause=True, manual_resume=True, validation=bool(args.layer))
finally:
    if old_rot: shell('wm','user-rotation',*old_rot)
    (args.out/'result.json').write_text(json.dumps(evidence,indent=2,ensure_ascii=False)+'\n')
print(json.dumps(evidence,ensure_ascii=False))
