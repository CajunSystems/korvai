#!/usr/bin/env python3
"""Runs app.krv in a real Kubernetes cluster, just as docs/cluster.md says, and does to its pods what happens to pods.

    ./gradlew installDist && python3 kubernetes/test.py

It needs docker, kind and kubectl, makes a cluster of its own with two machines for pods, and removes that in the end, unless --keep is there.
With --config it takes another description for kind.
"""
import argparse, contextlib, json, pathlib, re, secrets, subprocess, sys, tempfile, time

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent
NAME = "korvai-test"
CLUSTER = """
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
nodes: [{role: control-plane}, {role: worker}, {role: worker}]
"""


def run(*command, text=None, check=True, timeout=300):
    r = subprocess.run([str(c) for c in command], input=text, capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0: raise SystemExit(f"{' '.join(map(str, command))} failed:\n{r.stdout}{r.stderr}")
    return r.stdout


def kubectl(*args, **more): return run("kubectl", "--context", f"kind-{NAME}", *args, **more)


def block(language):
    """The one in the part of the page about Kubernetes."""
    page = (ROOT / "docs/cluster.md").read_text()
    part = page.split("### In Kubernetes\n")[1].split("\n### ")[0]
    return re.search(rf"```{language}\n(.*?)```", part, re.S)[1]


def pods(whole=False):
    """Those that are not about to end, each with its address, its machine, the last that it said, and all lines if this is the `whole`."""
    all = {}
    for p in json.loads(kubectl("get", "pods", "-l", "app=app", "-o", "json"))["items"]:
        if "deletionTimestamp" in p["metadata"]: continue
        name = p["metadata"]["name"]
        lines = kubectl("logs", name, "--tail", "-1" if whole else "5", check=False).splitlines()
        said = [x for x in lines if x.startswith("reaches ")]
        all[name] = dict(ip=p["status"].get("podIP"), machine=p["spec"].get("nodeName"), uid=p["metadata"]["uid"], said=said[-1] if said else "", lines=lines,
                         starts=sum(c["restartCount"] for c in p["status"].get("containerStatuses", [])))
    return all


def until(what, holds, limit=60):
    """Waits for that, and gives what made it so."""
    begin = time.monotonic()
    while True:
        r = holds()
        if r:
            print(f"   {time.monotonic() - begin:5.1f} s  {what}", flush=True)
            return r
        if time.monotonic() > begin + limit: raise SystemExit(f"not within {limit} s: {what}")
        time.sleep(0.2)


def together(than=lambda all: True):
    """All three reach each other and say the same about who leads. Gives the pods and the leader."""
    def holds():
        all = pods()
        said = {p["said"] for p in all.values()}
        m = re.fullmatch(r"reaches (.*) led by (\S+)", said.pop()) if len(said) == 1 else None
        if len(all) != 3 or not m or m[1].split() != sorted(all) or m[2] not in all or not than(all): return None
        return all, m[2]
    return holds


def healthy(all):
    """What a health check sees."""
    s = json.loads(kubectl("exec", next(iter(all)), "--", "java", "-jar", "app.jar", "cluster", "status", "--json"))
    [c] = s["clusters"]
    assert s["ok"] and sorted(n["name"] for n in c["nodes"]) == sorted(all) and len(c["names"]) == 1 and len(c["groups"]) == 3, s


def without(name):
    """The others have given it up, and one of them leads."""
    def holds():
        others = {n: p["said"] for n, p in pods().items() if n != name}
        return all(re.fullmatch(r"reaches .* led by \S+", s) and name not in s for s in others.values())
    return holds


def silent():
    """Those that knew the old one have its address, and get no answer."""
    knew = [p for p in pods(whole=True).values() if any(x.startswith("silent ") for x in p["lines"])]
    last = [[x for x in p["lines"] if x.startswith("silent ")][-1] for p in knew]
    return len(knew) == 2 and all(x == "silent 1 of 1" for x in last)


def goodbye(name, others):
    """It was asked to end, and could still tell the others."""
    def holds():
        all = pods(whole=True)
        return others <= all.keys() and sum(f"goodbye from {name}" in all[n]["lines"] for n in others) == len(others) > 0
    return holds


def on(machine, *command): return run("docker", "exec", machine, *command)


def step(what): print(what, flush=True)


@contextlib.contextmanager
def cluster(args):
    with tempfile.TemporaryDirectory() as t:
        d = pathlib.Path(t)
        run(ROOT / "build/install/korvai/bin/korvai", "build", HERE / "app.krv", "-o", d / "app.jar")
        (d / "Dockerfile").write_text(block("dockerfile"))
        run("docker", "build", "-t", "app:1", "-t", "app:2", d)
        config = pathlib.Path(args.config) if args.config else d / "kind.yaml"
        if not args.config: config.write_text(CLUSTER)
        run("kind", "delete", "cluster", "--name", NAME)
        try:
            run("kind", "create", "cluster", "--name", NAME, "--config", config, "--wait", "120s", timeout=600)
            yield
        except BaseException:
            # What they have said before they started again is often what matters.
            for a in (["get", "pods", "-o", "wide"], ["get", "events"], ["logs", "-l", "app=app", "--prefix", "--timestamps", "--tail", "60"],
                      ["logs", "-l", "app=app", "--prefix", "--timestamps", "--tail", "60", "--previous"]):
                print(f"-- {' '.join(a)}\n{kubectl(*a, check=False)}", file=sys.stderr)
            raise
        finally:
            if not args.keep: run("kind", "delete", "cluster", "--name", NAME)


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--keep", action="store_true")
    args.add_argument("--config")
    args = args.parse_args()
    step("a cluster with the program in it")
    with cluster(args):
        run("kind", "load", "docker-image", "app:1", "app:2", "--name", NAME)
        kubectl("create", "secret", "generic", "app-cluster", f"--from-literal=secret={secrets.token_hex(32)}")

        step("three pods start at once")
        description = block("yaml")
        kubectl("apply", "-f", "-", text=description)
        all, leader = until("they found each other", together(), 120)
        healthy(all)
        assert len({p["machine"] for p in all.values()}) == 2, "all are on one machine"

        step("the one that leads is deleted")
        kubectl("delete", "pod", leader, "--wait=false")
        until("it could say goodbye to the others", goodbye(leader, all.keys() - {leader}), 5)
        until("the others have a new leader", without(leader), 5)
        all, leader = until("another one takes its place", together())

        step("the process of the one that leads is killed")
        old = all[leader]
        process = lambda p, name: on(p["machine"], "sh", "-c", f"crictl inspect -o go-template --template '{{{{.info.pid}}}}' $(crictl ps -q --label io.kubernetes.pod.name={name})").strip()
        on(old["machine"], "kill", "-9", process(old, leader))
        all, leader = until("it starts again with its name", together(lambda a: a.get(leader, old)["starts"] == old["starts"] + 1))

        step("the one that leads is cut off")
        for way in "-s", "-d": on(all[leader]["machine"], "iptables", "-I", "FORWARD", way, all[leader]["ip"], "-j", "DROP")
        until("the others have given it up", without(leader), 12)
        for way in "-s", "-d": on(all[leader]["machine"], "iptables", "-D", "FORWARD", way, all[leader]["ip"], "-j", "DROP")
        all, leader = until("it is back", together(lambda a: a.keys() == all.keys()), 20)

        step("the one that leads stands still")
        pid = process(all[leader], leader)
        on(all[leader]["machine"], "kill", "-STOP", pid)
        until("the others have given it up", without(leader), 12)
        on(all[leader]["machine"], "kill", "-CONT", pid)
        all, leader = until("it is back", together(lambda a: a.keys() == all.keys()), 20)

        step("a rolling deploy")
        kubectl("set", "image", "deployment/app", "app=app:2")
        everybody = set(all)
        def rolled():
            then = pods(whole=True)
            # One that was not to end after this was read has said all of it while it was to go on.
            for name in then.keys() & pods().keys():
                everybody.add(name)
                reached = [len(x.split(" led by")[0].split()) - 1 for x in then[name]["lines"] if x.startswith("reaches ")]
                # A new one is alone until it has found the others. Then it never is again, unless it was cut off before this.
                found = next((i for i, n in enumerate(reached) if n > 1), len(reached))
                if name not in all: assert min(reached[found:], default=2) > 1, f"{name} was left alone: {then[name]['lines']}"
                elif then[name]["said"]: assert reached[-1] > 1, f"{name} was left alone"
            return together(lambda a: not a.keys() & all.keys())()
        new, leader = until("all are new, and together", rolled, 120)
        healthy(new)
        print(f"            {len(everybody)} pods in all, and nobody was left alone")

        step("pods that keep their names")
        kubectl("delete", "deployment", "app", "--wait=true")
        kubectl("apply", "-f", "-", text=description.replace("kind: Deployment", "kind: StatefulSet").replace("spec:\n  replicas", "spec:\n  serviceName: app\n  podManagementPolicy: Parallel\n  replicas"))
        named = lambda a: a.keys() == {"app-0", "app-1", "app-2"}
        all, leader = until("they found each other", together(named), 120)
        kubectl("delete", "pod", leader, "--wait=false")
        old = all[leader]
        all, leader = until("another one of that name takes its place", together(lambda a: named(a) and a[leader]["uid"] != old["uid"]))
        until("nobody reaches it with the address of the old one", silent)
        healthy(all)
    print("all is well")


main()
