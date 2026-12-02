#!/bin/zsh
# Measure RSS idle and under load for A, B.compile, and D (JVM + OPA server
# separately and summed), at a single data scale.
#
# Env:
#   DATA_SCALE=80k|1m|10m    data document scale (default: 80k)
#   SAMPLES=120              peak-sample count during load (default: 120 at ~0.25s cadence = ~30s)
#   JVM_FLAGS=…              default JVM flags (default empty = JVM takes what it wants)
#   RUN_CONTAINER=1          also run B.compile with container-like flags
#                             (-Xmx256m -XX:+UseSerialGC)
set -euo pipefail

cd ${0:A:h:h}

JAVA=/usr/local/Cellar/openjdk/25/libexec/openjdk.jdk/Contents/Home/bin/java
DATA_SCALE=${DATA_SCALE:-80k}
DATA_PATH=fixtures/data.${DATA_SCALE}.json
POLICY_WASM=build/policy.wasm
INPUTS=fixtures/inputs.jsonl
SAMPLES=${SAMPLES:-120}

[[ -f $DATA_PATH ]] || /usr/bin/python3 fixtures/gendata.py --scale "$DATA_SCALE"
[[ -f $POLICY_WASM ]] || policy/build.sh

out=./build/rss-${DATA_SCALE}.txt
rm -f $out
printf "# RSS bench, data scale=%s  samples_during_load=%s\n" "$DATA_SCALE" "$SAMPLES" >> $out
printf "# fields: config state rss_kib_idle rss_kib_peak rss_kib_mean note\n" >> $out

cp="/tmp/java-cli/lib/*"

# peakRss PID -> kib_peak kib_mean
peakRss() {
  local pid=$1 i=0 peak=0 sum=0 n=0 kb
  while (( i < SAMPLES )); do
    kb=$(/bin/ps -o rss= -p "$pid" 2>/dev/null | tr -d ' ')
    [[ -z $kb ]] && break
    (( kb > peak )) && peak=$kb
    sum=$(( sum + kb ))
    (( n++ ))
    sleep 0.25
    (( i++ ))
  done
  local mean=0
  (( n > 0 )) && mean=$(( sum / n ))
  printf "%d %d\n" $peak $mean
}

