#!/usr/bin/env bash
# Install the emulator APK and capture the home screen and device list.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p screenshots
adb install -r apps/android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant io.easytransmit.android android.permission.POST_NOTIFICATIONS || true
adb shell am start -W -n io.easytransmit.android/.MainActivity
adb shell pidof io.easytransmit.android || true
python3 - <<'PY'
import subprocess, time, xml.etree.ElementTree as ET
from pathlib import Path

def dump():
    subprocess.check_call(["adb", "shell", "uiautomator", "dump", "/sdcard/window_dump.xml"])
    subprocess.check_call(["adb", "pull", "/sdcard/window_dump.xml", "/tmp/window_dump.xml"])
    return ET.parse("/tmp/window_dump.xml")

def nodes():
    return list(dump().iter("node"))

def center(bounds):
    left, top, right, bottom = [
        int(part) for part in bounds.replace("][", ",").replace("[", "").replace("]", "").split(",")
    ]
    return (left + right) // 2, (top + bottom) // 2

def tap_desc(label):
    for node in nodes():
        if node.attrib.get("content-desc") == label:
            x, y = center(node.attrib["bounds"])
            subprocess.check_call(["adb", "shell", "input", "tap", str(x), str(y)])
            return True
    return False

def dismiss_prompts():
    labels = {
        "允许", "Allow", "仅在使用中允许", "While using the app",
        "允许通知", "Allow notifications", "确定", "OK",
    }
    for node in nodes():
        text = (node.attrib.get("text") or "").strip()
        if text in labels:
            x, y = center(node.attrib["bounds"])
            subprocess.check_call(["adb", "shell", "input", "tap", str(x), str(y)])
            time.sleep(1)
            return True
    return False

def visible_text(found):
    parts = []
    for node in found:
        text = (node.attrib.get("text") or "").strip()
        desc = (node.attrib.get("content-desc") or "").strip()
        if text:
            parts.append(text)
        if desc:
            parts.append(desc)
    return parts

deadline = time.time() + 50
ready = False
last = []
while time.time() < deadline:
    dismiss_prompts()
    found = nodes()
    last = visible_text(found)
    joined = " ".join(last)
    if "Easy-Transmit" in joined and "设备" in joined:
        ready = True
        break
    time.sleep(1)

Path("screenshots").mkdir(exist_ok=True)
with open("screenshots/android-home.png", "wb") as shot:
    subprocess.check_call(["adb", "exec-out", "screencap", "-p"], stdout=shot)
Path("screenshots/android-ui.txt").write_text("\n".join(last), encoding="utf-8")
subprocess.check_call(["adb", "logcat", "-d", "-t", "200"], stdout=open("screenshots/android-logcat.txt", "w"))
if not ready:
    raise SystemExit("Android home screen did not appear: " + " | ".join(last[:30]))
time.sleep(1)
if not tap_desc("设备"):
    raise SystemExit("device button not found: " + " | ".join(last[:30]))
time.sleep(1)
with open("screenshots/android-devices.png", "wb") as shot:
    subprocess.check_call(["adb", "exec-out", "screencap", "-p"], stdout=shot)
PY
test -s screenshots/android-home.png
test -s screenshots/android-devices.png
