#!/usr/bin/env python3
"""Extract one row group from PLAN.md, then reparse and compare the actual output."""
import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
import os
from pathlib import Path
import re
import subprocess
import tempfile
from textwrap import dedent

HERE = Path(__file__).resolve().parent
PKG = "com.issisx.filemanager"
SRC = Path("app/src/main/java") / PKG.replace(".", "/")
TEST = Path("app/src/test/java") / PKG.replace(".", "/")
ACT = "RecoveryActivity"
REFLECTED = {"setStatus", "showResult", "activityJobs"}
INIT = re.compile(r"::(\w+)\.isInitialized")
GUARD = re.compile(r"is(\w+)InitializedForUi")
rows = {}
for line in (HERE / "PLAN.md").read_text().splitlines():
    if re.match(r"\| \d+ \|", line):
        _, step, dest, names, _ = map(str.strip, line.split("|"))
        for name in names.split():
            assert name not in rows, name
            rows[name] = int(step), dest


@dataclass
class Decl:
    path: str
    owner: str
    kind: str
    name: str
    start: int
    end: int
    uses: set
    text: str

    def key(self):
        return self.name, re.search(r'\bfun (?:RecoveryActivity\.)?\w+(\([^\n]*)', self.text)[1] if self.name == 'counted' else ''


def parse(files):
    with tempfile.TemporaryDirectory() as directory:
        paths = []
        for stem, src in files.items():
            path = Path(directory) / (stem + ".kt")
            path.write_text(src)
            paths.append(path)
        result = subprocess.check_output([
            "java", "-cp", os.environ["GRADLE_HOME"] + "/lib/*",
            HERE / "Declarations.java", *paths
        ], text=True)
    for line in result.splitlines():
        path, owner, kind, name, start, end, uses = line.split("\t")
        stem = Path(path).stem
        a, b = int(start), int(end)
        yield Decl(stem, owner, kind, name, a, b, set(uses.split()), files[stem][a:b])


def guard(field):
    return "is" + field[0].upper() + field[1:] + "InitializedForUi"


def public_comment(d, text):
    # The original KDoc includes a personal aside. Never copy it to a new public file.
    if d.name == "pauseScreenSet":
        return re.sub(r"(?m)^(\/\*\* [^\n]*?next open) \([^()\n]*\)(\. \*\/)$", r"\1\2", text)
    return text


def extract(d):
    # Only the declaration's outer indentation changes, including its attached comments.
    text = dedent("    " + d.text)
    text, count = re.subn(r'^(?:private|internal) fun ' + d.name + r'\(',
                          'internal fun RecoveryActivity.' + d.name + '(', text, count=1, flags=re.M)
    assert count == 1, d.name
    text = re.sub(r'^@JvmName\("' + d.name + r'"\)\n', '', text, flags=re.M)
    text = text.replace('this@RecoveryActivity', 'this@' + d.name)
    return INIT.sub(lambda m: guard(m[1]) + "()", public_comment(d, text))


def canonical(d):
    # Independent reverse comparison, including signatures, comments and default arguments.
    text = dedent(('    ' if d.owner != 'file' else '') + d.text)
    text = re.sub(r'^@JvmName\("' + d.name + r'"\)\n', '', text, flags=re.M)
    text = re.sub(r'^(?:private|internal) fun (?:RecoveryActivity\.)?', 'fun ', text, count=1, flags=re.M)
    text = re.sub(r'this@' + d.name + r'\b', 'this@RecoveryActivity', text)
    text = public_comment(d, text) if d.owner == "class" else text
    return re.sub(GUARD.pattern + r'\(\)', lambda m: '::' + m[1][0].lower() + m[1][1:] + '.isInitialized', text)


def functions(decls):
    result = {}
    for d in decls:
        if d.kind != "fun" or GUARD.fullmatch(d.name):
            continue
        assert d.key() not in result, ("duplicate", d.name)
        result[d.key()] = d
    counts = Counter(d.name for d in result.values())
    expected = Counter(list(rows) + ["counted"])
    assert counts == expected, ("map drift", counts - expected, expected - counts)
    return result


def direct_calls(moved):
    for test in ("RecoveryActivityUiTest", "LocalScreenshots"):
        path = TEST / (test + ".kt")
        before = path.read_text()
        after = before
        for name in sorted(REFLECTED & moved):
            pattern = (r'(?:            @Suppress\("UNCHECKED_CAST"\)\n)?'
                       r'            (val jobs2? = )?RecoveryActivity::class.java.getDeclaredMethod\("' +
                       name + r'"[^\n]*\n +\.apply \{ isAccessible = true \}\.invoke\('
                       r'([\w.]+)(?:, ([^\n]*))?\)(?: as List<Any>)?')
            def replace(m):
                line = before.count('\n', 0, before.index(m[0])) + 1
                print(f"{test}.kt L{line}–{line + m[0].count(chr(10))}: {name} reflection → direct call")
                return '            ' + (m[1] or '') + m[2] + '.' + name + '(' + (m[3] or '') + ')'
            after = re.sub(pattern, replace, after)
            assert 'getDeclaredMethod("' + name + '"' not in after
        if after != before:
            path.write_text(after)


VISIBILITY = re.compile(r'(?m)^((?:    ){0,2}(?:@Volatile )?)private ')


