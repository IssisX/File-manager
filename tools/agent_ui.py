#!/usr/bin/env python3
"""Agent-facing ADB UI tool. Requires a disposable Android emulator, never a real phone."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

PKG = "com.issisx.filemanager"
ACTIVITY = PKG + "/.RecoveryActivity"
APK = Path("app/build/outputs/apk/debug/app-debug.apk")
PROFILES = {"cover": "1080x2400", "inner": "2100x2340"}
SCREENS = ("storage", "files", "files-grid", "largest", "goals", "groups", "settings", "index")


def run(*args, timeout=60):
    return subprocess.check_output(args, timeout=timeout)


class Device:
    def __init__(self, serial):
        devices = [line.split() for line in run("adb", "devices").decode().splitlines()[1:]]
        emulators = [d[0] for d in devices if len(d) >= 2 and d[1] == "device"
                     and d[0].startswith("emulator-")]
        if serial is None and len(emulators) == 1:
            serial = emulators[0]
        if serial not in emulators:
            raise RuntimeError("Start one disposable emulator or specify --serial emulator-N")
        self.serial = serial
        if self.shell("getprop", "ro.kernel.qemu").strip() != b"1":
            raise RuntimeError("Refusing non-emulator device")

    def adb(self, *args, timeout=60):
        return run("adb", "-s", self.serial, *map(str, args), timeout=timeout)

    def shell(self, *args, timeout=60):
        return self.adb("shell", shlex.join(map(str, args)), timeout=timeout)

    def dump(self):
        path = "/data/local/tmp/filemanager-agent-ui.xml"
        self.shell("uiautomator", "dump", path, timeout=25)
        data = self.adb("exec-out", "cat", path)
        ET.fromstring(data)
        return data

    @staticmethod
    def bounds(node):
        values = list(map(int, re.findall(r"\d+", node.get("bounds", ""))))
        if len(values) == 4 and values[2] > values[0] and values[3] > values[1]:
            return values
        return None

    def wait(self, label, seconds=45, scroll=False):
        deadline = time.monotonic() + seconds
        swipes = 0
        while time.monotonic() < deadline:
            try:
                root = ET.fromstring(self.dump())
                matches = [n for n in root.iter("node")
                           if label in (n.get("text"), n.get("content-desc"))
                           and n.get("enabled") != "false" and self.bounds(n)]
                if matches:
                    # Prefer an actionable navigation control over a duplicate page heading.
                    matches.sort(key=lambda n: n.get("clickable") != "true")
                    return self.bounds(matches[0])
                if scroll and swipes < 8:
                    containers = [self.bounds(n) for n in root.iter("node")
                                  if n.get("scrollable") == "true"
                                  and n.get("package") == PKG and self.bounds(n)]
                    if containers:
                        x1, y1, x2, y2 = max(containers, key=lambda b: (b[2]-b[0])*(b[3]-b[1]))
                        x = (x1 + x2) // 2
                        height = y2 - y1
                        self.shell("input", "swipe", x, y1 + height * 4 // 5,
                                   x, y1 + height // 5, 400)
                        swipes += 1
            except (ET.ParseError, subprocess.SubprocessError):
                pass
            time.sleep(0.4)
        raise RuntimeError("Enabled visible control not found: " + label)

    def tap(self, label, scroll=False):
        x1, y1, x2, y2 = self.wait(label, scroll=scroll)
        self.shell("input", "tap", (x1 + x2) // 2, (y1 + y2) // 2)

    def wait_checked(self, *labels, seconds=30):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            try:
                root = ET.fromstring(self.dump())
                checked = {n.get("content-desc") for n in root.iter("node")
                           if n.get("checked") == "true" and self.bounds(n)}
                if set(labels) <= checked:
                    return
            except (ET.ParseError, subprocess.SubprocessError):
                pass
            time.sleep(0.4)
        raise RuntimeError("Expected selected controls: " + ", ".join(labels))

    def launch(self):
        self.shell("appops", "set", "--uid", PKG, "MANAGE_EXTERNAL_STORAGE", "allow")
        self.shell("am", "start", "-W", "-n", ACTIVITY)

    def profile(self, name):
        self.shell("wm", "size", PROFILES[name])
        self.shell("wm", "density", "480")

    def seed(self):
        # Only generated fixtures, on an emulator. No user files or API accounts.
        target = "/sdcard/Download/AgentUiFixture"
        self.shell("mkdir", "-p", target + "/Reports", target + "/Archives")
        with tempfile.TemporaryDirectory() as folder:
            for name, contents in {
                "report.txt": b"Synthetic UI fixture: project report\n",
                "notes.txt": b"Separate synthetic notes\n",
                "sample.bin": bytes(range(256)) * 128,
                "Q4_2026_Tax_Invoice_Summary.pdf": b"%PDF-1.4 synthetic fixture\n" * 64,
                "Fold_Demo_Clip_2026.mp4": bytes(range(256)) * 256,
                "Project_Backup_Archive.zip": b"PK\x03\x04" + bytes(range(256)) * 96,
                "Whiteboard_Scan.jpg": b"\xff\xd8\xff\xe0" + bytes(range(256)) * 48,
            }.items():
                local = Path(folder) / name
                local.write_bytes(contents)
                staged = "/data/local/tmp/filemanager-agent-" + name
                self.adb("push", str(local), staged)
                self.shell("cp", staged, target + "/" + name)
                self.shell("rm", staged)
                if int(self.shell("stat", "-c", "%s", target + "/" + name)) != len(contents):
                    raise RuntimeError("Fixture verification failed: " + name)

    def capture(self, output):
        output = Path(output)
        output.parent.mkdir(parents=True, exist_ok=True)
        # The PNG is the actual emulator framebuffer, not a reconstruction.
        png = self.adb("exec-out", "screencap", "-p")
        if not png.startswith(b"\x89PNG\r\n\x1a\n"):
            raise RuntimeError("ADB did not return a PNG")
        output.with_suffix(".png").write_bytes(png)
        # A hierarchy is a separate observation, not a claim of exact temporal alignment.
        output.with_suffix(".xml").write_bytes(self.dump())
        print(str(output.with_suffix(".png")), flush=True)


def suite(device, out, profile, screen="all"):
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    device.adb("install", "-r", str(APK), timeout=120)
    device.seed()
    provenance = {
        "commit": run("git", "rev-parse", "HEAD").decode().strip(),
        "apk_sha256": hashlib.sha256(APK.read_bytes()).hexdigest(),
        "emulator": device.serial,
        "api": device.shell("getprop", "ro.build.version.sdk").decode().strip(),
        "profiles": [profile] if profile != "both" else list(PROFILES),
        "screens": list(SCREENS) if screen == "all" else [screen],
        "fixture_data": "synthetic; no production accounts or user files",
        "display_note": "emulated viewport sizes, not physical fold hardware",
    }
    (out / "provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
    try:
        for size in provenance["profiles"]:
            device.shell("am", "force-stop", PKG)
            device.profile(size)
            device.launch()
            device.wait("Internal storage")
            selected = provenance["screens"]
            def capture(name):
                if name in selected:
                    device.capture(out / (size + "-" + name))

            capture("storage")
            if "files" in selected or "files-grid" in selected:
                device.tap("Files")
                device.tap("Download", scroll=True)
                device.tap("AgentUiFixture", scroll=True)
                device.wait("Archives")
                capture("files")
                device.tap("Select folder Archives")
                device.tap("Select folder Reports")
                device.wait_checked("Select folder Archives", "Select folder Reports")
                if "files" in selected:
                    device.capture(out / (size + "-files-selected"))
                if "files-grid" in selected:
                    device.tap("Grid")
                    device.wait("List")
                    device.wait_checked("Select folder Archives", "Select folder Reports")
                    device.capture(out / (size + "-grid-selected"))
                if "files" in selected:
                    device.tap("Selected item actions")
                    device.tap("Delete from device…")
                    device.wait("Delete folders", seconds=60)
                    device.capture(out / (size + "-folder-delete-review"))
                    # Observe the real review without approving deletion.
                    device.tap("Cancel")
                device.tap("Clear selection")
                if "files-grid" in selected:
                    device.wait("List")
                    capture("files-grid")
                    device.tap("List")
                    device.wait("Grid")
            if "largest" in selected:
                device.tap("Storage")
                device.tap("Largest files", scroll=True)
                device.wait("Upload listed")
                capture("largest")
            if "goals" in selected:
                device.tap("Storage")
                device.tap("Goal planner", scroll=True)
                device.wait("File management goal")
                capture("goals")
                device.tap("Organize docs")
                device.tap("Build local plan ($0)", scroll=True)
                device.wait("‹ All plans", seconds=120)
                device.wait("Coverage", seconds=45)
                device.wait("Q4_2026_Tax_Invoice_Summary.pdf", seconds=30)
                device.capture(out / (size + "-goal-result"))
                device.tap("‹ All plans")
            if "groups" in selected:
                device.tap("Storage")
                device.tap("More tools", scroll=True)
                device.tap("Claude file groups · paid")
                device.wait("Organize with Claude")
                capture("groups")
                # Without an API key, Claude explains itself; nothing is sent.
                device.tap("Organize with Claude")
                device.wait("Claude is optional")
                device.capture(out / (size + "-claude-optional"))
                device.tap("Not now")
            if "settings" in selected or "index" in selected:
                device.tap("Settings")
                device.wait("Open search index")
                capture("settings")
                if "index" in selected:
                    device.tap("Open search index", scroll=True)
                    device.wait("Index device files")
                    capture("index")
        print("AGENT_UI_CAPTURE_PASS", flush=True)
    except Exception:
        # Capture failures too, without converting a failed interaction into success.
        try:
            device.capture(out / "failure")
        except Exception as capture_error:
            print("Failure capture unavailable:", capture_error, flush=True)
        (out / "logcat.txt").write_bytes(device.adb("logcat", "-d", "-t", "500"))
        raise
    finally:
        device.shell("wm", "size", "reset")
        device.shell("wm", "density", "reset")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="emulator serial; required if multiple emulators")
    commands = parser.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("prepare", help="install current debug APK and seed fixture")
    prepare.add_argument("--apk", type=Path, default=APK)
    prepare.add_argument("--profile", choices=PROFILES, default="cover")
    cap = commands.add_parser("capture", help="save current screen and UI hierarchy")
    cap.add_argument("output", type=Path, help="output basename (PNG/XML)")
    tap = commands.add_parser("tap", help="tap exact visible text or accessibility label")
    tap.add_argument("label")
    tap.add_argument("--scroll", action="store_true", help="search down the visible scrollable container")
    xy = commands.add_parser("tap-xy", help="tap actual screenshot coordinates")
    xy.add_argument("x", type=int)
    xy.add_argument("y", type=int)
    swipe = commands.add_parser("swipe")
    for n in ("x1", "y1", "x2", "y2"):
        swipe.add_argument(n, type=int)
    wait = commands.add_parser("wait")
    wait.add_argument("label")
    txt = commands.add_parser("text", help="type simple ASCII text into the focused input")
    txt.add_argument("value")
    commands.add_parser("back")
    commands.add_parser("hierarchy")
    screens = commands.add_parser("suite", help="capture standard screens on fixture data")
    screens.add_argument("--output", type=Path, default=Path("ui-evidence"))
    screens.add_argument("--profile", choices=["both", *PROFILES], default="both")
    screens.add_argument("--screen", choices=["all", *SCREENS], default="all")
    args = parser.parse_args()
    device = Device(args.serial)
    if args.command == "prepare":
        device.adb("install", "-r", str(args.apk), timeout=120)
        device.profile(args.profile)
        device.seed()
        device.launch()
    elif args.command == "capture":
        device.capture(args.output)
    elif args.command == "tap":
        device.tap(args.label, scroll=args.scroll)
    elif args.command == "tap-xy":
        device.shell("input", "tap", args.x, args.y)
    elif args.command == "swipe":
        device.shell("input", "swipe", args.x1, args.y1, args.x2, args.y2, 350)
    elif args.command == "wait":
        print(device.wait(args.label))
    elif args.command == "text":
        if not re.fullmatch(r"[A-Za-z0-9 ._/-]+", args.value):
            parser.error("text supports letters, numbers, spaces, and ._/- only")
        device.shell("input", "text", args.value.replace(" ", "%s"))
    elif args.command == "back":
        device.shell("input", "keyevent", "KEYCODE_BACK")
    elif args.command == "hierarchy":
        print(device.dump().decode())
    elif args.command == "suite":
        suite(device, args.output, args.profile, args.screen)


if __name__ == "__main__":
    main()
