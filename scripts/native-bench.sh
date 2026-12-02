#!/bin/zsh
# Bench harness for D-as-native-image vs JVM D.small-heap.
#
# For each config, runs CALLS measured iterations against a fresh OPA server,
# with one sampler process polling both the client and OPA PIDs in lockstep.
# Repeats RUNS times per config and writes one TSV line per run.
#
# Env:
#   CALLS=50000          measured calls per run
#   WARMUP=2000          warmup calls per run
#   SETTLE_MS=10000      settle window in ms (matches JVM Bench)
#   RUNS=3               runs per config
#   RSS_CADENCE_MS=250   peak-RSS sampling cadence
#
# Writes build/native-bench.tsv with header + one row per run:
#   config run p50_us p95_us p99_us p999_us tput_per_s boot_ms
#   client_rss_idle_kib client_rss_peak_kib client_rss_mean_kib
#   opa_rss_idle_kib opa_rss_peak_kib opa_rss_mean_kib
set -o pipefail
unsetopt verbose xtrace 2>/dev/null || true
cd ${0:A:h:h}

NATIVE=java-core/cli-native/build/native/nativeCompile/cli-native
JVM_INSTALL=java-core/cli-native/build/install/cli-native
OPA=${OPA:-$HOME/opt/opa}
[[ -x $OPA ]] || OPA=$(command -v opa)
[[ -x $OPA ]] || { echo "opa not found"; exit 2; }

[[ -x $NATIVE ]] || { echo "native binary missing: $NATIVE (run ./gradlew :cli-native:nativeCompile)"; exit 2; }
[[ -d $JVM_INSTALL ]] || { echo "jvm install missing: $JVM_INSTALL (run ./gradlew :cli-native:installDist)"; exit 2; }

CALLS=${CALLS:-50000}
WARMUP=${WARMUP:-2000}
SETTLE_MS=${SETTLE_MS:-10000}
RUNS=${RUNS:-3}
RSS_CADENCE_MS=${RSS_CADENCE_MS:-250}

out=build/native-bench.tsv
mkdir -p build
: > $out
printf "# config\trun\tp50_us\tp95_us\tp99_us\tp999_us\ttput_per_s\tboot_ms\tclient_idle\tclient_peak\tclient_mean\topa_idle\topa_peak\topa_mean\n" >> $out

cleanup() {
    [[ -n ${OPA_PID:-} ]] && kill $OPA_PID 2>/dev/null
    [[ -n ${CLIENT_PID:-} ]] && kill $CLIENT_PID 2>/dev/null
    wait 2>/dev/null || true
}
trap cleanup EXIT INT TERM

# Sampler: watch two PIDs, write "<timestamp_ms> <client_rss> <opa_rss>" per sample
# until the client PID exits. Caller parses the file afterwards.
sampler_run() {
    local client_pid=$1 opa_pid=$2 cadence_ms=$3 samplefile=$4
    local sleep_frac
    sleep_frac=$(awk "BEGIN{printf \"%.3f\", $cadence_ms/1000}")
    : > $samplefile
    local c_rss="" o_rss=""
    while kill -0 $client_pid 2>/dev/null; do
        c_rss=$(/bin/ps -o rss= -p $client_pid 2>/dev/null | tr -d ' ')
        o_rss=$(/bin/ps -o rss= -p $opa_pid    2>/dev/null | tr -d ' ')
        [[ -z $c_rss ]] && break
        [[ -z $o_rss ]] && o_rss=0
        printf "%s %s\n" $c_rss $o_rss >> $samplefile
        sleep $sleep_frac
    done
}

reduce_peak_mean() {
    local col=$1 file=$2
    awk -v c=$col '
        { v=$c; if (v>peak) peak=v; sum+=v; n++ }
        END { if (n>0) printf "%d %d", peak, int(sum/n); else printf "0 0" }
    ' $file
}

