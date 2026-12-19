#!/usr/bin/env python3
"""Agent-facing ADB UI tool. Requires a disposable Android emulator, never a real phone."""
import argparse
import hashlib
import json
import os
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


# Scan-rate fixture: about 246k empty files in about 19k folders, the shape of a big phone (~14 files a
# folder). The robot fixture has 400 files a folder, which hides the per-folder cost of the file scan.
SCAN_TOP, SCAN_MID, SCAN_LEAF, SCAN_PER_LEAF, SCAN_FLAT = 40, 30, 15, 13, 12_000
SCAN_ROOT = "/sdcard/ScanRate"


def build_scan_fixture(folder):
    """Generic names only: the repo is public."""
    lines = ["set -e"]
    files = 0
    for t in range(SCAN_TOP):
        for m in range(SCAN_MID):
            base = f"{SCAN_ROOT}/top_{t:02d}/mid_{m:02d}"
            leaves = [f"{base}/leaf_{x:02d}" for x in range(SCAN_LEAF)]
            names = " ".join(f"f_{k:02d}.dat" for k in range(SCAN_PER_LEAF))
            lines.append("mkdir -p " + " ".join(leaves) + " && " + " && ".join(f"cd {d} && touch {names}" for d in leaves))
            files += SCAN_LEAF * SCAN_PER_LEAF
    flat = f"{SCAN_ROOT}/flat"
    for start in range(0, SCAN_FLAT, 500):
        lines.append(f"mkdir -p {flat} && cd {flat} && touch "
                     + " ".join(f"img_{k:05d}.jpg" for k in range(start, min(SCAN_FLAT, start + 500))))
    files += SCAN_FLAT
    folders = 2 + SCAN_TOP + SCAN_TOP * SCAN_MID * (1 + SCAN_LEAF)
    (Path(folder) / "scan-seed.sh").write_text("\n".join(lines) + "\n")
    return files, folders


