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
# Keep the intended 360x800 and 700x780 dp layouts below the hosted
# emulator's 1920px display cap. Verify the framebuffer, not just wm size.
PROFILES = {"cover": "864x1920", "inner": "1680x1872"}
DENSITY = 384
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
                checked = {n.get("content-desc") or n.get("text") for n in root.iter("node")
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
        self.shell("wm", "density", str(DENSITY))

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


def multipage_pdf(pages, seed):
    """A real text PDF with many lines per page, like a statement or manual."""
    words = ("invoice tax budget falcon launch quarter summary contract payment receipt "
             "schedule review project account balance report meeting travel insurance").split()
    objs = [b"<< /Type /Catalog /Pages 2 0 R >>", None]
    kids = []
    for n in range(pages):
        lines = []
        for k in range(40):
            line = " ".join(words[(seed * 7 + n * 13 + k * 3 + j) % len(words)] for j in range(11))
            lines.append(f"({line} {n}-{k}) Tj 0 -16 Td")
        stream = ("BT /F1 11 Tf 54 750 Td " + " ".join(lines) + " ET").encode()
        page_id = len(objs) + 1
        objs.append(f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents {page_id + 1} 0 R "
                    f"/Resources << /Font << /F1 FONT 0 R >> >> >>".encode())
        objs.append(b"<< /Length " + str(len(stream)).encode() + b" >>\nstream\n" + stream + b"\nendstream")
        kids.append(page_id)
    font_id = len(objs) + 1
    objs.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    objs[1] = (f"<< /Type /Pages /Kids [{' '.join(f'{k} 0 R' for k in kids)}] /Count {pages} >>").encode()
    objs = [o.replace(b"FONT", str(font_id).encode()) for o in objs]
    out = bytearray(b"%PDF-1.4\n")
    offsets = []
    for n, body in enumerate(objs, 1):
        offsets.append(len(out))
        out += f"{n} 0 obj\n".encode() + body + b"\nendobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n".encode()
    for o in offsets:
        out += f"{o:010d} 00000 n \n".encode()
    out += f"trailer\n<< /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
    return bytes(out)


def index_rate(device, out):
    """Times content indexing on a phone-like mix: camera photos, screenshots with text,
    multi-page PDFs, notes and code, chat images, and tens of thousands of other files.
    Reads the app's own index database at fixed times and reports files finished per minute."""
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    report = {"commit": run("git", "rev-parse", "HEAD").decode().strip()}
    t0 = time.monotonic()
    plan = []  # (local file, device folder, name pattern, copies)
    with tempfile.TemporaryDirectory() as folder:
        folder = Path(folder)
        for i in range(4):
            p = folder / f"photo{i}.jpg"
            subprocess.check_call(["convert", "-size", "1000x750", "plasma:fractal", "-seed", str(i),
                                   "-resize", "4000x3000!", "-attenuate", "0.4", "+noise", "Gaussian",
                                   "-quality", "90", str(p)])
            plan.append((p, "DCIM/Camera", "IMG_2025%04d_" + str(i) + ".jpg", 40))
        for i in range(3):
            p = folder / f"shot{i}.png"
            lines = "\n".join(["Order #%d confirmed" % (4400 + i), "Delivery Tuesday", "Total $%d.42" % (80 + i),
                               "Contact support about the Falcon", "invoice and the tax summary", "for quarter %d." % (i + 1)] * 5)
            subprocess.check_call(["convert", "-size", "1080x2400", "xc:white", "-fill", "black",
                                   "-pointsize", "44", "-annotate", "+60+120", lines, str(p)])
            plan.append((p, "Pictures/Screenshots", "Screenshot_2025%04d_" + str(i) + ".png", 40))
        for i in range(3):
            p = folder / f"chat{i}.jpg"
            subprocess.check_call(["convert", "-size", "640x480", "plasma:", "-seed", str(50 + i),
                                   "-resize", "1280x960!", "-quality", "80", str(p)])
            plan.append((p, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images",
                         "IMG-2025-WA%04d_" + str(i) + ".jpg", 100))
        for i, pages in enumerate((4, 18, 60)):
            p = folder / f"doc{i}.pdf"
            p.write_bytes(multipage_pdf(pages, i))
            plan.append((p, "Documents/Statements", "Statement_%04d_" + str(i) + ".pdf", 14))
        for i in range(2):
            p = folder / f"notes{i}.txt"
            p.write_text((f"Meeting notes {i}: budget review, tax filing, Falcon launch plan, travel. " * 60))
            plan.append((p, "Documents/Notes", "note_%04d_" + str(i) + ".txt", 120))
        p = folder / "module.js"
        p.write_text("export function falcon(a, b) { return a + b; } // budget helper\n" * 80)
        plan.append((p, "Documents/Code/app/src", "module_%04d.js", 150))
        script = ["set -e"]
        for local, dev_dir, pattern, copies in plan:
            staged = "/data/local/tmp/fm-" + local.name
            device.adb("push", str(local), staged, timeout=300)
            script.append("mkdir -p " + shlex.quote("/sdcard/" + dev_dir))
            for c in range(copies):
                script.append(f"cp {staged} " + shlex.quote(f"/sdcard/{dev_dir}/" + (pattern % c)))
        # Everything else on a phone that has no text to read: music, video, app data, project assets.
        filler = [("Music/Library", "track_{:05d}.mp3", 12000), ("Movies/Clips", "clip_{:05d}.mp4", 3000),
                  ("Download/MU3D-Package/Assets", "asset_{:05d}.meta", 25000), ("Download/Apps", "app_{:05d}.apk", 2000)]
        for base, pattern, count in filler:
            for d in range((count + 399) // 400):
                sub = f"/sdcard/{base}/group_{d:04d}"
                names = [pattern.format(d * 400 + k) for k in range(min(400, count - d * 400))]
                script.append(f"mkdir -p {shlex.quote(sub)} && cd {shlex.quote(sub)} && touch "
                              + " ".join(shlex.quote(n) for n in names))
        (folder / "seed.sh").write_text("\n".join(script) + "\n")
        device.adb("push", str(folder / "seed.sh"), "/data/local/tmp/fm-seed.sh")
        device.shell("sh", "/data/local/tmp/fm-seed.sh", timeout=1800)
    report["readable_files_seeded"] = sum(c for _, _, _, c in plan)
    report["other_files_seeded"] = 42000
    report["seed_seconds"] = round(time.monotonic() - t0)
    device.adb("install", "-r", str(APK), timeout=120)
    device.profile("cover")
    device.adb("logcat", "-c")

    def db_counts():
        db = out / "index.db"
        for suffix in ("", "-wal"):
            try:
                data = device.adb("exec-out", "run-as", PKG, "cat", "databases/intelligence.db" + suffix, timeout=120)
            except subprocess.SubprocessError:
                data = b""
            Path(str(db) + suffix).write_bytes(data)
        Path(str(db) + "-shm").unlink(missing_ok=True)
        import sqlite3
        try:
            con = sqlite3.connect(str(db))
            states = dict(con.execute("SELECT state, count(*) FROM files GROUP BY state").fetchall())
            kinds = dict(con.execute(
                "SELECT CASE WHEN path LIKE 'DCIM/Camera/%' THEN 'camera' WHEN path LIKE 'Pictures/Screenshots/%' THEN 'screenshots' "
                "WHEN path LIKE '%WhatsApp Images%' THEN 'chat_images' WHEN path LIKE '%.pdf' THEN 'pdf' "
                "WHEN path LIKE '%.txt' OR path LIKE '%.js' THEN 'text' ELSE 'other' END k, count(*) "
                "FROM files WHERE state IN ('indexed','partial','embedding_error','empty') GROUP BY k").fetchall())
            chunks = con.execute("SELECT count(*), count(vector) FROM chunks").fetchone()
            con.close()
            return {"states": states, "readable_done_by_kind": kinds, "chunks": chunks[0], "vectors": chunks[1]}
        except Exception as e:
            return {"error": repr(e)}

    def texts():
        try:
            root = ET.fromstring(device.dump())
            return [n.get("text") for n in root.iter("node") if n.get("text")]
        except Exception as e:
            return [repr(e)]

    samples = report["samples"] = []
    try:
        device.launch()
        start = time.monotonic()
        for at in (60, 120, 240, 420, 600, 900):
            time.sleep(max(0, at - (time.monotonic() - start)))
            status = [x for x in texts() if "searchable" in x or "files" in x.lower() or "Text search" in x or "checked" in x][:4]
            sample = {"t": at, "status": status, **db_counts()}
            samples.append(sample)
            print("INDEX_RATE_SAMPLE", json.dumps(sample), flush=True)
            if at in (120, 600):
                device.capture(out / f"indexrate-{at}s")
    finally:
        log = device.adb("logcat", "-d", timeout=120).decode(errors="replace")
        report["crash_lines"] = [l for l in log.splitlines()
                                 if any(k in l for k in ("OutOfMemory", "FATAL", "ANR in"))][:40]
        report["index_log"] = [l for l in log.splitlines() if "FmIndex" in l][-40:]
        (out / "logcat.txt").write_text(log[-400_000:])
        (out / "indexrate-report.json").write_text(json.dumps(report, indent=2))
        print("INDEX_RATE_REPORT_BEGIN\n" + json.dumps(report, indent=1) + "\nINDEX_RATE_REPORT_END", flush=True)


def suite(device, out, profile, screen="all"):
    if screen == "indexrate":
        return index_rate(device, out)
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
        "density_dpi": DENSITY,
        "framebuffers": {},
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

            png = device.adb("exec-out", "screencap", "-p")
            width = int.from_bytes(png[16:20], "big")
            height = int.from_bytes(png[20:24], "big")
            actual = f"{width}x{height}"
            provenance["framebuffers"][size] = actual
            (out / "provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
            if actual != PROFILES[size]:
                raise RuntimeError(f"{size}: expected {PROFILES[size]}, captured {actual}")
            if "storage" in selected or "index" in selected:
                device.capture(out / (size + "-storage"))
                device.tap("Activity")
                device.wait("Finding your files")
                device.capture(out / (size + "-activity"))
                device.tap("Close")
                device.wait("Internal storage")
                device.capture(out / (size + "-storage-return"))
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
                    device.tap("View, currently list. Switch to grid")
                    device.wait("View, currently grid. Switch to list")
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
                    device.wait("View, currently grid. Switch to list")
                    capture("files-grid")
                    device.tap("View, currently grid. Switch to list")
                    device.wait("View, currently list. Switch to grid")
            if "largest" in selected:
                device.tap("Storage")
                device.tap("Largest files", scroll=True)
                device.wait("More ▾")
                capture("largest")
            if "goals" in selected:
                device.tap("Storage")
                device.tap("Goal planner", scroll=True)
                device.wait("File management goal")
                capture("goals")
                device.tap("Organize docs")
                device.tap("Build local plan ($0)", scroll=True)
                device.wait("‹ All plans", seconds=120)
                device.wait("Files checked", seconds=45)
                device.capture(out / (size + "-goal-result"))
                device.wait("Q4_2026_Tax_Invoice_Summary.pdf", seconds=30, scroll=True)
                device.capture(out / (size + "-goal-actions"))
                # The bottom tabs remain available even when the result is scrolled.
            if "groups" in selected:
                device.tap("Storage")
                device.tap("Claude groups", scroll=True)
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
                device.capture(out / (size + "-settings"))
                if "index" in selected:
                    device.tap("Open search index", scroll=True)
                    device.wait("Check for new files", seconds=90)
                    capture("index")
                    # Exercise the real preference and restore it from the index screen.
                    # This suite only runs on a disposable emulator with synthetic files.
                    device.tap("Settings")
                    device.wait_checked("Read new files automatically")
                    device.tap("Read new files automatically")
                    device.tap("Open search index", scroll=True)
                    device.wait("Resume indexing")
                    device.capture(out / (size + "-index-paused"))
                    device.tap("Resume indexing")
                    device.wait("Check for new files", seconds=90)
                    device.capture(out / (size + "-index-resumed"))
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
    screens.add_argument("--screen", choices=["all", "indexrate", *SCREENS], default="all")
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
