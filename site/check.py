#!/usr/bin/env python3
"""Checks every Korvai program on the site with the real compiler, and every output that the site quotes.

What follows ```korvai on the fence says what to do:
  (nothing)  has to pass `korvai check`
  run, test  the same, and print what is in the ```output block that follows, if there is one
  error      has to be rejected, with the message in the ```output block that follows
  part       not a whole program, so it is not checked
```output <example> <old> => <new> is what `korvai check` says about that example with <old> replaced by <new>.
In README.md, what follows <!-- examples/<file> --> has to be in that file, declaration by declaration.
In ```console blocks, `$ korvai check|run|test|why ...` runs in the repository; `...` stands for left out output.
Those marked ```console skip need a terminal, a network or GraalVM.
"""

import os
import re
import shlex
import subprocess
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from pages import CONTENT, PAGES, ROOT, source

KORVAI = str(ROOT / "build/install/korvai/bin/korvai")


def korvai(args, cwd):
    r = subprocess.run([KORVAI, *args], cwd=cwd, capture_output=True, text=True, timeout=120, stdin=subprocess.DEVNULL)
    noise = lambda s: "\n".join(l.rstrip() for l in s.splitlines() if not l.startswith("Picked up ")).strip()
    return r.returncode, noise(r.stdout), noise(r.stderr)


def same(expected, actual):
    expected = "\n".join(l.rstrip() for l in expected.strip().splitlines())
    parts = [re.escape(p) for p in re.split(r"^\s*\.\.\.$", expected, flags=re.M)]
    return re.fullmatch(r"[\s\S]*".join(p.strip() if i else p for i, p in enumerate(parts)), actual)


def check(job):
    where, kind, mode, code, expected = job
    problems = []

    def compare(want, got, what):
        if want is not None and not same(want, got):
            problems.append(f"{where}: {what} printed\n{got}\n--- but the page says\n{want.strip()}")

    if kind == "console":
        for cmd, out in re.findall(r"^\$ (.*)\n((?:(?!\$ ).*\n?)*)", code, flags=re.M):
            if re.match(r"korvai (check|run|test) |korvai why \S+ examples/", cmd):
                _, stdout, stderr = korvai(shlex.split(cmd)[1:], ROOT)
                compare(out, (stdout + "\n" + stderr).strip(), cmd)
        return problems
    if kind == "same":
        # Declarations stand apart in the example, and some can be left out.
        text = (ROOT / "examples" / mode).read_text()
        return [f"{where}: this is not in examples/{mode}:\n{part}" for part in code.strip().split("\n\n") if part not in text]
    if kind == "output":
        file, old, new = re.fullmatch(r"(\S+) (.*) => (.*)", mode).groups()
        text = (ROOT / "examples" / file).read_text()
        if text.count(old) != 1:
            return [f"{where}: examples/{file} has {text.count(old)} times {old!r}"]
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / file).write_text(text.replace(old, new))
            compare(code, korvai(["check", file], d)[2], "korvai check")
        return problems
    name = re.search(r"(\S+\.krv)", mode)
    file = name[1] if name else "demo.krv"
    with tempfile.TemporaryDirectory() as d:
        (Path(d) / file).write_text(code)
        status, _, err = korvai(["check", file], d)
        if "error" in mode.split():
            if status == 0:
                problems.append(f"{where}: this should be rejected, but it passes")
            compare(expected, err, "korvai check")
        elif status:
            problems.append(f"{where}: {err}")
        elif m := re.search(r"\b(run|test)\b", mode):
            status, out, err = korvai([m[1], file], d)
            if status:
                problems.append(f"{where}: {out}\n{err}")
            compare(expected, out, f"korvai {m[1]}")
    return problems


def jobs():
    for path in [CONTENT / "index.md", *(p[2] for p in PAGES)]:
        text = source(path)
        fences = list(re.finditer(r"^```(\w*)([^\n]*)\n(.*?)^```$", text, flags=re.M | re.S))
        for i, m in enumerate(fences):
            where = f"{path.relative_to(ROOT)}, line {text[:m.start()].count(chr(10)) + 1} once filled in"
            mode = m[2].strip()
            if m[1] == "korvai" and "part" not in mode.split():
                after = fences[i + 1] if i + 1 < len(fences) else None
                yield where, "korvai", mode, m[3], after[3] if after and after[1] == "output" else None
            elif m[1] == "output" and mode:
                yield where, "output", mode, m[3], None
            elif m[1] == "console" and mode != "skip":
                yield where, "console", mode, m[3], None
    readme = (ROOT / "README.md").read_text()
    for file, code in re.findall(r"^<!-- examples/(\S+) -->\n```koka\n(.*?)^```$", readme, flags=re.M | re.S):
        yield "README.md", "same", file, code, None


if __name__ == "__main__":
    if not os.path.exists(KORVAI):
        sys.exit("run ./gradlew installDist first")
    todo = list(jobs())
    with ThreadPoolExecutor(max(2, (os.cpu_count() or 2) // 2)) as pool:
        problems = [p for ps in pool.map(check, todo) for p in ps]
    print("\n\n".join(problems) or f"{len(todo)} blocks are right")
    sys.exit(bool(problems))
