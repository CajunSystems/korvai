#!/usr/bin/env bash
# Builds and runs spindle with only a JDK (21 or later), no Gradle.
#   ./build.sh                       compile into out/
#   ./build.sh stress 14 60          stress test: workers, seconds [, seed]
#   MODE=default ./build.sh bench    benchmarks: bench (state machines), spike (compiled code) or fiberBench (continuations)
set -euo pipefail
cd "$(dirname "$0")"
X=--add-exports=java.base/jdk.internal.vm=ALL-UNNAMED
rm -rf out && mkdir out
javac -d out --add-exports java.base/jdk.internal.vm=ALL-UNNAMED $(find src/main/java -name '*.java')
JAVA=(java -Xmx4g "$X" -cp out)
# MODE=single needs one virtual-thread carrier for the harness driver, as in actor-perf's run.sh
[[ "${MODE:-}" == single ]] && JAVA+=(-Djdk.virtualThreadScheduler.parallelism=1 -Djdk.virtualThreadScheduler.maxPoolSize=1)
case "${1:-}" in
  stress) shift; "${JAVA[@]}" -ea:spindle... bench.SpindleStress "$@" ;;   # with the double-poll assertion
  bench) "${JAVA[@]}" bench.SpindleBench ;;
  spike) "${JAVA[@]}" bench.SpikeBench ;;
  fiberBench) "${JAVA[@]}" bench.SpindleFiberBench ;;
  "") echo "built into out/" ;;
  *) echo "unknown command $1" >&2; exit 2 ;;
esac
