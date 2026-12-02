#!/usr/bin/env bash
# Measure RSS idle and under load for A, B.compile, and D (JVM + OPA server
# separately and summed), at a single data scale. Runs under bash 3.2+
# (macOS /bin/bash) and newer. The arithmetic avoids the `(( n++ ))` form so
# `set -e` does not kill sampling when a counter starts at zero.
#
# Env:
#   DATA_SCALE=80k|1m|10m    data document scale (default: 80k)
#   SAMPLES=120              peak-sample count during load (default: 120 at ~0.25s cadence = ~30s)
#   JVM_FLAGS=…              extra JVM flags (default: empty)
#   RUN_CONTAINER=1|0        also run B.compile with container-like flags
#                             (-Xmx256m -XX:+UseSerialGC); default 1
#   JAVA_HOME=…              path to a JDK; else `java` on PATH
#   OPA=…                    path to the opa binary; else on PATH
set -euo pipefail

# Resolve repo root without zsh's ${0:A:h:h} so bash runs this too.
script_dir=$(cd "$(dirname "$0")" && pwd)
cd "$script_dir/.."

# JAVA: prefer JAVA_HOME, else PATH. No hardcoded machine paths.
if [[ -n ${JAVA_HOME:-} && -x $JAVA_HOME/bin/java ]]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA=$(command -v java) || { echo "java not found; set JAVA_HOME or put java on PATH" >&2; exit 2; }
fi

DATA_SCALE=${DATA_SCALE:-80k}
DATA_PATH=fixtures/data.${DATA_SCALE}.json
POLICY_WASM=build/policy.wasm
INPUTS=fixtures/inputs.jsonl
SAMPLES=${SAMPLES:-120}
JVM_FLAGS=${JVM_FLAGS:-}
# Split JVM_FLAGS into separate arguments ("-Xmx64m -XX:+UseSerialGC" is two
# flags, not one). The ${a[@]+...} form keeps bash 3.2 + `set -u` happy when
# the array is empty.
JVM_ARGS=()
[[ -n $JVM_FLAGS ]] && read -r -a JVM_ARGS <<< "$JVM_FLAGS"

[[ -f $DATA_PATH ]] || /usr/bin/python3 fixtures/gendata.py --scale "$DATA_SCALE"
[[ -f $POLICY_WASM ]] || policy/build.sh

# Classpath: use the Gradle installDist layout under the project, not a
# hardcoded /tmp path. Build it if it's missing.
cli_install="java-core/cli/build/install/java-cli"
if [[ ! -d $cli_install/lib ]]; then
    (cd java-core && ./gradlew :cli:installDist -q)
fi
cp="$(pwd)/$cli_install/lib/*"

out=./build/rss-${DATA_SCALE}.txt
mkdir -p build
rm -f "$out"
printf "# RSS bench, data scale=%s  samples_during_load=%s\n" "$DATA_SCALE" "$SAMPLES" >> "$out"
printf "# fields: config state rss_kib_idle rss_kib_peak rss_kib_mean note\n" >> "$out"

# rss PID -> RSS in KiB, or empty once the process has exited. `|| true`
# matters: under `set -o pipefail` a failing ps would otherwise end the
# caller's subshell and the sampler would report 0.
rss() {
    /bin/ps -o rss= -p "$1" 2>/dev/null | tr -d ' ' || true
}

# peakRss PID -> kib_peak kib_mean. The $((…)) assignments are used
# everywhere because the `(( n++ ))` form exits non-zero when n was 0,
# which `set -e` catches and silently ends the sampler.
peakRss() {
    local pid=$1 i=0 peak=0 sum=0 n=0 kb mean=0
    while [ "$i" -lt "$SAMPLES" ]; do
        kb=$(rss "$pid")
        if [[ -z $kb ]]; then break; fi
        if [ "$kb" -gt "$peak" ]; then peak=$kb; fi
        sum=$((sum + kb))
        n=$((n + 1))
        sleep 0.25
        i=$((i + 1))
    done
    if [ "$n" -gt 0 ]; then mean=$((sum / n)); fi
    printf "%d %d\n" "$peak" "$mean"
}

# peakRssPair LEAD OTHER -> lead_peak lead_mean other_peak other_mean.
# Samples both processes at the same instants while LEAD is alive, so the
# OPA server is measured under the client's load, not after it.
peakRssPair() {
    local a=$1 b=$2 i=0 ka kb pa=0 sa=0 pb=0 sb=0 n=0 ma=0 mb=0
    while [ "$i" -lt "$SAMPLES" ]; do
        ka=$(rss "$a")
        if [[ -z $ka ]]; then break; fi
        kb=$(rss "$b")
        kb=${kb:-0}
        if [ "$ka" -gt "$pa" ]; then pa=$ka; fi
        if [ "$kb" -gt "$pb" ]; then pb=$kb; fi
        sa=$((sa + ka)); sb=$((sb + kb))
        n=$((n + 1))
        sleep 0.25
        i=$((i + 1))
    done
    if [ "$n" -gt 0 ]; then ma=$((sa / n)); mb=$((sb / n)); fi
    printf "%d %d %d %d\n" "$pa" "$ma" "$pb" "$mb"
}

# idleRss PID -> average of three 1s-apart samples.
idleRss() {
    local pid=$1 sum=0 n=0 kb
    for _ in 1 2 3; do
        kb=$(rss "$pid")
        if [[ -z $kb ]]; then break; fi
        sum=$((sum + kb))
        n=$((n + 1))
        sleep 1
    done
    if [ "$n" -eq 0 ]; then printf "0\n"; return; fi
    printf "%d\n" "$((sum / n))"
}