def scan_rate(device, out):
    """Times the app's file scan at phone scale: first launch, reopen, and reopen after a few changes
    (new, deleted, renamed and edited files, a new and a deleted folder), then checks the saved catalog
    picked up every change. Emulator numbers, not a phone."""
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    report = {"commit": run("git", "rev-parse", "HEAD").decode().strip(),
              "note": "Emulator on a shared CI machine: compare runs with each other, not with a phone."}
    t0 = time.monotonic()
    with tempfile.TemporaryDirectory() as folder:
        files, folders = build_scan_fixture(folder)
        device.adb("push", str(Path(folder) / "scan-seed.sh"), "/data/local/tmp/fm-scan-seed.sh")
        device.shell("sh", "/data/local/tmp/fm-scan-seed.sh", timeout=3000)
    report.update(seed_seconds=round(time.monotonic() - t0), files_seeded=files, folders_seeded=folders)
    try:
        report["device_file_count"] = int(device.adb("shell", "find /sdcard/ -type f | wc -l", timeout=900).strip())
    except (ValueError, subprocess.SubprocessError) as e:
        report["device_file_count"] = repr(e)
    print("SCAN_RATE_SEEDED", json.dumps(report), flush=True)
    device.adb("install", "-r", str(APK), timeout=120)
    device.shell("svc", "power", "stayon", "true")
    device.profile("cover")

    def fields(line):
        return {k: v for k, v in re.findall(r"(\w+)=(\S+)", line)}

    def timed(label, cap_s):
        device.shell("am", "force-stop", PKG)
        device.adb("logcat", "-c")
        start = time.monotonic()
        device.launch()
        result = {"run": label, "done": False}
        lines = []
        while time.monotonic() - start < cap_s:
            time.sleep(3)
            log = device.adb("logcat", "-d", "-s", "FmScan:I", timeout=60).decode(errors="replace")
            lines = [l.split("FmScan", 1)[1].lstrip(" :") for l in log.splitlines() if "FmScan" in l]
            done = [fields(l) for l in lines if l.startswith("done ") and fields(l).get("pending") == "0"]
            if done:
                result.update(done=True, wall_s=round(time.monotonic() - start, 1), last=done[-1])
                break
        progress = [fields(l) for l in lines if l.startswith("progress ")]
        if progress and not result["done"]:
            first, last = progress[0], progress[-1]
            ms = int(last["ms"]) - int(first["ms"])
            gone = int(first["pending"]) - int(last["pending"])
            result.update(after_s=round(time.monotonic() - start), last=last,
                          folders_per_s=round(gone * 1000 / ms, 1) if ms > 0 else None)
        result["log"] = lines[:4] + (["..."] if len(lines) > 12 else []) + lines[-8:]
        print("SCAN_RATE_RUN", json.dumps(result), flush=True)
        report.setdefault("runs", []).append(result)
        return result

    def catalog_rows(where, args=()):
        db = out / "file_catalog.db"
        for suffix in ("", "-wal"):
            try:
                data = device.adb("exec-out", "run-as", PKG, "cat", "databases/file_catalog.db" + suffix, timeout=120)
            except subprocess.SubprocessError:
                data = b""
            Path(str(db) + suffix).write_bytes(data)
        Path(str(db) + "-shm").unlink(missing_ok=True)
        import sqlite3
        con = sqlite3.connect(str(db))
        try:
            return con.execute("SELECT path, bytes FROM files WHERE " + where, args).fetchall()
        finally:
            con.close()

    try:
        timed("first launch", 20 * 60)
        timed("reopen", 20 * 60)
        r = "ScanRate"
        changes = [
            f"mkdir -p {SCAN_ROOT}/top_03/mid_04/leaf_new && cd {SCAN_ROOT}/top_03/mid_04/leaf_new && touch "
            + " ".join(f"n_{k:02d}.dat" for k in range(30)),
            f"cd {SCAN_ROOT}/top_05/mid_06/leaf_07 && touch extra_0.dat extra_1.dat extra_2.dat extra_3.dat extra_4.dat",
            f"rm {SCAN_ROOT}/top_07/mid_08/leaf_09/f_00.dat {SCAN_ROOT}/top_07/mid_08/leaf_09/f_01.dat {SCAN_ROOT}/top_07/mid_08/leaf_09/f_02.dat",
            f"rm -r {SCAN_ROOT}/top_09/mid_10/leaf_11",
            f"echo edited-in-place >> {SCAN_ROOT}/top_11/mid_12/leaf_13/f_05.dat",
            f"mv {SCAN_ROOT}/top_13/mid_14/leaf_02/f_00.dat {SCAN_ROOT}/top_13/mid_14/leaf_02/renamed.dat",
        ]
        device.shell("am", "force-stop", PKG)
        for c in changes:
            device.adb("shell", c, timeout=120)
        time.sleep(5)
        result = timed("reopen after changes", 12 * 60)
        checks = {
            "new folder: 30 files": len(catalog_rows("path LIKE ?", (f"{r}/top_03/mid_04/leaf_new/%",))) == 30,
            "5 new files in an old folder": len(catalog_rows("path LIKE ?", (f"{r}/top_05/mid_06/leaf_07/extra_%",))) == 5,
            "3 deleted files gone": not catalog_rows("path IN (?,?,?)", tuple(f"{r}/top_07/mid_08/leaf_09/f_0{k}.dat" for k in range(3))),
            "deleted folder gone": not catalog_rows("path LIKE ?", (f"{r}/top_09/mid_10/leaf_11/%",)),
            "edited file has its new size": catalog_rows("path=?", (f"{r}/top_11/mid_12/leaf_13/f_05.dat",)) == [(f"{r}/top_11/mid_12/leaf_13/f_05.dat", 16)],
            "renamed file under its new name only": len(catalog_rows("path=?", (f"{r}/top_13/mid_14/leaf_02/renamed.dat",))) == 1
                and not catalog_rows("path=?", (f"{r}/top_13/mid_14/leaf_02/f_00.dat",)),
            "untouched files still listed": len(catalog_rows("path LIKE ?", (f"{r}/top_39/mid_29/%",))) == SCAN_LEAF * SCAN_PER_LEAF,
        }
        result["checks"] = checks
        print("SCAN_RATE_CHECKS", json.dumps(checks), flush=True)
        # A file edited in place that Android's media index didn't report is caught when its folder's turn
        # comes (each open lists the folders listed longest ago). Count the opens that takes.
        edited = f"{r}/top_11/mid_12/leaf_13/f_05.dat"
        opens = 0
        while catalog_rows("path=? AND bytes=16", (edited,)) == [] and opens < 30:
            opens += 1
            timed(f"reopen {opens + 1} after changes", 3 * 60)
        report["edited_file_caught_after_opens"] = opens + 1 if catalog_rows("path=? AND bytes=16", (edited,)) else None
        print("SCAN_RATE_EDIT_CAUGHT", report["edited_file_caught_after_opens"], flush=True)
    finally:
        log = device.adb("logcat", "-d", timeout=180).decode(errors="replace")
        (out / "logcat.txt").write_text(log[-2_000_000:])
        report["crash_lines"] = [l for l in log.splitlines() if "FATAL EXCEPTION" in l or "ANR in " + PKG in l][:20]
        (out / "scanrate-report.json").write_text(json.dumps(report, indent=2))
        print("SCAN_RATE_REPORT_BEGIN\n" + json.dumps(report, indent=1) + "\nSCAN_RATE_REPORT_END", flush=True)


def build_index_fixture(folder):
    """The scan-rate shape (about 246k files in about 19k folders), but 3 of the 13 files in each leaf
    folder are short notes the text search reads: about 54k readable files. Generic words only."""
    lines = ["set -e"]
    readable = 0
    for t in range(SCAN_TOP):
        for m in range(SCAN_MID):
            base = f"{SCAN_ROOT}/top_{t:02d}/mid_{m:02d}"
            leaves = [f"{base}/leaf_{x:02d}" for x in range(SCAN_LEAF)]
            names = " ".join(f"f_{k:02d}.dat" for k in range(3, SCAN_PER_LEAF))
            steps = []
            for x, d in enumerate(leaves):
                notes = " && ".join(
                    f"echo 'Notes {t} {m} {x} {k}: budget review, quarter planning, travel receipts and the "
                    f"launch schedule for team {t * 1000 + m * 15 + x}.' > n_{k:02d}.txt" for k in range(3))
                steps.append(f"cd {d} && touch {names} && {notes}")
                readable += 3
            lines.append("mkdir -p " + " ".join(leaves) + " && " + " && ".join(steps))
    flat = f"{SCAN_ROOT}/flat"
    for start in range(0, SCAN_FLAT, 500):
        lines.append(f"mkdir -p {flat} && cd {flat} && touch "
                     + " ".join(f"img_{k:05d}.jpg" for k in range(start, min(SCAN_FLAT, start + 500))))
    files = SCAN_TOP * SCAN_MID * SCAN_LEAF * SCAN_PER_LEAF + SCAN_FLAT
    (Path(folder) / "index-seed.sh").write_text("\n".join(lines) + "\n")
    return files, readable


