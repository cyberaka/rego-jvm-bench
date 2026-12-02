# Reproduction on an Apple M3 Pro (2 December 2026)

Reproduces `docs/RESULTS.md` §9 at commit 873e1cb. Single runs, one machine. Conformance reproduces exactly; latency has the same shape; memory is higher than the reference.

## Machine and toolchain

| | |
|---|---|
| CPU / RAM / OS | Apple M3 Pro, 12 cores (6 performance + 6 efficiency), 36 GiB, macOS 26.7.3 |
| JDK | OpenJDK 25.0.5.1 |
| Go | 1.27.3 darwin/arm64 (same pin as RESULTS; `go.mod` needs 1.26.0) |
| OPA | v1.23.0 darwin/arm64 (static) |
| Gradle | 9.1.0 |
| Machine state | About 73 to 77% CPU idle during the timing runs (other applications were running). Not a quiet machine. |

## Result

| Check | Expected | Observed |
|---|---|---|
| A vs B differing lines (12,770 fixtures) | 0 | **0** |
| A vs D differing lines (12,770 fixtures) | 0 | **0** |
| `policy/build.sh --check` before the B run | pass | pass (after building; it reported STALE before the first build because `build/` is not committed) |

### Latency (50,000 calls, 2,000 warm-up, single thread)

| | Reference p50 / p95 / p99 (µs) | This machine p50 / p95 / p99 (µs) |
|---|---|---|
| A Go + OPA library | 230 / 345 / 862 | 123 / 178 / 345 |
| B.compile Java + wasm | 53 / 119 / 174 | 26 / 51 / 55 |
| D Java core + OPA server | 487 / 797 / 1,299 | 296 / 506 / 720 |

Shape holds: B fastest, D about 2.4x A at p50 (reference 2.1x). Absolute numbers are lower because the CPU is faster.

### Peak RSS under a 500,000-call load (MiB, 1 MiB = 1,024 KiB)

| Config | Reference | This machine |
|---|---|---|
| A | 50 | 61 |
| B.compile, JVM defaults | 481 | 671 |
| B.compile, `-Xmx256m -XX:+UseSerialGC` | 484 | 386 |
| D, Java client, JVM defaults | 270 | 491 and 534 (two runs) |
| D, OPA server | 40 | 55 |
| D total, JVM defaults | 310 | 545 and 589 |
| D total, `-Xmx64m -XX:+UseSerialGC` (JVM 188 + OPA 55) | about 190 | 243 |
| D total, `-Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1` (JVM 110 + OPA 55) | about 138 | 164 |

Delta over A on this machine: +182 MiB (tuned flags) and +103 MiB (C1 only), against +139 and +87 in the reference. The memory delta does **not** reproduce within the reference's range. The JVM default heap scales with machine RAM (36 GiB here), which probably explains the larger default-flags numbers (INFERRED). The tuned-flags latency (reference: no cost) was not re-measured.

## Commands

Environment for every Go command: Go 1.27.3 and OPA on `PATH`; `GOPROXY` and `GOSUMDB` pointed at a private Go module proxy; `GOFLAGS=-mod=mod`.

```bash
./policy/build.sh --check            # STALE first (no build/), then:
./policy/build.sh                    # 356,968-byte policy.wasm
(cd go-baseline && go build -o bin/go-baseline .)
./go-baseline/bin/go-baseline export                       # 12,770 decisions
(cd java-core && ~/opt/gradle-9.1.0/bin/gradle -I /private/tmp/dt-gradle-init.gradle --no-daemon :cli:build -q)
# extract java-cli.tar into java-core/cli/build/install/, then §9 steps 3, 4 and 5 unchanged
# (D's first export used OPA on 127.0.0.1:8182 because 8181 was in use; timing used 8181)
./go-baseline/bin/go-baseline bench -calls 50000 -warmup 2000
JAVA_OPTS="-Dcalls=50000 -Dwarmup=2000 -Dpolicy.wasm=... -Ddata.json=... -Dinputs=..." java-core/cli/build/install/java-cli/bin/java-bench
JAVA_OPTS="-Dengine=remote -Dremote.base=http://127.0.0.1:8181 -Dcalls=50000 -Dwarmup=2000 ..." java-core/cli/build/install/java-cli/bin/java-bench
OPA=$HOME/opt/opa zsh <patched copy of scripts/rss-bench.sh>        # A and D (default flags)
zsh <small sampler script>                                          # B, D tuned, D C1-only
```

## Deviations from the documented steps

1. **Mirrors.** OPA, Go and Gradle came from a private artifact mirror; Go modules, Maven dependencies and plugins came through private proxies (a per-command Gradle init script, outside the repo). Nothing came from a public registry. sha256 of each download matched the mirror's published value.
2. **`gradlew` not used.** The wrapper points at `services.gradle.org` (public), and `build.gradle.kts` declares `mavenCentral()`. Gradle 9.1.0 from the mirror was used instead, with the init script above. No repo file was changed for this.
3. **`scripts/rss-bench.sh` needed a patched copy** (kept outside the repo, not committed):
   - It hardcodes an Intel Homebrew Java path (`/usr/local/Cellar/openjdk/25/...`), which does not exist on Apple Silicon.
   - `JVM_FLAGS` is documented as defaulting to empty but is never defined, so `set -u` aborts the script.
   - `(( n++ ))` and `(( i++ ))` return status 1 when the old value is 0, so `set -e` ends the sampling function silently under zsh. A's peak and mean came back empty until these were replaced.
   - B's peak and mean still came back as 0 in the stock script, and the `-Xmx64m` run aborts at B, so B, D tuned and D C1-only were measured with a small separate sampler. Cause for B not established.
4. **Go 1.27.3** rather than the minimum 1.26.0, to match the reference pin.
5. **Single runs** on a machine that was not idle (see above).
