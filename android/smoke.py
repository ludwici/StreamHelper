"""Exercise persistent video settings and the installed APK's QR camera screen."""
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

apk = pathlib.Path(sys.argv[1])
package = "dev.ludwici.streamhelper"

def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, stderr=subprocess.STDOUT)

def nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/streamhelper.xml")
    return ET.fromstring(adb("shell", "cat", "/sdcard/streamhelper.xml")).iter("node")

def wait_node(predicate, timeout=50):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            for node in nodes():
                if predicate(node.attrib):
                    return node.attrib
        except (subprocess.CalledProcessError, ET.ParseError):
            pass
        time.sleep(1)
    print(adb("shell", "cat", "/sdcard/streamhelper.xml"))
    raise RuntimeError("Timed out waiting for scanner UI")

def tap(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node["bounds"]))
    adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))

try:
    adb("install", str(apk))
    adb("logcat", "-c")
    adb("shell", "am", "start", "-W", "-n", package+"/.MainActivity")
    for current, target in [("1280 × 720", "1920 × 1080"), ("30 FPS", "15 FPS"), ("Горизонтальная", "Вертикальная")]:
        tap(wait_node(lambda a: a.get("text") == current))
        tap(wait_node(lambda a: a.get("text") == target))
        wait_node(lambda a: a.get("text") == target)
    tap(wait_node(lambda a: a.get("text") == "Фронтальная камера"))
    wait_node(lambda a: a.get("text") == "Фронтальная камера" and a.get("checked") == "true")
    adb("shell", "am", "force-stop", package)
    adb("shell", "am", "start", "-W", "-n", package+"/.MainActivity")
    for text in ["1920 × 1080", "15 FPS", "Вертикальная"]:
        wait_node(lambda a: a.get("text") == text)
    wait_node(lambda a: a.get("text") == "Фронтальная камера" and a.get("checked") == "true")
    print("All four video parameters survived process restart")
    tap(wait_node(lambda a: a.get("text") == "Сканировать QR-код"))
    tap(wait_node(lambda a: a.get("resource-id", "").endswith("permission_allow_foreground_only_button")))
    wait_node(lambda a: a.get("content-desc") == "Камера QR-сканера активна")
    tap(wait_node(lambda a: a.get("text", "").casefold() == "отмена"))
    tap(wait_node(lambda a: a.get("text") == "Сканировать QR-код"))
    wait_node(lambda a: a.get("content-desc") == "Камера QR-сканера активна")
    print("APK installed, permission granted, scanner opened, camera frames arrived, reopened successfully")
finally:
    logs = adb("logcat", "-d", "-v", "threadtime")
    apk.with_name("logcat.txt").write_text(logs)
    for snippet in re.findall(r"FATAL EXCEPTION:[\s\S]{0,1200}", logs):
        if "Process: "+package in snippet:
            print(snippet)
            raise RuntimeError("StreamHelper crashed")