run_one() {
    local config=$1 runno=$2; shift 2

    # Start fresh OPA.
    $OPA run --server --addr=127.0.0.1:8181 policy/harborlight.rego fixtures/data.80k.json >/tmp/opa-native-bench.log 2>&1 &
    OPA_PID=$!
    local tries=0
    until curl -sf -m 0.5 http://127.0.0.1:8181/health >/dev/null 2>&1; do
        sleep 0.25
        tries=$((tries+1))
        if (( tries > 40 )); then
            echo "  opa not ready for $config run $runno"; kill $OPA_PID 2>/dev/null; return 1
        fi
    done
    sleep 0.3
    local opa_idle=$(/bin/ps -o rss= -p $OPA_PID 2>/dev/null | tr -d ' ')

    # Start client.
    local tmpout=$(mktemp)
    "$@" bench >$tmpout 2>${tmpout}.err &
    CLIENT_PID=$!
    # Idle sample after short grace while fixtures load.
    sleep 1
    local client_idle=$(/bin/ps -o rss= -p $CLIENT_PID 2>/dev/null | tr -d ' ')
    [[ -z $client_idle ]] && client_idle=0

    # Sampler in background, run until client exits.
    local samplefile=$(mktemp)
    sampler_run $CLIENT_PID $OPA_PID $RSS_CADENCE_MS $samplefile &
    local sampler_pid=$!
    wait $CLIENT_PID
    local rc=$?
    # Sampler should exit on its own once client is gone; give it a beat.
    wait $sampler_pid 2>/dev/null || true

    local client_peak_mean opa_peak_mean
    client_peak_mean=$(reduce_peak_mean 1 $samplefile)
    opa_peak_mean=$(reduce_peak_mean 2 $samplefile)
    local client_peak=${client_peak_mean%% *}
    local client_mean=${client_peak_mean##* }
    local opa_peak=${opa_peak_mean%% *}
    local opa_mean=${opa_peak_mean##* }

    local line=$(grep '^calls=' $tmpout 2>/dev/null)
    if [[ -z $line ]]; then
        echo "  $config run $runno FAILED (rc=$rc); stderr tail:"
        tail -20 ${tmpout}.err 2>/dev/null
        kill $OPA_PID 2>/dev/null; wait 2>/dev/null
        rm -f $tmpout ${tmpout}.err $samplefile
        return 1
    fi
    local p50 p95 p99 p999 tput boot
    p50=$(echo  "$line" | sed -n 's/.*p50=\([0-9]*\)µs.*/\1/p')
    p95=$(echo  "$line" | sed -n 's/.*p95=\([0-9]*\)µs.*/\1/p')
    p99=$(echo  "$line" | sed -n 's/.*p99=\([0-9]*\)µs.*/\1/p')
    p999=$(echo "$line" | sed -n 's/.*p999=\([0-9]*\)µs.*/\1/p')
    tput=$(echo "$line" | sed -n 's/.*throughput=\([0-9.]*\)\/s.*/\1/p')
    boot=$(echo "$line" | sed -n 's/.*boot_to_first_decision_ms=\([0-9]*\).*/\1/p')

    kill $OPA_PID 2>/dev/null
    wait $OPA_PID 2>/dev/null
    rm -f $tmpout ${tmpout}.err $samplefile

    printf "%s\t%d\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n" \
        "$config" "$runno" "$p50" "$p95" "$p99" "$p999" "$tput" "$boot" \
        "$client_idle" "$client_peak" "$client_mean" \
        "$opa_idle" "$opa_peak" "$opa_mean" >> $out
    printf "  %s run %d: p50=%sµs p95=%sµs p99=%sµs tput=%s/s boot=%sms client=%s/%s/%s opa=%s/%s/%s (idle/peak/mean KiB)\n" \
        "$config" "$runno" "$p50" "$p95" "$p99" "$tput" "$boot" \
        "$client_idle" "$client_peak" "$client_mean" \
        "$opa_idle" "$opa_peak" "$opa_mean"
}

bench_native() {
    local label=$1 extra=$2 r
    for r in $(seq 1 $RUNS); do
        local -a cmd
        cmd=("$NATIVE")
        [[ -n $extra ]] && cmd+=("$extra")
        cmd+=("-Dcalls=$CALLS" "-Dwarmup=$WARMUP" "-Dsettle.ms=$SETTLE_MS")
        run_one "$label" $r "${cmd[@]}"
    done
}

bench_jvm_small() {
    local java_home=${GRAALVM_HOME:-${JAVA_HOME:-}}
    if [[ -z $java_home || ! -x $java_home/bin/java ]]; then
        echo "  skip JVM D.small-heap: set GRAALVM_HOME or JAVA_HOME"
        return 0
    fi
    local cp="$JVM_INSTALL/lib/*" r
    for r in $(seq 1 $RUNS); do
        local -a cmd
        cmd=("$java_home/bin/java" -Xmx64m -XX:+UseSerialGC -cp "$cp"
             "-Dcalls=$CALLS" "-Dwarmup=$WARMUP" "-Dsettle.ms=$SETTLE_MS"
             "net.harborlight.spike.clinative.Main")
        run_one "jvm.D.small-heap" $r "${cmd[@]}"
    done
}

echo "=== native D, default heap ==="
bench_native "native.default" ""
echo "=== native D, -Xmx64m ==="
bench_native "native.64m" "-Xmx64m"
echo "=== native D, -Xmx32m ==="
bench_native "native.32m" "-Xmx32m"
echo "=== JVM D.small-heap, -Xmx64m -XX:+UseSerialGC ==="
bench_jvm_small

echo
echo "Wrote $out"
cat $out
