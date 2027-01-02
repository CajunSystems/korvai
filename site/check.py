#!/usr/bin/env python3
"""Checks every Korvai program on the site with the real compiler, and every output that the site quotes.

What follows ```korvai on the fence says what to do:
  (nothing)  has to pass `korvai check`
  same <file>  is in that file below examples/, part by part
  run, test  the same, and print what is in the ```output block that follows, if there is one
  test fails  the same, where a test has to fail
  error      has to be rejected, with the message in the ```output block that follows
  part       not a whole program, so it is not checked
```output <example> <old> => <new> is what `korvai check` says about that example with <old> replaced by <new>.
In README.md, what follows <!-- examples/<file> --> has to be in that file, declaration by declaration.
In ```console blocks, `$ korvai check|run|test|why|show ...` runs in the repository; `...` stands for left out output.
Those marked ```console skip need a terminal, a network or GraalVM.
In the table "Mistakes to avoid" for agents, each `code` under "Do not write" has to be rejected with a fix, and each under "Write" has
to pass. See MISTAKES.
"""

import json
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

# What the code in the table is put into. It is a declaration if it begins with the word for one, and else a line of this function.
AROUND = """record P(x: Int, y: Int)
record Trip(day: Int, size: Int)
type StoreError = Full
effect A { a(): Int }
effect B { b(): Int }
fun load(): Int / {Fail[StoreError]} = fail(Full)
%s
fun t(xs: List[Int], ys: List[Int], p: P, n: Int, x: Option[Int], i: Int, pairs: List[(Int, Int)], d1: Duration, d2: Duration) = {
  %s
  ()
}
"""
# Code in the table that is not a program as it stands, and what stands for it. None is for what compiles and is only worse, or is no code.
MISTAKES = {
    "return x": "return n",
    '"n = $n"': None,  # a text with a dollar sign in it
    "x :: rest": "match xs { x :: rest -> 1; _ -> 2 }",
    "[x, *rest]": "match xs { [x, *rest] -> 1; _ -> 2 }",
    "[x, ...rest]": "match xs { [x, ...rest] -> 1; _ -> 2 }",
    "[x, ..rest]": "match xs { [x, ..rest] -> 1; _ -> 2 }",
    "[x] + xs": "[n] + xs",
    "xs.prepend(x)": "xs.prepend(n)",
    "xs.sortWith { a, b -> ... }": "xs.sortWith { a, b -> a < b }",
    "sortByDescending": "xs.sortByDescending { a -> a }",
    "xs.sortBy { x -> (x.day, -x.size) }": "[Trip(1, 2)].sortBy { x -> (x.day, -x.size) }",
    "fun Point.up(): Point": "fun P.up(): P = P(1, 2)",
    "fun up(p: Point): Point": "fun up(p: P): P = p",
    "p.up()": "fun up(p: P): P = p\nfun u(p: P): P = p.up()",
    "for": "for v in xs { () }",
    "while": "while (n > 0) { () }",
    "xs.forEach { x -> ... }": "xs.forEach { x -> println(\"${x}\") }",
    "fold": "xs.fold(0, { a, b -> a + b })",
    "recover({ ... }) { err -> ... }": "recover({ load() }) { err -> 1 }",
    "handle { ... } with x: StoreError -> ...": "handle { load() } with x: StoreError -> 1",
    "handle { handle { ... } with A { ... } } with B { ... }": None,
    "handle { ... } with A { ... } with B { ... }": "handle { a() + b() } with A { a() -> resume(1) } with B { b() -> resume(2) }",
    "Option": None,
    "Some(x)": "Some(n)",
    "fail(...)": "recover({ fail(Full) }) { err -> 1 }",
    "if timeout(1.second) { f() } == None { }": "if timeout(1.second) { n } == None { }",
    "if (timeout(1.second) { f() }) == None { }": "if (timeout(1.second) { n }) == None { }",
    "(x) => x + 1": "val f = (x) => x + 1",
    "fn": "val f = fn(a) a",
    "lambda": "val f = lambda a: a",
    "{ (x) -> x + 1 }": "xs.map({ (x) -> x + 1 })",
    "{ x -> x + 1 }": "xs.map({ x -> x + 1 })",
    "p.0": "pairs.map { p -> p.0 }",
    "{ 1 }": "fun g(): (() -> Int) = { 1 }",
    "({ 1 })": "val f: () -> Int = ({ 1 })",
    "class": "class C",
    "interface": "interface C",
    "object": "object C",
    "record": "record C(n: Int)",
    "value": "value C(n: Int)",
    "type": "type C = D",
    "effect": "effect C { c(): Int }",
    "/* ... */": "/* a */",
    "// ...": "// a",
    "Int?": "val v: Int? = 1",
    "List<Int>": "val v: List<Int> = xs",
    "Option[Int]": "val v: Option[Int] = None",
    "List[Int]": "val v: List[Int] = []",
}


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
            if re.match(r"korvai (check|run|test) |korvai why \S+ examples/|korvai show ", cmd):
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
    if kind == "mistake":
        declared = re.match(r"(fun|class|interface|object|record|value|type|effect) ", code)
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / "demo.krv").write_text(AROUND % ((code, "") if declared else ("", code)))
            _, out, err = korvai(["check", "--json", "demo.krv"], d)
        errors = json.loads(out)
        if mode == "write" and errors:
            return [f"{where}: {code} should pass, but: {errors[0]['message']}"]
        if mode == "avoid" and not errors:
            return [f"{where}: {code} should be rejected, but it passes"]
        if mode == "avoid" and not errors[0]["fix"] and not errors[0]["message"].startswith("write "):
            return [f"{where}: {code} is rejected without a fix: {errors[0]['message']}"]
        return []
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
            if "fails" in mode.split():
                if not status:
                    problems.append(f"{where}: a test should fail, but all pass")
            elif status:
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
            if mode.startswith("same "):
                yield where, "same", mode[5:], m[3], None
            elif m[1] == "korvai" and "part" not in mode.split():
                after = fences[i + 1] if i + 1 < len(fences) else None
                yield where, "korvai", mode, m[3], after[3] if after and after[1] == "output" else None
            elif m[1] == "output" and mode:
                yield where, "output", mode, m[3], None
            elif m[1] == "console" and mode != "skip":
                yield where, "console", mode, m[3], None
    table = (CONTENT / "agents.md").read_text().split("## Mistakes to avoid\n")[1].split("\n## ")[0]
    used = set()
    for row in table.strip().splitlines()[2:]:
        for mode, cell in zip(("avoid", "write"), row.strip("| ").split(" | ")):
            for code in re.findall(r"`([^`]+)`", cell):
                used.add(code)
                if program := MISTAKES.get(code, code):
                    yield f"agents.md, mistakes, `{code}`", "mistake", mode, program, None
    if old := MISTAKES.keys() - used:
        sys.exit(f"MISTAKES has what is not in the table of agents.md: {sorted(old)}")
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
