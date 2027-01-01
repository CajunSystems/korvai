"""The pages of the site, in reading order, and how their Markdown is put together."""

import os
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CONTENT = ROOT / "site" / "content"
SITE_URL = os.environ.get("SITE_URL", "https://cajunsystems.github.io/korvai").rstrip("/")
REPO_URL = "https://github.com/CajunSystems/korvai"

# slug, title in menus, source, one line that says when to read it
GROUPS = [
    ("Learn", [
        ("start", "Get started", CONTENT / "start.md", "Install Korvai, then run, test and build a first program."),
        ("project", "Your first project", CONTENT / "project.md", "Build a small web shop step by step: several files, a library of its own, a database from Maven, tests and a jar."),
        ("tour", "Language tour", CONTENT / "tour.md", "The whole language: values, types, effects, handlers, concurrency, actors and modules."),
        ("testing", "Testing concurrency", CONTENT / "testing.md", "Find races and deadlocks with seeded runs, and break simulated clusters."),
        ("errors", "Layering errors", CONTENT / "errors.md", "How errors get from the bottom of a program to its edge: several in one row, a case for each, and when to make one type of them."),
        ("calling-java", "Files, HTTP, databases", CONTENT / "calling-java.md", "Use the JDK and Java libraries behind effects of your own, with tests that need no Java."),
        ("examples", "Examples", CONTENT / "examples.md", "The complete source of every example program."),
    ]),
    ("Look up", [
        ("library", "Standard library", CONTENT / "library.md", "Signatures of every built-in type, method, effect and function."),
        ("cli", "Command line", CONTENT / "cli.md", "Every command and option, exit codes, and the JSON format of errors."),
        ("agents", "For AI agents", CONTENT / "agents.md", "Rules for writing Korvai that checks the first time, and mistakes to avoid. Read this before writing any Korvai."),
    ]),
    ("In depth", [
        ("versions", "Versions", ROOT / "docs" / "versions.md", "What can break with a new Korvai or a new JDK, what cannot, and what changed."),
        ("semantics", "What is guaranteed", ROOT / "docs" / "semantics.md", "Failure, cancellation, restarts and what `ask` can say: what a program can count on."),
        ("cluster", "Clusters", ROOT / "docs" / "cluster.md", "Running nodes, finding actors on other nodes, and what is guaranteed."),
        ("java", "Java interop", ROOT / "docs" / "java.md", "Calling Java, and Korvai from Java: how it is declared, what is checked, and what is not built yet."),
        ("projects", "Projects", ROOT / "docs" / "projects.md", "How `korvai.toml` works: what a library is called, which one is used, and why there is no lock file."),
        ("runtime", "The runtime", ROOT / "docs" / "runtime.md", "How fibers and actors run: a scheduler after Tokio's, why it is not virtual threads, and measurements."),
        ("architecture", "The scheduler", ROOT / "docs" / "architecture.md", "How the scheduler works inside: what runs next, how fibers pause and wake, long computations, and the rules that keep it correct."),
        ("compiler", "The compiler", ROOT / "docs" / "compiler.md", "How programs become bytecode or native executables, and the limits."),
        ("spec-review", "Design notes", ROOT / "docs" / "spec-review.md", "Problems found in the draft spec, the decisions made, and what is not built yet."),
    ]),
]
PAGES = [p for _, pages in GROUPS for p in pages]


def signature(code: str) -> str:
    """A function's declaration without its body, which follows the first `=` outside parentheses."""
    depth = 0
    for m in re.finditer(r"[(\[{]|[)\]}]|\s=(?=\s)", code):
        if m[0] in "([{":
            depth += 1
        elif m[0] in ")]}":
            depth -= 1
        elif depth == 0:
            return code[:m.start()]
    return code


def library() -> str:
    """What the prelude lets programs use, as signatures, under the prelude's own headings."""
    text = (ROOT / "src/main/resources/korvai/prelude.krv").read_text()
    out = []
    for part in re.split(r"^// ---- ", text, flags=re.M)[1:]:
        heading, body = part.split("\n", 1)
        heading = re.sub(r"`", "", heading.strip(" -")).split(":")[0].split(";")[0]
        decls = []
        # A declaration starts in the first column, with the comments right above it.
        for chunk in re.findall(r"(?:^//.*\n)*^(?:pub|extern|fun|record|type|effect|val)\b.*\n(?:^(?:[ \t})|].*)?\n)*", body, flags=re.M):
            code = re.sub(r"^//.*\n", "", chunk, flags=re.M)
            private = {"AnyKey", "AnyRef", "Boot", "ChildKey"}
            method = re.match(r"extern fun (\w+)\.", code)
            if not (code.startswith("pub") or method and method[1] not in private):
                continue
            if re.match(r"pub fun", code):
                comment = chunk[:len(chunk) - len(code)]
                chunk = comment + signature(code)
            decls.append(re.sub(r"^((?:pub )?)extern ", r"\1", chunk.strip("\n"), flags=re.M).replace("pub ", ""))
        # One-line declarations that stand together in the prelude stay together.
        code = ""
        for d in decls:
            code += ("\n" if code and ("\n" in d or multi) else "") + d + "\n"
            multi = "\n" in d
        out.append(f"## {heading}\n\n```korvai part\n{code}```\n")
    return "\n".join(out)


def usage() -> str:
    text = (ROOT / "src/main/kotlin/korvai/Main.kt").read_text()
    return re.search(r'USAGE = """(.*?)"""', text, re.S)[1]


def show(page: Path, file: str, first: str, last: str | None) -> str:
    """The declarations of an example from the one that starts with `first` to the one that starts with `last`, as a code block that knows its lines."""
    lines = (ROOT / "examples" / file).read_text().rstrip("\n").split("\n")

    def at(start: str) -> int:
        found = [i for i, l in enumerate(lines) if re.match(re.escape(start) + r"(?!\w)", l)]
        if len(found) != 1:
            raise SystemExit(f"{page}: examples/{file} has {len(found)} lines that start with {start!r}")
        return found[0]

    a = at(first)
    b = at(last) if last else a
    # It ends before the next empty line that something in the first column follows.
    while b + 1 < len(lines) and not (lines[b + 1] == "" and not lines[b + 2].startswith(" ")):
        b += 1
    code = "\n".join(lines[a:b + 1])
    return f"```korvai part {file}:{a + 1}-{b + 1}\n{code}\n```"


def source(path: Path) -> str:
    """A page's Markdown with everything filled in that is taken from the repository."""
    text = path.read_text()
    text = text.replace("{{library}}", library()).replace("{{usage}}", usage()).replace("{{site}}", SITE_URL)

    def include(m):
        lines = (ROOT / m[1]).read_text().rstrip("\n").split("\n")
        if m[2]:
            lines = lines[int(m[2]) - 1:int(m[3])]
        return "\n".join(lines)

    text = re.sub(r"\{\{(examples/[\w./-]+)(?: (\d+)-(\d+))?\}\}", include, text)
    text = re.sub(r"^\{\{show ([\w-]+\.krv) \| ([^|}\n]+?)(?: \| ([^|}\n]+?))?\}\}$", lambda m: show(path, *m.groups()), text, flags=re.M)
    left = re.search(r"\{\{(?!motion )[^}\n]*\}\}", text)
    if left:
        raise SystemExit(f"{path}: nothing fills in {left[0]}")
    return text