def index_reopen(device, out):
    """Does text search build on what it saved? Lets it read for a while at phone scale, leaves the app,
    then reopens it twice (warm, then cold) and records how long each reopen takes before it reads a new
    file, how many files it re-checked on disk first, and what the status strip said meanwhile.
    Emulator numbers, not a phone."""
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    report = {"commit": run("git", "rev-parse", "HEAD").decode().strip(),
              "note": "Emulator on a shared CI machine: compare runs with each other, not with a phone."}
    t0 = time.monotonic()
    with tempfile.TemporaryDirectory() as folder:
        files, readable = build_index_fixture(folder)
        device.adb("push", str(Path(folder) / "index-seed.sh"), "/data/local/tmp/fm-index-seed.sh")
        device.shell("sh", "/data/local/tmp/fm-index-seed.sh", timeout=3600)
    report.update(seed_seconds=round(time.monotonic() - t0), files_seeded=files, readable_seeded=readable)
    print("INDEX_REOPEN_SEEDED", json.dumps(report), flush=True)
    device.adb("install", "-r", str(APK), timeout=120)
    device.shell("svc", "power", "stayon", "true")
    device.profile("cover")

    def fields(line):
        return {k: v for k, v in re.findall(r"(\w+)=(\S+)", line)}

    def log_lines(tag):
        log = device.adb("logcat", "-d", "-s", tag + ":I", timeout=60).decode(errors="replace")
        return [l.split(tag, 1)[1].lstrip(" :") for l in log.splitlines() if tag in l]

    def strip_texts():
        try:
            root = ET.fromstring(device.dump())
        except Exception as e:
            return [repr(e)]
        keep = ("searchable", "Getting ready", "checked", "Text search", "Making files")
        return [n.get("text") for n in root.iter("node") if n.get("text") and any(k in n.get("text") for k in keep)]

    def searchable_count():
        db = out / "intelligence.db"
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
            n = con.execute("SELECT count(*) FROM files WHERE state IN ('indexed','partial')").fetchone()[0]
            con.close()
            return n
        except Exception as e:
            return repr(e)

    def leave():
        device.shell("input", "keyevent", "KEYCODE_HOME")
        time.sleep(6)

    def reopen(label, cold):
        if cold:
            device.shell("am", "force-stop", PKG)
        device.adb("logcat", "-c")
        start = time.monotonic()
        device.launch()
        result = {"run": label, "searchable_before": report["searchable"][-1]["count"]}
        seen, samples = {}, []
        while time.monotonic() - start < 150:
            t = round(time.monotonic() - start, 1)
            if t < 75:
                texts = strip_texts()
                if texts and (not samples or samples[-1]["texts"] != texts):
                    samples.append({"t": t, "texts": texts})
            for line in log_lines("FmIndex"):
                for key in ("ready ", "first saved "):
                    if line.startswith(key) and key not in seen:
                        seen[key] = {"seen_at_s": t, **fields(line)}
            if "first saved " in seen and t >= 60:
                break
            time.sleep(2)
        result["ready"] = seen.get("ready ")
        result["first_saved"] = seen.get("first saved ")
        result["strip"] = samples
        result["index_log"] = log_lines("FmIndex")[:12]
        result["scan_log"] = [l for l in log_lines("FmScan") if not l.startswith("progress")][:6]
        leave()
        result["searchable_after"] = searchable_count()
        report["searchable"].append({"after": label, "count": result["searchable_after"]})
        print("INDEX_REOPEN_RUN", json.dumps(result), flush=True)
        report.setdefault("reopens", []).append(result)

    report["searchable"] = []
    try:
        device.shell("am", "force-stop", PKG)
        device.adb("logcat", "-c")
        start = time.monotonic()
        device.launch()
        first = {"run": "first launch"}
        while time.monotonic() - start < 25 * 60:
            time.sleep(5)
            index = log_lines("FmIndex")
            if any(l.startswith("first saved ") for l in index):
                first["first_saved_at_s"] = round(time.monotonic() - start)
                break
        first["scan_log"] = [l for l in log_lines("FmScan") if not l.startswith("progress")][:6]
        # Let it read for a while, as a person would before leaving the app.
        time.sleep(150)
        first["strip_before_leaving"] = strip_texts()
        first["index_log"] = log_lines("FmIndex")[:12]
        leave()
        report["searchable"].append({"after": "first launch", "count": searchable_count()})
        print("INDEX_REOPEN_RUN", json.dumps(first), flush=True)
        report["first"] = first
        reopen("warm reopen (back to the app)", cold=False)
        reopen("cold reopen (app was closed)", cold=True)
    finally:
        log = device.adb("logcat", "-d", timeout=180).decode(errors="replace")
        (out / "logcat.txt").write_text(log[-2_000_000:])
        report["crash_lines"] = [l for l in log.splitlines() if "FATAL EXCEPTION" in l or "ANR in " + PKG in l][:20]
        (out / "indexreopen-report.json").write_text(json.dumps(report, indent=2))
        print("INDEX_REOPEN_REPORT_BEGIN\n" + json.dumps(report, indent=1) + "\nINDEX_REOPEN_REPORT_END", flush=True)


