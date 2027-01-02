#!/usr/bin/env python3
"""For release.yml: checks that a release fits what is in the repository, and prints its notes.

release.py version [v0.5.0]   prints 0.5.0. Without a tag, for a try, the newest one in docs/versions.md
release.py notes 0.5.0        prints what docs/versions.md says about it
"""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).parent.parent


def sections() -> dict[str, str]:
    """What is below each `### <version>`."""
    parts = re.split(r"^### (.+)\n", (ROOT / "docs/versions.md").read_text().split("\n## Changes\n")[1], flags=re.M)
    return dict(zip(parts[1::2], (p.strip() for p in parts[2::2])))


def version(tag: str | None) -> str:
    all = sections()
    v = tag.removeprefix("v") if tag else next(iter(all))
    if tag and not tag.startswith("v") or not re.fullmatch(r"(0|[1-9]\d*)(\.(0|[1-9]\d*)){2}", v):
        sys.exit(f"{tag or v} is not a version such as {'v' if tag else ''}0.5.0")
    here = re.search(r'const val VERSION = "(.*)"', (ROOT / "src/main/kotlin/korvai/Main.kt").read_text())[1]
    if v.rpartition(".")[0] != here:
        sys.exit(f"this is Korvai {here}, and not {v}: see VERSION in Main.kt")
    if not all.get(v):
        sys.exit(f"docs/versions.md does not say what is in {v}")
    return v


def notes(v: str) -> str:
    text = sections()[v]
    # They are read on GitHub, where a link to another page of docs/ or a heading leads nowhere.
    # Code can look like one: `save[A: Json](key: String)`.
    if bad := re.findall(r"\]\((?!https?://)[^)]*\)", re.sub(r"```.*?```|`[^`\n]*`", "", text, flags=re.S)):
        sys.exit(f"the notes for {v} need whole addresses in place of {', '.join(bad)}")
    return text


if __name__ == "__main__":
    match sys.argv[1:]:
        case ["version", *tag] if len(tag) < 2:
            print(version(tag[0] if tag and tag[0] else None))
        case ["notes", v]:
            print(notes(v))
        case _:
            sys.exit(__doc__)
