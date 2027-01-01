"""Writes what failed in a nightly run as Markdown. The argument is a folder in which each folder with JUnit reports has the name of its Gradle task."""
import os
import re
import sys
from pathlib import Path
from xml.etree import ElementTree

# An issue takes 65,536 characters.
LONGEST, MOST = 5000, 10

failed = []
for file in sorted(Path(sys.argv[1]).rglob("*.xml")):
    for case in ElementTree.parse(file).iter("testcase"):
        for problem in [*case.findall("failure"), *case.findall("error")]:
            failed.append((file.parent.name, case.get("classname"), case.get("name").removesuffix("()"), problem.get("message") or problem.text or ""))

print(f"The commit is {os.environ.get('GITHUB_SHA', 'not known')}, and [the run]({os.environ.get('RUN_URL', '')}) has the whole output.")
if not failed:
    print("\nNo test has reported a failure, so it is the stress test, or something that ended a job early.")
for task, name, test, message in failed[:MOST]:
    if task == "newest-jdk":
        task = "test -Pjdk=<the newest>"
    print(f"\n## {name.split('.')[-1]}: {test}\n")
    if seed := re.search(r"\bseed (-?\d+)", message):
        print(f"```bash\n./gradlew {task} -Pfirst={seed[1]} -Pseconds=0 --tests '{name}'\n```\n")
    else:
        print(f"In `{task}`, without a seed.\n")
    # What fails may have such a fence in it.
    print("~~~~text\n" + message[:LONGEST].rstrip() + ("\n... and more in the run" if len(message) > LONGEST else "") + "\n~~~~")
if len(failed) > MOST:
    print(f"\nAnd {len(failed) - MOST} more.")
