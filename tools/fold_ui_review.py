"""Drive both installed APKs on an isolated emulator; no production test hooks.
Representative 360dp cover and 700dp inner windows, not physical Fold hardware.
The fixture is made from actual repository files and the compiled baseline APK.
"""
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET
import zipfile

OUT = pathlib.Path("review")
PKG = "com.issisx.filemanager"
ACT = PKG + "/.RecoveryActivity"
COPY = "verification-copy.zip"
ORIGINAL = "verification-build.zip"

def adb(*args, binary=False):
    return subprocess.check_output(["adb", *args], timeout=60, text=not binary)

def shell(*args):
    return adb("shell", *args)

def dump():
    shell("uiautomator", "dump", "/data/local/tmp/fm-window.xml")
    data = adb("exec-out", "cat", "/data/local/tmp/fm-window.xml")
    return ET.fromstring(data)

def bounds(node):
    result = tuple(int(x) for x in re.findall(r"\d+", node.attrib["bounds"]))
    assert len(result) == 4, result
    return result

def nodes(tree, value, attr="text"):
    return [n for n in tree.iter("node") if n.get(attr) == value]

def wait_for(value, timeout=45, attr="text"):
    end = time.monotonic() + timeout
    last = None
    while time.monotonic() < end:
        try:
            tree = dump()
            found = nodes(tree, value, attr)
            if found:
                return tree, found
        except (ET.ParseError, subprocess.SubprocessError) as e:
            last = e
        time.sleep(.4)
    raise AssertionError(f"Missing visible {attr}={value!r}; last error={last}")

def tap(node):
    a, b, c, d = bounds(node)
    shell("input", "tap", str((a+c)//2), str((b+d)//2))

def click(value, bottom=False, timeout=45):
    _, found = wait_for(value, timeout)
    tap(max(found, key=lambda n: bounds(n)[1]) if bottom else found[0])

def scroll_to(value, size):
    width, height = size
    for _ in range(7):
        try:
            _, found = wait_for(value, 4)
            return found[0]
        except AssertionError:
            shell("input", "swipe", str(width//2), str(height*3//4), str(width//2), str(height//3), "220")
    return wait_for(value)[1][0]

def capture(name):
    tree = dump()
    ET.ElementTree(tree).write(OUT / (name+".xml"), encoding="utf-8")
    (OUT / (name+".png")).write_bytes(adb("exec-out","screencap","-p",binary=True))
    print("CAPTURE", name, flush=True)
    return tree

def check_panes(tree, wide):
    lists = nodes(tree, PKG+":id/file_list_pane", "resource-id")
    details = nodes(tree, PKG+":id/file_detail_pane", "resource-id")
    assert lists, "List pane not present"
    if wide:
        assert details, "Expanded detail pane missing"
        a, b = bounds(lists[0]), bounds(details[0])
        assert a[2] <= b[0] and a[2]>a[0] and b[2]>b[0], (a,b)
        print("PASS: adjacent non-overlapping panes", a, b, flush=True)
    else:
        assert not details, "Compact layout exposed a second pane"
        print("PASS: single compact pane", flush=True)

def start(version, size):
    width, height = size
    shell("am", "force-stop", PKG)
    shell("pm", "clear", PKG)
    shell("wm", "size", f"{width}x{height}")
    shell("wm", "density", "480")
    shell("appops", "set", "--uid", PKG, "MANAGE_EXTERNAL_STORAGE", "allow")
    shell("am", "start", "-W", "-n", ACT)
    wait_for("Settings")

def seed():
    archive = OUT / "fixture.zip"
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_STORED) as z:
        z.write(OUT / "before.apk", "compiled-baseline.apk")
        z.write("README.md", "README.md")
    shell("mkdir", "-p", "/sdcard/Download", "/sdcard/Archive")
    adb("push", str(archive), "/sdcard/Download/"+ORIGINAL)
    adb("push", str(archive), "/sdcard/Archive/"+COPY)
    adb("push", "README.md", "/sdcard/Download/verification-readme.txt")
    print("Real fixture archive bytes:", archive.stat().st_size, flush=True)

def review(version, mode, size):
    wide = mode == "inner"
    start(version, size)
    nav = "Home" if version == "before" else "Storage"
    if version == "before":
        click(nav, bottom=True)
    click("Analyze storage")
    target = "Exact duplicates" if version == "before" else "Scanned files"
    scroll_to(target, size)
    shell("input","swipe",str(size[0]//2),str(size[1]//3),str(size[0]//2),str(size[1]*4//5),"220")
    wait_for("Analyze storage")
    capture(f"{version}-{mode}-storage")
    if version == "after":
        tap(scroll_to("Archives",size))
        wait_for(ORIGINAL)
        wait_for(COPY)
        check_panes(capture(f"{version}-{mode}-archives"),wide)
    click("Files", bottom=True)
    click("Download")
    wait_for(ORIGINAL)
    tree = capture(f"{version}-{mode}-files")
    if version == "after":
        check_panes(tree,wide)
        click(ORIGINAL)
        wait_for("Open original")
        if not wide:
            wait_for("File details")
        tree=capture(f"{version}-{mode}-file-detail")
        if wide: check_panes(tree, True)
        else: click("Close")
    click(nav,bottom=True)
    tap(scroll_to("Exact duplicates" if version=="before" else "Exact copies",size))
    if version == "before":
        click("Review files",timeout=90)
    else:
        click(COPY,timeout=90)
    wait_for(ORIGINAL)
    wait_for(COPY)
    tree=capture(f"{version}-{mode}-copies")
    if version=="after": check_panes(tree,wide)
    print("PASS:",version,mode,"storage, browsing, duplicate membership",flush=True)

def main():
    seed()
    for version in ("before","after"):
        adb("install","-r",str(OUT/(version+".apk")))
        for mode,size in (("cover",(1080,2400)),("inner",(2100,2340))):
            review(version,mode,size)
    print("PASS: all four installed-app layout reviews",flush=True)

if __name__=="__main__":
    try:
        main()
    except Exception:
        try:
            capture("failure")
            (OUT/"logcat.txt").write_text(adb("logcat","-d","-t","700"))
        except Exception as e:
            print("Could not capture failure:",e,flush=True)
        raise
