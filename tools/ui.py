"""Drive the app in an emulator/phone over adb, for tests (no extra packages).

    python tools/ui.py texts            # visible texts
    python tools/ui.py tap TEXT         # tap the first element whose text starts with TEXT
    python tools/ui.py type TEXT        # type into the focused field
    python tools/ui.py fill N TEXT      # replace the text of the N-th input field
    python tools/ui.py edits            # input fields, and whether their content is hidden
    python tools/ui.py buttons          # buttons and whether they are enabled
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


def adb(*a):
    return subprocess.run(["adb", *a], capture_output=True, text=True).stdout


def nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    return list(ET.fromstring(adb("shell", "cat", "/sdcard/ui.xml")).iter("node"))


def center(n):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
    return str((x1 + x2) // 2), str((y1 + y2) // 2)


def main(cmd, *args):
    if cmd == "tap":
        for _ in range(10):
            hit = [n for n in nodes() if n.get("text", "").strip().lower().startswith(args[0].lower())]
            if hit:
                adb("shell", "input", "tap", *center(hit[0]))
                print("tapped", hit[0].get("text"))
                return 0
            time.sleep(1)
        print("NOT FOUND:", args[0])
        return 1
    if cmd == "fill":
        n = [n for n in nodes() if n.get("class") == "android.widget.EditText"][int(args[0])]
        adb("shell", "input", "tap", *center(n))
        time.sleep(0.3)
        adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(60):
            adb("shell", "input", "keyevent", "KEYCODE_DEL")
        adb("shell", "input", "text", args[1].replace(" ", "%s"))
    elif cmd == "type":
        adb("shell", "input", "text", args[0])
    elif cmd == "texts":
        for n in nodes():
            t = n.get("text", "").strip()
            if t:
                print(repr(t[:110]))
    elif cmd == "edits":
        for n in nodes():
            if n.get("class") == "android.widget.EditText":
                print("field password=" + n.get("password"), repr(n.get("text")))
    elif cmd == "buttons":
        for n in nodes():
            if n.get("class") == "android.widget.Button":
                print(repr(n.get("text")), "enabled=" + n.get("enabled"))
    return 0


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