def move(step, held):
    paths = {dest: SRC / (dest + ".kt") for _, dest in rows.values()}
    files = {k: p.read_text() for k, p in paths.items() if p.exists()}
    src = files[ACT]
    decls = list(parse(files))
    before = functions(decls)
    moving = [d for d in before.values() if d.owner == 'class' and rows[d.name][0] == step and d.name not in held]
    assert moving, "No eligible functions"
    moved = {d.name for d in moving}
    uses = set.union(*(d.uses for d in moving))
    # The sorting panel declares a local scroll and forEachIndexed supplies index.
    if step == 2:
        uses -= {"scroll", "index"}
    if step == 3:
        uses.discard("title")  # Local label in groupsLiveCard.
    types = {d.name for d in decls if d.kind == "type"}
    companion = {d.name for d in decls if d.owner == 'companion'}
    # A signature or inferred property type can expose another nested type.
    while True:
        extra = set()
        for d in decls:
            if d.name in uses and d.path == ACT and d.name not in moved:
                if d.kind == 'fun':
                    extra.update(types.intersection(re.findall(r'\w+', d.text.split('{', 1)[0])))
                else:
                    extra.update(types & d.uses)
        if extra <= uses:
            break
        uses |= extra
    edits, widened, annotations, checks = [], [], [], set()
    groups = defaultdict(list)
    for d in decls:
        if d.path != ACT:
            continue
        if d.name in moved:
            a, b = d.start - 4, d.end
            assert src[a:d.start] == '    ' and src[b] == '\n', d.name
            b += 1
            if src[b:b+1] == '\n':
                b += 1
            edits.append((a, b, ''))
            groups[rows[d.name][1]].append(d)
            checks.update(INIT.findall(d.text))
        elif d.name in uses and VISIBILITY.search(d.text):
            new = VISIBILITY.sub(r'\1internal ', d.text, count=1)
            if d.name in REFLECTED or d.name == "setAutomaticIndexPaused":
                new = new.replace("internal fun " + d.name, f'@JvmName("{d.name}")\n    internal fun {d.name}', 1)
                annotations.append(d.name)
            edits.append((d.start, d.end, new))
            widened.append(d.name)
        elif step == 6 and d.name in {'onResume', 'onDestroy'} and d.name not in held:
            checks.update(INIT.findall(d.text))
            edits.append((d.start, d.end, INIT.sub(lambda m: guard(m[1]) + "()", d.text)))
    checks = sorted(x for x in checks if 'fun ' + guard(x) + '(' not in src)
    if checks:
        at = src.index('    companion object {')
        edits.append((at, at, ''.join(f'    internal fun {guard(x)}() = ::{x}.isInitialized\n' for x in checks) + '\n'))
    out = files.copy()
    for a, b, replacement in sorted(edits, reverse=True):
        src = src[:a] + replacement + src[b:]
    out[ACT] = src
    imports = re.findall(r'^import (.*)$', src, re.M)
    imports += ['android.content.Context.MODE_PRIVATE', 'android.content.Context.INPUT_METHOD_SERVICE']
    imports += [PKG + '.' + ACT + '.' + t for t in types]
    imports += [PKG + '.' + ACT + '.Companion.' + t for t in companion]
    print('| Functions | From | To |\n| --- | --- | --- |')
    for dest, group in groups.items():
        prior = files.get(dest, 'package ' + PKG + '\n')
        body = re.sub(r'^import .*\n', '', prior, flags=re.M).split('\n', 1)[1].strip()
        pieces = ([body] if body else []) + [extract(d) for d in group]
        body = '\n\n'.join(pieces)
        used = set(re.findall(r'\w+', body))
        required = sorted(set(i for i in imports if i.rsplit('.', 1)[-1] in used))
        header = 'package ' + PKG + '\n\n'
        if required:
            header += ''.join('import ' + i + '\n' for i in required) + '\n'
        out[dest] = header + body + '\n'
        print('| ' + ', '.join(d.name for d in group) + ' | RecoveryActivity.kt | ' + dest + '.kt |')
    parsed = list(parse(out))
    after = functions(parsed)
    assert before.keys() == after.keys()
    for key, d in before.items():
        expected = rows[d.name][1] if d.name in moved else d.path
        assert after[key].path == expected and canonical(d) == canonical(after[key]), key
    def retained(ds):
        return [(d.kind, d.name, d.text.replace('internal ', 'private ', 1)) for d in ds if d.kind != 'fun']
    assert retained(decls) == retained(parsed), "Field/type drift"
    print(f'\nFunctions {len(before)} → {len(after)} exactly once per signature. Missing 0, duplicate 0.')
    print(f'Equal declarations and bodies {len(after)}/{len(before)} including {len(moving)} moved. Fields and nested types unchanged in order and text except visibility.')
    print('Mechanical edits: extension header, indentation, file headers/imports and separator lines.')
    print('private → internal for cross-file access or exposed types:', ', '.join(widened) or 'none')
    print('Temporary @JvmName to preserve reflection or avoid a property setter clash:', ', '.join(annotations) or 'none')
    print('New activity isInitialized accessors:', ', '.join(checks) or 'none')
    for d in decls:
        if d.name in {'onResume', 'onDestroy'} and step == 6 and d.name not in held:
            for x in INIT.findall(d.text):
                print(d.name, '::' + x + '.isInitialized → ' + guard(x) + '()')
    for d in moving:
        if 'this@RecoveryActivity' in d.text:
            print('this@RecoveryActivity → this@' + d.name, d.text.count('this@RecoveryActivity'))
        for x in INIT.findall(d.text):
            print(d.name, '::' + x + '.isInitialized → ' + guard(x) + '()')
    if "pauseScreenSet" in moved:
        print("pauseScreenSet KDoc: omitted one personal aside for privacy. Body unchanged.")
    direct_calls(moved)
    for stem, text in out.items():
        if files.get(stem) != text:
            paths[stem].write_text(text)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('step', type=int, choices=range(1, 7))
    parser.add_argument('--hold', nargs='+', default=[])
    args = parser.parse_args()
    move(args.step, set(args.hold))