idleRss() {  # three samples a second apart, min/mean/max
  local pid=$1 kbs=()
  for _ in 1 2 3; do
    kbs+=("$(/bin/ps -o rss= -p "$pid" | tr -d ' ')")
    sleep 1
  done
  local sum=0; for k in $kbs; do (( sum += k )); done
  printf "%d\n" $(( sum / ${#kbs[@]} ))
}

# ---------- A ----------
echo "=== A (Go, 20s idle + load bench) ==="
./go-baseline/bin/go-baseline bench -calls 500000 -warmup 2000 >/dev/null 2>&1 &
A_PID=$!
sleep 1
A_IDLE=$(idleRss $A_PID)
read A_PEAK A_MEAN <<< "$(peakRss $A_PID)"
wait $A_PID 2>/dev/null || true
printf "A single_thread %d %d %d Go+OPA-lib,one-prepared-query\n" "$A_IDLE" "$A_PEAK" "$A_MEAN" >> $out
echo "  A idle=${A_IDLE}KiB  peak=${A_PEAK}KiB  mean=${A_MEAN}KiB"

# ---------- B.compile ----------
echo "=== B.compile (Java 25, default flags) ==="
$JAVA $JVM_FLAGS -cp "$cp" \
  -Dcalls=500000 -Dwarmup=2000 -Dmode=runtime-compile \
  -Dpolicy.wasm=$(pwd)/$POLICY_WASM -Ddata.json=$(pwd)/$DATA_PATH \
  -Dinputs=$(pwd)/$INPUTS \
  net.harborlight.spike.cli.Bench >/dev/null 2>&1 &
B_PID=$!
sleep 2    # JVM/Endive boot + warm
B_IDLE=$(idleRss $B_PID)
read B_PEAK B_MEAN <<< "$(peakRss $B_PID)"
wait $B_PID 2>/dev/null || true
printf "B.compile.default single_thread %d %d %d JVM25-defaults,Endive-runtime-compile\n" "$B_IDLE" "$B_PEAK" "$B_MEAN" >> $out
echo "  B.compile idle=${B_IDLE}KiB  peak=${B_PEAK}KiB  mean=${B_MEAN}KiB"

# ---------- B.compile, container-like flags ----------
if [[ -n ${RUN_CONTAINER:-1} ]]; then
  echo "=== B.compile (-Xmx256m -XX:+UseSerialGC) ==="
  $JAVA -Xmx256m -XX:+UseSerialGC -cp "$cp" \
    -Dcalls=500000 -Dwarmup=2000 -Dmode=runtime-compile \
    -Dpolicy.wasm=$(pwd)/$POLICY_WASM -Ddata.json=$(pwd)/$DATA_PATH \
    -Dinputs=$(pwd)/$INPUTS \
    net.harborlight.spike.cli.Bench >/dev/null 2>&1 &
  BC_PID=$!
  sleep 2
  BC_IDLE=$(idleRss $BC_PID)
  read BC_PEAK BC_MEAN <<< "$(peakRss $BC_PID)"
  wait $BC_PID 2>/dev/null || true
  printf "B.compile.container single_thread %d %d %d Xmx256m,SerialGC,Endive-runtime-compile\n" "$BC_IDLE" "$BC_PEAK" "$BC_MEAN" >> $out
  echo "  B.compile(container) idle=${BC_IDLE}KiB  peak=${BC_PEAK}KiB  mean=${BC_MEAN}KiB"
fi

# ---------- D ----------
echo "=== D (Java 25 + opa run --server) ==="
${OPA:-$(command -v opa)} run --server --addr=127.0.0.1:8181 policy/harborlight.rego $DATA_PATH > /tmp/opa-server.log 2>&1 &
OPA_PID=$!
sleep 1.5
# OPA idle RSS
OPA_IDLE=$(idleRss $OPA_PID)
# Start the Java client in bench mode
$JAVA $JVM_FLAGS -cp "$cp" \
  -Dcalls=500000 -Dwarmup=2000 -Dengine=remote \
  -Dpolicy.wasm=$(pwd)/$POLICY_WASM -Ddata.json=$(pwd)/$DATA_PATH \
  -Dinputs=$(pwd)/$INPUTS \
  net.harborlight.spike.cli.Bench >/dev/null 2>&1 &
D_PID=$!
sleep 2
D_IDLE=$(idleRss $D_PID)
read D_PEAK D_MEAN <<< "$(peakRss $D_PID)"
# OPA server under load (sampled while D_PID ran)
read OPA_PEAK OPA_MEAN <<< "$(peakRss $OPA_PID)"
wait $D_PID 2>/dev/null || true
kill $OPA_PID 2>/dev/null; wait 2>/dev/null || true
printf "D.jvm single_thread %d %d %d java25-defaults,http-keepalive\n" "$D_IDLE" "$D_PEAK" "$D_MEAN" >> $out
printf "D.opa single_thread %d %d %d opa-run-server\n" "$OPA_IDLE" "$OPA_PEAK" "$OPA_MEAN" >> $out
printf "D.total single_thread %d %d %d sum(jvm+opa)\n" "$((D_IDLE+OPA_IDLE))" "$((D_PEAK+OPA_PEAK))" "$((D_MEAN+OPA_MEAN))" >> $out
echo "  D.jvm    idle=${D_IDLE}KiB  peak=${D_PEAK}KiB  mean=${D_MEAN}KiB"
echo "  D.opa    idle=${OPA_IDLE}KiB  peak=${OPA_PEAK}KiB  mean=${OPA_MEAN}KiB"
echo "  D.total  idle=$((D_IDLE+OPA_IDLE))KiB  peak=$((D_PEAK+OPA_PEAK))KiB  mean=$((D_MEAN+OPA_MEAN))KiB"

echo
echo "Wrote $out"
cat $out