# ---------- A ----------
echo "=== A (Go, 20s idle + load bench) ==="
./go-baseline/bin/go-baseline bench -calls 500000 -warmup 2000 >/dev/null 2>&1 &
A_PID=$!
sleep 1
A_IDLE=$(idleRss "$A_PID")
read A_PEAK A_MEAN <<< "$(peakRss "$A_PID")"
wait "$A_PID" 2>/dev/null || true
printf "A single_thread %d %d %d Go+OPA-lib,one-prepared-query\n" "$A_IDLE" "$A_PEAK" "$A_MEAN" >> "$out"
echo "  A idle=${A_IDLE}KiB  peak=${A_PEAK}KiB  mean=${A_MEAN}KiB"

# ---------- B.compile ----------
echo "=== B.compile (Java 25, flags: ${JVM_FLAGS:-defaults}) ==="
"$JAVA" ${JVM_ARGS[@]+"${JVM_ARGS[@]}"} -cp "$cp" \
  -Dcalls=500000 -Dwarmup=2000 -Dmode=runtime-compile \
  -Dpolicy.wasm="$(pwd)/$POLICY_WASM" -Ddata.json="$(pwd)/$DATA_PATH" \
  -Dinputs="$(pwd)/$INPUTS" \
  net.harborlight.spike.cli.Bench >/dev/null 2>&1 &
B_PID=$!
sleep 2    # JVM/Endive boot + warm
B_IDLE=$(idleRss "$B_PID")
read B_PEAK B_MEAN <<< "$(peakRss "$B_PID")"
wait "$B_PID" 2>/dev/null || true
printf "B.compile single_thread %d %d %d flags=%s,Endive-runtime-compile\n" "$B_IDLE" "$B_PEAK" "$B_MEAN" "${JVM_FLAGS:-defaults}" >> "$out"
echo "  B.compile idle=${B_IDLE}KiB  peak=${B_PEAK}KiB  mean=${B_MEAN}KiB"

# ---------- B.compile, container-like flags ----------
if [[ ${RUN_CONTAINER:-1} == 1 ]]; then
    echo "=== B.compile (-Xmx256m -XX:+UseSerialGC) ==="
    "$JAVA" -Xmx256m -XX:+UseSerialGC -cp "$cp" \
      -Dcalls=500000 -Dwarmup=2000 -Dmode=runtime-compile \
      -Dpolicy.wasm="$(pwd)/$POLICY_WASM" -Ddata.json="$(pwd)/$DATA_PATH" \
      -Dinputs="$(pwd)/$INPUTS" \
      net.harborlight.spike.cli.Bench >/dev/null 2>&1 &
    BC_PID=$!
    sleep 2
    BC_IDLE=$(idleRss "$BC_PID")
    read BC_PEAK BC_MEAN <<< "$(peakRss "$BC_PID")"
    wait "$BC_PID" 2>/dev/null || true
    printf "B.compile.container single_thread %d %d %d Xmx256m,SerialGC,Endive-runtime-compile\n" "$BC_IDLE" "$BC_PEAK" "$BC_MEAN" >> "$out"
    echo "  B.compile(container) idle=${BC_IDLE}KiB  peak=${BC_PEAK}KiB  mean=${BC_MEAN}KiB"
fi

# ---------- D ----------
echo "=== D (Java 25 + opa run --server) ==="
OPA_BIN=${OPA:-$(command -v opa)} || { echo "opa not found" >&2; exit 2; }
"$OPA_BIN" run --server --addr=127.0.0.1:8181 policy/harborlight.rego "$DATA_PATH" > /tmp/opa-server.log 2>&1 &
OPA_PID=$!
sleep 1.5
OPA_IDLE=$(idleRss "$OPA_PID")
"$JAVA" ${JVM_ARGS[@]+"${JVM_ARGS[@]}"} -cp "$cp" \
  -Dcalls=500000 -Dwarmup=2000 -Dengine=remote \
  -Dpolicy.wasm="$(pwd)/$POLICY_WASM" -Ddata.json="$(pwd)/$DATA_PATH" \
  -Dinputs="$(pwd)/$INPUTS" \
  net.harborlight.spike.cli.Bench >/dev/null 2>&1 &
D_PID=$!
sleep 2
D_IDLE=$(idleRss "$D_PID")
read D_PEAK D_MEAN OPA_PEAK OPA_MEAN <<< "$(peakRssPair "$D_PID" "$OPA_PID")"
wait "$D_PID" 2>/dev/null || true
kill "$OPA_PID" 2>/dev/null; wait 2>/dev/null || true
printf "D.jvm single_thread %d %d %d flags=%s,http-keepalive\n" "$D_IDLE" "$D_PEAK" "$D_MEAN" "${JVM_FLAGS:-defaults}" >> "$out"
printf "D.opa single_thread %d %d %d opa-run-server\n" "$OPA_IDLE" "$OPA_PEAK" "$OPA_MEAN" >> "$out"
printf "D.total single_thread %d %d %d sum(jvm+opa)\n" "$((D_IDLE+OPA_IDLE))" "$((D_PEAK+OPA_PEAK))" "$((D_MEAN+OPA_MEAN))" >> "$out"
echo "  D.jvm    idle=${D_IDLE}KiB  peak=${D_PEAK}KiB  mean=${D_MEAN}KiB"
echo "  D.opa    idle=${OPA_IDLE}KiB  peak=${OPA_PEAK}KiB  mean=${OPA_MEAN}KiB"
echo "  D.total  idle=$((D_IDLE+OPA_IDLE))KiB  peak=$((D_PEAK+OPA_PEAK))KiB  mean=$((D_MEAN+OPA_MEAN))KiB"

echo
echo "Wrote $out"
cat "$out"