ROBOT_FILES = 200_000
# Loading rows a page shows while its own content is still coming. A step is "settled" once none is visible.
BUSY_MARKERS = ("Opening folder", "Calculating folder sizes", "Finding largest files", "Searching files",
                "Comparing files", "Reviewing storage", "Building plan", "Checking files")


def build_robot_fixture(folder):
    """About 200k made-up files shaped like a busy phone. Generic names only: the repo is public."""
    folder = Path(folder)
    media = folder / "media"
    media.mkdir()
    pushes = []  # (local file, device paths it is copied to)
    for i in range(6):
        p = media / f"photo{i}.jpg"
        subprocess.check_call(["convert", "-size", "800x600", "plasma:fractal", "-seed", str(i),
                               "-resize", "2400x1800!", "-quality", "85", str(p)])
        pushes.append((p, [f"DCIM/Camera/IMG_2025{i * 50 + k:04d}.jpg" for k in range(50)]))
    for i in range(3):
        p = media / f"clip{i}.mp4"
        subprocess.check_call(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i",
                               "testsrc=duration=4:size=1280x720:rate=30", "-pix_fmt", "yuv420p", str(p)])
        pushes.append((p, [f"DCIM/Camera/VID_2025111{i}_1200.mp4"]))
    for i, pages in enumerate((2, 8, 30)):
        p = media / f"doc{i}.pdf"
        p.write_bytes(multipage_pdf(pages, i))
        pushes.append((p, [f"Documents/Finance/Invoice_{1000 + i * 10 + k}.pdf" for k in range(10)]
                       + [f"Download/Invoice_{2000 + i * 3 + k}.pdf" for k in range(3)]))
    p = media / "notes.txt"
    p.write_text("Meeting notes: budget review, tax filing, launch plan, travel.\n" * 40)
    pushes.append((p, [f"Documents/Notes/notes_{k:03d}.txt" for k in range(60)]))
    import zipfile
    p = media / "backup.zip"
    with zipfile.ZipFile(p, "w") as z:
        z.write(media / "photo0.jpg", "photo0.jpg")
    pushes.append((p, ["Download/Photos_backup.zip"]))

    script = ["set -e"]
    # Large files are sparse so the emulator disk stays small; their sizes are real to the app.
    for dev, size in [("Download/Game-Assets-Pack.zip", 1_640_000_000),
                      ("Download/Game-Assets-Pack/Videos.zip", 1_640_000_000),
                      ("DCIM/Screen recordings/Screen_Recording_20240612_113500.mp4", 1_340_000_000),
                      ("Movies/Trip_2024.mp4", 1_070_000_000),
                      ("Download/Android_Studio_Backup.tar", 820_000_000),
                      ("Movies/Concert_4K.mp4", 640_000_000)]:
        script.append("mkdir -p " + shlex.quote("/sdcard/" + str(Path(dev).parent)))
        script.append(f"truncate -s {size} " + shlex.quote("/sdcard/" + dev))
    # One flat folder with thousands of entries, like a chat app's image folder, and a busy Download.
    flat = [("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images", "IMG-2025-WA{:05d}.jpg", 6000),
            ("Download", "download_{:05d}.bin", 1500)]
    # The bulk: deep project trees, caches, screenshots, music.
    trees = [("Download/Game-Assets-Pack/Assets", "asset_{:06d}.meta", 0.38),
             ("Documents/Code/app/node_modules", "module_{:06d}.js", 0.25),
             ("Pictures/Screenshots", "Screenshot_2025_{:06d}.png", 0.08),
             ("Music/Library", "track_{:06d}.mp3", 0.06),
             ("Documents/Archive", "record_{:06d}.txt", 0.13),
             ("Android/data/com.example.cache/files", "cache_{:06d}.dat", 0.10)]
    made = 0
    for base, pattern, count in flat:
        for start in range(0, count, 500):
            names = [pattern.format(k) for k in range(start, min(count, start + 500))]
            script.append(f"mkdir -p {shlex.quote('/sdcard/' + base)} && cd {shlex.quote('/sdcard/' + base)} && touch "
                          + " ".join(shlex.quote(n) for n in names))
            made += len(names)
    bulk = ROBOT_FILES - made - sum(len(d) for _, d in pushes) - 6
    for base, pattern, share in trees:
        count = int(bulk * share)
        per_dir = 400
        for d in range((count + per_dir - 1) // per_dir):
            sub = f"/sdcard/{base}/part_{d // 40:03d}/group_{d:04d}"
            names = [pattern.format(d * per_dir + k) for k in range(min(per_dir, count - d * per_dir))]
            script.append(f"mkdir -p {shlex.quote(sub)} && cd {shlex.quote(sub)} && touch "
                          + " ".join(shlex.quote(n) for n in names))
            made += len(names)
    (folder / "seed.sh").write_text("\n".join(script) + "\n")
    return pushes, made + sum(len(d) for _, d in pushes) + 6


class RobotWalk:
    """Taps through every screen like a person would and times what it sees.
    Times come from repeated UI dumps, so they are accurate to about one dump (1-2 s)."""

    def __init__(self, device, out, size, report):
        self.d, self.out, self.size, self.report = device, out, size, report
        self.steps = []
        self.n = 0
        self.rec_start = None
        self.pid = None

    def nodes(self):
        try:
            return list(ET.fromstring(self.d.dump()).iter("node"))
        except (ET.ParseError, subprocess.SubprocessError):
            return None

    @staticmethod
    def labels(nodes):
        return [x for n in nodes for x in (n.get("text"), n.get("content-desc")) if x]

    def gfx(self, reset=False):
        try:
            txt = self.d.shell("dumpsys", "gfxinfo", PKG, *(["reset"] if reset else []), timeout=30).decode(errors="replace")
        except subprocess.SubprocessError:
            return {}
        if reset:
            return {}

        def num(pattern):
            m = re.search(pattern, txt)
            return float(m.group(1)) if m else None
        return {"frames": num(r"Total frames rendered: (\d+)"),
                "janky_pct": num(r"Janky frames: \d+ \(([\d.]+)%\)"),
                "p90_ms": num(r"90th percentile: (\d+)ms"),
                "p99_ms": num(r"99th percentile: (\d+)ms"),
                "frozen": num(r"Number Frozen Frames: (\d+)")}

    def strip(self, labels):
        keys = ("Finding your files", "Making files searchable", "Search pass", "Text search", "Starting", "found")
        return [x for x in labels if any(k in x for k in keys)][:3]

    def fling(self, times=4):
        nodes = self.nodes() or []
        boxes = [Device.bounds(n) for n in nodes if n.get("scrollable") == "true" and n.get("package") == PKG]
        boxes = [b for b in boxes if b]
        if not boxes:
            return False
        x1, y1, x2, y2 = max(boxes, key=lambda b: (b[2] - b[0]) * (b[3] - b[1]))
        x, h = (x1 + x2) // 2, y2 - y1
        for _ in range(times):
            self.d.shell("input", "swipe", x, y1 + h * 17 // 20, x, y1 + h * 3 // 20, 120)
            time.sleep(0.6)
        return True

    def step(self, name, action, ready, timeout=60, required=True, fling=False, settle_busy=True):
        self.n += 1
        record = {"profile": self.size, "step": name, "required": required,
                  "video_at_s": round(time.monotonic() - self.rec_start, 1) if self.rec_start else None}
        self.gfx(reset=True)
        record["epoch_start"] = time.time()
        started = time.monotonic()
        try:
            if action:
                action()
        except Exception as e:  # A missing control is a finding, not a reason to stop the walk.
            record["action_error"] = str(e)[:200]
        # Screen times count from the last tap, not from the robot finding the buttons to tap.
        t0 = time.monotonic()
        record["taps_s"] = round(t0 - started, 1)
        first = settled = None
        busy_seen = []
        last = []
        while time.monotonic() - t0 < timeout:
            nodes = self.nodes()
            if nodes is None:
                time.sleep(0.3)
                continue
            last = self.labels(nodes)
            now = round(time.monotonic() - t0, 1)
            shown = ready(last) if callable(ready) else any(ready in x for x in last)
            busy = [x for x in last if any(x.startswith(m) for m in BUSY_MARKERS)] if settle_busy else []
            if busy:
                busy_seen = sorted(set(busy_seen) | set(busy))
            if shown and first is None:
                first = now
            if shown and not busy:
                settled = now
                break
            time.sleep(0.3)
        record.update({"shown_s": first, "settled_s": settled, "busy_seen": busy_seen[:4],
                       "status_strip": self.strip(last)})
        if fling and first is not None:
            self.gfx(reset=True)
            record["fling"] = self.fling()
            record["scroll_gfx"] = self.gfx()
        record["gfx"] = self.gfx() if not fling else record.get("scroll_gfx", {})
        record["epoch_end"] = time.time()
        shot = self.out / f"{self.size}-{self.n:02d}-{name}"
        try:
            self.d.capture(shot)
            record["still"] = shot.name + ".png"
        except Exception as e:
            record["still_error"] = str(e)[:200]
        if first is None:
            record["visible_text"] = last[:30]
        self.steps.append(record)
        print("ROBOT_STEP", json.dumps(record), flush=True)
        if first is None:
            self.recover()
        return first is not None

    def recover(self):
        for _ in range(2):
            self.d.shell("input", "keyevent", "KEYCODE_BACK")
            time.sleep(0.8)
        if not self.alive():
            self.d.launch()
            time.sleep(3)
        try:
            self.d.tap("Storage")
        except Exception:
            pass

    def alive(self):
        try:
            return bool(self.d.shell("pidof", PKG).strip())
        except subprocess.SubprocessError:
            return False

    def tap_any(self, *labels, seconds=20):
        last = None
        for label in labels:
            try:
                x1, y1, x2, y2 = self.d.wait(label, seconds=seconds)
                self.d.shell("input", "tap", (x1 + x2) // 2, (y1 + y2) // 2)
                return label
            except RuntimeError as e:
                last = e
                seconds = 3
        raise last

    def quiet_tap(self, label, seconds=5):
        try:
            return self.tap_any(label, seconds=seconds)
        except RuntimeError:
            return None

    def title_is(self, title):
        # The page title is plain text; the same word on a bottom tab is a clickable button.
        def check(_labels):
            nodes = self.nodes() or []
            return any(n.get("text") == title and n.get("clickable") != "true" for n in nodes)
        return check

    def walk(self):
        d = self.d
        self.step("storage-home", None, "Largest folders", timeout=120)
        self.step("activity", lambda: self.tap_any("Activity", seconds=5), "Close", timeout=20,
                  required=False, settle_busy=False)
        self.quiet_tap("Close")
        self.step("files-root", lambda: d.tap("Files"), "DCIM", timeout=120)
        # Names that sort to the top of Download, so they are on screen without scrolling.
        self.step("files-download", lambda: d.tap("Download", scroll=True),
                  lambda labels: any(x in ("Game-Assets-Pack", "Android_Studio_Backup.tar", "download_00000.bin")
                                     for x in labels),
                  timeout=120, fling=True)
        self.step("files-camera-grid", lambda: (d.tap("Files"), d.shell("input", "keyevent", "KEYCODE_BACK"),
                                                d.tap("DCIM", scroll=True), d.tap("Camera", scroll=True),
                                                d.tap("View, currently list. Switch to grid")),
                  "View, currently grid. Switch to list", timeout=90, fling=True)
        self.quiet_tap("View, currently grid. Switch to list")

        def search():
            # From Storage the box searches everything; inside a folder it would search only that folder.
            d.tap("Storage")
            self.quiet_tap("Search files")  # cover screen: the box opens from the header icon
            self.quiet_tap("Search all files")  # focus the box itself
            d.shell("input", "text", "Invoice")
            d.tap("Find")
        self.step("search", search, "Invoice_10", timeout=90)
        self.step("largest-files", lambda: (d.tap("Storage"), d.tap("Largest files", scroll=True)),
                  "Trip_2024.mp4", timeout=120, fling=True)
        self.step("goal-planner", lambda: (d.tap("Storage"), d.tap("Goal planner", scroll=True)),
                  "File management goal", timeout=60)
        self.step("goal-local-plan", lambda: (d.tap("Organize docs"), d.tap("Build local plan ($0)", scroll=True)),
                  "‹ All plans", timeout=240)
        self.step("search-inside-files", lambda: (d.tap("Storage"), d.tap("Search inside files", scroll=True)),
                  self.title_is("Search inside files"), timeout=60)
        self.step("transfers", lambda: d.tap("Transfers"), self.title_is("Transfers"), timeout=60)
        self.step("claude-groups", lambda: (d.tap("Storage"), d.tap("Claude groups", scroll=True)),
                  "Organize with Claude", timeout=60)
        self.step("claude-optional", lambda: d.tap("Organize with Claude"), "Claude is optional",
                  timeout=30, required=False)
        self.quiet_tap("Not now")
        self.step("settings", lambda: d.tap("Settings"), "Open search index", timeout=30)
        d.shell("input", "keyevent", "KEYCODE_BACK")
        self.step("storage-again", lambda: d.tap("Storage"), "Largest folders", timeout=60)


def device_epoch(device):
    try:
        return float(device.shell("date", "+%s").strip())
    except (ValueError, subprocess.SubprocessError):
        return None


def start_recording(device, tag):
    script = ("i=0\nwhile [ -e /data/local/tmp/rec-on ]; do\n"
              f"  screenrecord --bit-rate 3000000 --time-limit 170 /data/local/tmp/rec-{tag}-$i.mp4\n"
              "  i=$((i+1))\ndone\n")
    with tempfile.NamedTemporaryFile("w", suffix=".sh", delete=False) as f:
        f.write(script)
    device.adb("push", f.name, "/data/local/tmp/rec.sh")
    try:
        device.adb("shell", "touch /data/local/tmp/rec-on; nohup sh /data/local/tmp/rec.sh "
                   ">/dev/null 2>&1 </dev/null &", timeout=15)
    except subprocess.SubprocessError:
        pass


def stop_recording(device, tag, out):
    try:
        device.adb("shell", "rm -f /data/local/tmp/rec-on; pkill -INT screenrecord", timeout=15)
        time.sleep(3)
        parts = device.shell("ls", "/data/local/tmp/").decode().split()
        parts = sorted((p for p in parts if p.startswith(f"rec-{tag}-") and p.endswith(".mp4")),
                       key=lambda p: int(p[len(f"rec-{tag}-"):-4]))
        video = out / "video"
        video.mkdir(exist_ok=True)
        local = []
        for p in parts:
            device.adb("pull", "/data/local/tmp/" + p, str(video / p), timeout=300)
            local.append(video / p)
        if not local:
            return None
        listing = video / f"{tag}.txt"
        listing.write_text("".join(f"file '{p.name}'\n" for p in local))
        final = out / f"robot-{tag}.mp4"
        subprocess.check_call(["ffmpeg", "-loglevel", "error", "-y", "-f", "concat", "-safe", "0", "-i", str(listing),
                               "-vf", "scale=-2:960", "-c:v", "libx264", "-preset", "veryfast", "-crf", "30",
                               "-pix_fmt", "yuv420p", "-an", str(final)], timeout=900)
        for p in local:
            p.unlink()
        listing.unlink()
        return final.name
    except Exception as e:
        print("Recording unavailable:", e, flush=True)
        return None


def robot(device, out, profile="both"):
    """Robot run: about 200k made-up files, then every screen at cover and inner sizes.
    Cover is the first launch (empty catalog, scan running); inner is a relaunch (saved catalog)."""
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    report = {"commit": run("git", "rev-parse", "HEAD").decode().strip(),
              "props": {k: device.shell("getprop", k).decode().strip() for k in
                        ("ro.build.version.sdk", "dalvik.vm.heapgrowthlimit", "dalvik.vm.heapsize")},
              "note": "Emulator on a shared CI machine with software graphics: slower than a Fold. "
                      "Compare runs with each other, not with the phone."}
    t0 = time.monotonic()
    with tempfile.TemporaryDirectory() as folder:
        pushes, total = build_robot_fixture(folder)
        for local, targets in pushes:
            staged = "/data/local/tmp/fm-" + local.name
            device.adb("push", str(local), staged, timeout=300)
            for dev in targets:
                device.shell("mkdir", "-p", "/sdcard/" + str(Path(dev).parent))
            device.adb("shell", "; ".join(f"cp {staged} " + shlex.quote("/sdcard/" + dev) for dev in targets), timeout=600)
            device.shell("rm", staged)
        device.adb("push", str(Path(folder) / "seed.sh"), "/data/local/tmp/fm-seed.sh")
        device.shell("sh", "/data/local/tmp/fm-seed.sh", timeout=2400)
    report["seed_seconds"] = round(time.monotonic() - t0)
    report["files_seeded"] = total
    try:
        report["device_file_count"] = int(device.adb("shell", "find /sdcard/ -type f | wc -l", timeout=900).strip())
    except (ValueError, subprocess.SubprocessError) as e:
        report["device_file_count"] = repr(e)
    print("ROBOT_SEEDED", json.dumps({k: report[k] for k in ("seed_seconds", "files_seeded", "device_file_count")}), flush=True)
    device.adb("install", "-r", str(APK), timeout=120)
    device.shell("svc", "power", "stayon", "true")
    device.shell("settings", "put", "system", "screen_off_timeout", "1800000")
    offset = (device_epoch(device) or time.time()) - time.time()
    device.adb("logcat", "-c")
    sizes = list(PROFILES) if profile == "both" else [profile]
    report["profiles"] = {}
    walks = []
    try:
        for n, size in enumerate(sizes):
            device.shell("am", "force-stop", PKG)
            device.profile(size)
            time.sleep(1)
            walk = RobotWalk(device, out, size, report)
            walks.append(walk)
            start_recording(device, size)
            walk.rec_start = time.monotonic()
            device.shell("appops", "set", "--uid", PKG, "MANAGE_EXTERNAL_STORAGE", "allow")
            launch = device.shell("am", "start", "-W", "-n", ACTIVITY, timeout=120).decode(errors="replace")
            m = re.search(r"TotalTime: (\d+)", launch)
            info = report["profiles"][size] = {"launch": "first launch" if n == 0 else "relaunch, saved catalog",
                                               "start_ms": int(m.group(1)) if m else None}
            walk.pid = device.shell("pidof", PKG).decode().strip()
            try:
                walk.walk()
            finally:
                info["alive_at_end"] = walk.alive()
                try:
                    mem = device.shell("dumpsys", "meminfo", PKG, timeout=60).decode(errors="replace")
                    m = re.search(r"TOTAL PSS:\s+(\d+)", mem) or re.search(r"TOTAL\s+(\d+)", mem)
                    info["pss_mb"] = round(int(m.group(1)) / 1024) if m else None
                except subprocess.SubprocessError:
                    pass
                info["video"] = stop_recording(device, size, out)
    finally:
        log = device.adb("logcat", "-d", "-v", "epoch", timeout=180).decode(errors="replace")
        (out / "logcat.txt").write_text(log[-3_000_000:])
        steps = [s for w in walks for s in w.steps]
        # Main-thread stalls from the app's own process, assigned to the step they happened in.
        stalls = []
        for line in log.splitlines():
            m = re.match(r"\s*(\d+\.\d+)\s+(\d+)\s+\d+\s+\w\s+(Choreographer|OpenGLRenderer)\s*:\s*(.*)", line)
            if not m:
                continue
            msg = m.group(4)
            s = re.search(r"Skipped (\d+) frames", msg)
            dv = re.search(r"Davey! duration=(\d+)ms", msg)
            if not (s or dv):
                continue
            t = float(m.group(1)) - offset
            stalls.append((t, m.group(2), int(s.group(1)) if s else 0, int(dv.group(1)) if dv else 0))
        pids = {w.size: w.pid for w in walks}
        for s in steps:
            mine = [(x[0], x[2], x[3]) for x in stalls if x[1] == pids.get(s["profile"])
                    and s["epoch_start"] - 0.5 <= x[0] <= s["epoch_end"] + 0.5]
            s["skipped_frames"] = sum(x[1] for x in mine)
            s["longest_frame_ms"] = max((x[2] for x in mine), default=0)
        # Only this app's crashes count; another emulator process crashing is not our failure.
        lines = log.splitlines()
        app_pids = {w.pid for w in walks if w.pid}
        crash = []
        for i, l in enumerate(lines):
            if "FATAL EXCEPTION" in l and any(f"Process: {PKG}," in x for x in lines[i + 1:i + 4]):
                crash.extend(lines[i:i + 4])
            elif "ANR in " + PKG in l:
                crash.append(l)
            elif "OutOfMemoryError" in l:
                m = re.match(r"\s*\d+\.\d+\s+(\d+)\s", l)
                if m and m.group(1) in app_pids:
                    crash.append(l)
        report["crash_lines"] = crash[:40]
        report["steps"] = steps
        findings = []
        for s in steps:
            where = f"{s['profile']} {s['step']}"
            if s["shown_s"] is None:
                findings.append(("broken" if s["required"] else "warn", where, "screen never showed what it should"))
                continue
            if s["shown_s"] > 5:
                findings.append(("slow", where, f"took {s['shown_s']} s to appear"))
            if s["settled_s"] is None:
                findings.append(("slow", where, f"still loading ({', '.join(s['busy_seen'])}) after the wait"))
            elif s["settled_s"] - s["shown_s"] > 5:
                findings.append(("slow", where, f"showed a loading row for {round(s['settled_s'] - s['shown_s'], 1)} s"))
            if s.get("longest_frame_ms", 0) >= 700 or s.get("skipped_frames", 0) >= 30:
                findings.append(("jank", where, f"froze: {s['skipped_frames']} frames skipped, longest frame {s['longest_frame_ms']} ms"))
        for size, info in report["profiles"].items():
            if not info.get("alive_at_end"):
                findings.append(("broken", size, "app was not running at the end"))
            if not info.get("video"):
                findings.append(("incomplete", size, "no video was recorded"))
        for size in sizes:
            if size not in report["profiles"]:
                findings.append(("incomplete", size, "this size was never walked"))
        count = report.get("device_file_count")
        if not isinstance(count, int) or count < report["files_seeded"] * 0.95:
            findings.append(("incomplete", "fixture", f"{count} files on the emulator, expected about {report['files_seeded']}"))
        if crash:
            findings.append(("broken", "logcat", f"{len(crash)} crash/ANR lines"))
        report["findings"] = [{"kind": k, "where": w, "what": t} for k, w, t in findings]
        (out / "robot-report.json").write_text(json.dumps(report, indent=2))
        print("ROBOT_REPORT_BEGIN\n" + json.dumps(report, indent=1) + "\nROBOT_REPORT_END", flush=True)
        summary = os.environ.get("GITHUB_STEP_SUMMARY")
        if summary:
            rows = ["## Robot run", "",
                    f"{report.get('device_file_count')} files on the emulator. {report['note']}", "",
                    "| Size | Step | Shown (s) | Settled (s) | Skipped frames | Longest frame (ms) | Janky % |",
                    "|---|---|---|---|---|---|---|"]
            for s in steps:
                rows.append(f"| {s['profile']} | {s['step']} | {s['shown_s']} | {s['settled_s']} | "
                            f"{s.get('skipped_frames')} | {s.get('longest_frame_ms')} | {(s.get('gfx') or {}).get('janky_pct')} |")
            rows += ["", "### Findings", ""] + [f"- **{k}** {w}: {t}" for k, w, t in findings] + (
                [] if findings else ["- none"])
            with open(summary, "a") as f:
                f.write("\n".join(rows) + "\n")
    # A run without its evidence (fixture, video for each size) is incomplete, not a pass.
    broken = [f for f in report["findings"] if f["kind"] in ("broken", "incomplete")]
    if broken:
        raise RuntimeError("Robot run found broken screens, a crash or missing evidence: " + json.dumps(broken))
    print("ROBOT_RUN_PASS", flush=True)


def suite(device, out, profile, screen="all"):
    if screen == "indexrate":
        return index_rate(device, out)
    if screen == "robot":
        return robot(device, out, profile)
    if screen == "scanrate":
        return scan_rate(device, out)
    if screen == "indexreopen":
        return index_reopen(device, out)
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
    screens.add_argument("--screen", choices=["all", "indexrate", "indexreopen", "robot", "scanrate", *SCREENS], default="all")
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
