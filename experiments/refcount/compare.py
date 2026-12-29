#!/usr/bin/env python3
"""Builds and runs all versions one after another; see README.md. Needs JAVA_HOME with JDK 25 and `gradlew installDist`."""
import collections, os, re, statistics, subprocess, sys

here = os.path.dirname(os.path.abspath(__file__))
os.chdir(here)
java = os.environ["JAVA_HOME"] + "/bin/java"
korvai = "../../build/install/korvai/bin/korvai"
env = dict(os.environ)

def sh(*cmd, **kw): subprocess.run(cmd, check=True, **kw)

sh("cargo", "build", "--release", "-q", "--target-dir", "target/system")
sh("cargo", "build", "--release", "-q", "--features", "mimalloc", "--target-dir", "target/mi")
sh(os.environ["JAVA_HOME"] + "/bin/javac", "-d", "target", "Bench.java", stderr=subprocess.DEVNULL)
sh(korvai, "build", "bench.krv", stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

S, M = "target/system/release/refcount", "target/mi/release/refcount"
runs = {
    "korvai, G1": [java, "-jar", "bench.jar"],
    "korvai, serial GC": [java, "-XX:+UseSerialGC", "-jar", "bench.jar"],
    "korvai, G1, 64 MB heap": [java, "-Xmx64m", "-jar", "bench.jar"],
    "Java, G1": [java, "-cp", "target", "Bench"],
    "Rust, counting only": [M, "count"],
    "Rust, reuse": [M, "reuse"],
    "Rust, reuse, atomic": [M, "atomic"],
    "Rust, reuse, glibc malloc": [S, "reuse"],
}
names = ["tree", "versions", "lists", "closures"]
results = {}
print("| Median of the last 6 of 10 rounds, ms | " + " | ".join(names) + " | CPU s | peak MB |\n|" + " --- |" * 7)
for label, cmd in runs.items():
    r, w = os.pipe()
    p = subprocess.Popen(cmd, stdout=w, stderr=subprocess.DEVNULL)
    os.close(w)
    out = os.fdopen(r).read()
    _, status, use = os.wait4(p.pid, 0)
    if status: sys.exit(f"{label} failed: {status}")
    times = collections.defaultdict(list)
    for name, res, t, unit in re.findall(r"^(\w+) (-?\d+) ([\d.]+)(ms|s)$", out, re.M):
        if results.setdefault(name, res) != res: sys.exit(f"{label}: {name} gave {res}, not {results[name]}")
        times[name].append(float(t) * (1000 if unit == "s" else 1))
    assert all(len(times[n]) == 10 for n in names), out
    row = [f"{statistics.median(times[n][4:]):.0f}" for n in names]
    print(f"| {label} | " + " | ".join(row) + f" | {use.ru_utime + use.ru_stime:.1f} | {use.ru_maxrss / 1024:.0f} |", flush=True)
sh(M, "drop")
for heap in [[], ["-Xmx64m"]]:
    log = subprocess.run([java, *heap, "-Xlog:gc", "-jar", "bench.jar"], capture_output=True, text=True).stdout
    pauses = [float(x) for x in re.findall(r"Pause .* ([\d.]+)ms", log)]
    print(f"korvai, G1 {' '.join(heap)}: {len(pauses)} pauses, {sum(pauses):.0f} ms in all, longest {max(pauses):.1f} ms")
