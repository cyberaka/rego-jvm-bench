# Results — Java decision core with OPA (rego-jvm-bench)

Status: **work in progress** — primary correctness and latency results on the 80k
data scale are in, plus GraalVM native-image numbers for D (§3.2); the
1m/10m data sweep, AOT-cache numbers, concurrent benches and wrappers
are not yet done.

Headline: **the drift harness caught a build-skew bug, not an engine bug.**
On a fresh build from this commit, B (Java + OPA wasm via Endive and
`opa-java-wasm`) is **byte-identical to A** on all 12,770 fixtures. The
987-mismatch finding reported in the first pass of this spike was traced
to a stale `build/policy.wasm` on the spike machine: B was evaluating a
wasm compiled from the pre-fix r8 rego, while A was evaluating the current
rego source through the Go library (fresh on every run). Rebuilding the
wasm from this commit's rego and re-running B reproduces 100% match. The
original diagnosis of an Endive / opa-java-wasm aggregation bug is
**withdrawn**: `repro/set-intersection/ISSUE.md` carries a withdrawn
banner and stays in the tree as the investigation record. The drift
harness earned its keep — just against a different drift source than first
suspected. See §1 for the full root-cause narrative.

## Contestants

| Tag | Shape | Engine | Who ran it |
|-----|-------|--------|------------|
| **A** | Go binary | `github.com/open-policy-agent/opa/v1/rego` interpreter | `go-baseline/` |
| **B.interp** | Java 25 service | OPA wasm via Endive interpreter (`disableCompiler()`) | `java-core/{decision-core, policy-engine-wasm, cli}` |
| **B.compile** | Java 25 service | OPA wasm via Endive runtime compiler (wasm → JVM bytecode) | same |
| **D** | Java 25 service | HTTP call to `opa run --server` on localhost | `java-core/{decision-core, policy-engine-remote, cli}` |
| **D.native** | D, built as a GraalVM native image (no wasm, no framework) | same HTTP call to `opa run --server` | `java-core/cli-native/` — see §3.2 |

Not run yet: **C** (B.compile as a GraalVM native image) — deferred. Endive's
runtime wasm→JVM compiler is not reachable at build time, so B.compile
cannot be AOT-compiled as-is; getting B into a native image would mean
dropping the compiler and running Endive in interpreter mode (and
accepting the ~97× latency gap in §2).

## Machine (observed)

```
uname: Darwin 25.6.0  x86_64 (macOS 26.7.3)
CPU:   Intel(R) Core(TM) i7-9750H @ 2.60GHz  (6 cores / 12 threads)
RAM:   16 GiB
JDK:   OpenJDK 25 (Homebrew)
Go:    1.27.3
OPA:   v1.23.0 darwin_amd64 (direct binary, sha256-verified)
```

The laptop stayed on AC power; no Spotlight indexing was active during the
runs. 3 runs per configuration not yet done — numbers here are single runs.

## Versions (observed, pinned)

| Component | Pin | Note |
|-----------|-----|------|
| OPA | v1.23.0 | Released 2026-11-26. `opa build -t wasm` still supported. |
| `opa-java-wasm` | 2.1.1 | Maven coord `org.openpolicyagent:opa-java-wasm:2.1.1`. |
| Endive (runtime) | 1.2.0 | **Transitive** — opa-java-wasm 2.1.1's pom pins 1.2.0. (Earlier notes about an Endive aggregation bug are withdrawn — see §1 and `repro/set-intersection/ISSUE.md`.) |
| Endive (compiler) | 1.2.0 | Same pin. |
| Java | 25 LTS | Homebrew `openjdk` on Intel macOS. |
| Go | 1.27.3 | OPA v1.23.0 declares `go 1.26.0` in its go.mod; 1.27 works. |

## Policy and fixtures (observed)

- `policy/harborlight.rego`: 10 coverage rules targeting one built-in family
  each (role check, object compare, graph lookup, time parse, HMAC, JWT HS256,
  regex, set intersection, nested object.get, time-of-day). HS256 only; no
  `io.jwt.verify_eddsa` (documented wasm gap).
- Data document `fixtures/data.80k.json`: 124 KiB, seeded, deterministic.
  Variants `data.1m.json` (1.7 MiB) and `data.10m.json` (27 MiB) also
  generated (not committed).
- Fixtures `fixtures/inputs.jsonl`: **12,770 total**, seeded. 12,500 base
  (per-rule allow/near-miss deny alternating every 10 fixtures), 250
  adversarial, 20 real-clock. Allow/deny split: **53% / 47%** overall.
- Determinism guard `scripts/determinism.sh`: A's export is byte-identical
  across `GOMAXPROCS=default` and `GOMAXPROCS=1`.

## 1. Correctness — the drift-harness finding (stale-build artifact)

Each contestant's `decisions.jsonl` is diffed byte-for-byte against A's
`decisions.A.jsonl` (the oracle). JSON is canonicalised on both sides: map
keys sorted, `allowed_rules` / `deny_reasons` arrays sorted before serialising
(mirrored sort, not in the policy).

**Set order.** Rego sets JSON-serialise as arrays, indistinguishable from
rego arrays on the wire; wasm and Go OPA do not emit them in the same
order. `CanonicalJson` normalises the two fields we know are sets
(`allowed_rules`, `deny_reasons`) by name. A different policy with
set-valued outputs on other field names must register them via
`CanonicalJson.encode(obj, "field1", "field2")`, or sort before diffing
externally. **Callers must not depend on set order** on the raw-JSON
output path (`-Dentrypoint=<non-harborlight>` in `cli`); there is no
Harborlight-shaped canonicaliser there.

| Contestant | Identical | Mismatched | Match |
|-----|---:|---:|---:|
| B.compile (and B.interp — same output) | **12,770** | **0** | **100%** |
| D (Java + remote OPA) | **12,770** | **0** | **100%** |

A fresh build of this commit produces B byte-identical to A over the full
12,770-fixture suite. The earlier 7.7% divergence (987 r8-pattern
mismatches) reported by this spike turned out not to be an engine bug.

### Root cause — stale `build/policy.wasm` on the spike machine

OBSERVED:

- `policy/harborlight.rego` landed at commit `120bb23` on 2026-12-02 05:43.
  Rule 8's body used `allowed := session.allowed_personas & {"press"};
  count(allowed) > 0` — which, in Rego, is `array & set` on the raw
  `allowed_personas` JSON array and is semantically ill-defined; it
  evaluates to deny on many inputs that should allow.
- The rule was rewritten at commit `ec5d303` on 2026-12-02 05:47 to
  `user_set := {p | some p in …}; sess_set := {p | some p in …}; overlap
  := user_set & sess_set; "press" in overlap`.
- A reads the `.rego` source through `rego.PreparedEvalQuery` and recompiles
  per process; A is always on the current rego.
- B reads `build/policy.wasm`, which was built once at `120bb23` (old r8)
  and not rebuilt after `ec5d303`.
- Confirmed in this session: a wasm built from `git show 120bb23:policy/
  harborlight.rego`, fed to B's current engine against the current
  `fixtures/`, produces `decisions.B.jsonl` byte-identical (md5
  `53087466ce38c968849e165a5979ad40`) to the spike's recorded
  `decisions.B.jsonl`. **987 mismatches, same breakdown: 625 on r8-tagged
  fixtures, 213 on r7-tagged, 149 on r9-tagged — all explained by A firing
  `r8_press_permissions` while old-r8 B returned `no_rule_matched`.**
- A wasm built from the current (ec5d303 onwards) rego, run through the
  same B engine, produces B ≡ A over all 12,770 fixtures. Rebuild is
  deterministic within a fixed working directory (3/3 identical md5s).

So the drift harness was doing exactly what it claims to: catching that
A and B were evaluating different inputs. The inputs differed not because
of an engine quirk but because the compiled wasm artifact on disk was
older than its rego source. **"Stale build" is the drift source.** This is
an easy class of bug to miss: nothing in `opa build`, nothing in
`opa-java-wasm`, nothing in Endive is wrong; A is compiling fresh every
process launch, so the skew only appears when B loads a pre-compiled
artifact.

### Withdrawal note

The six-step repro ladder, the step-6 "decision aggregation" theory, and
the draft upstream report (`repro/set-intersection/ISSUE.md`) are all
**withdrawn**. They were an investigation into a phantom. Those files
now carry a withdrawn banner but stay in the tree as the paper trail:
anyone diagnosing a future divergence should see how far a wrong
hypothesis can run before the simpler explanation is ruled in.

### Build-skew guard (added)

`policy/build.sh` now embeds the source rego's sha256 in a sibling
`build/policy.wasm.sha256` and refuses to produce a wasm whose rego
source is older than any `.rego` input. The exporters (`go-baseline`
and the Java CLI) still trust their caller to pass a matching wasm, but
the build step is now the single point that can produce a skew — and it
checks itself. See §9 for the exact flow.

## 2. Latency — all-fixture, warm, single-thread, 80k data

All timers wrap the engine's `evaluate(Map<String,Object>)` call via
`System.nanoTime()` / Go `time.Now()`. What's included in each timer:

- **A**: `rego.EvalInput(Go map)` which parses into `ast.Value`, eval, result
  value extraction. Excludes JSONL scan and canonical marshal.
- **B**: `ObjectMapper.writeValueAsString(map)` + `OpaPolicy.evaluate(String)`
  (SDK marshal into linear memory + `opa_eval` + result dump) +
  `ObjectMapper.readTree(resultJson)`. Excludes JSONL scan and canonical marshal.
- **D**: `ObjectMapper.writeValueAsString(map)` + `HttpClient.send()`
  round-trip (localhost) + `ObjectMapper.readTree(resp.body())`. Excludes
  JSONL scan and canonical marshal.

50,000 warm calls, 2,000 warm-up discarded. JVM: additional 10s or 50,000-call
settle; HotSpot's inliner reports steady by then.

| config | p50 | p95 | p99 | p999 | throughput (/s) | boot_to_first (ms) |
|--------|---:|---:|---:|---:|---:|---:|
| A | 230 µs | 345 µs | 862 µs | 1,033 µs | 3,989 | &lt;1 (Go) |
| B.interp | 5,157 µs | 7,914 µs | 8,553 µs | 10,228 µs | 182 | 1,235 |
| B.compile | 53 µs | 118 µs | 146 µs | 209 µs | 15,645 | 1,350 |
| D | 487 µs | 797 µs | 1,299 µs | 1,674 µs | 1,892 | 293 (JVM) + OPA server boot |

Observations:

- **B.compile is ~4x faster than A** on p50 and ~4.2x on throughput, and
  **correct** on all 12,770 fixtures (re-verified on fresh wasm this session).
  A 200,000-call rerun on this commit gave p50=53 / p95=119 / p99=174 /
  p999=307 µs, within noise of the row above.
- **B.interpreter is ~22x slower than A**; interpreter → compiler is **~97x**
  on this policy. That is the biggest single factor in B's performance.
- **D is ~2.1x slower than A** on p50, and 100% correct. The HTTP localhost
  hop accounts for ~400 µs of per-call cost on top of OPA's own eval. Keep-
  alive is on (JDK `HttpClient` default).
- Startup to first decision: A is effectively zero (Go binary); B's boot is
  dominated by SDK init + Endive JIT setup (~1.25 s regardless of execution
  mode); D's JVM side is 293 ms + however long the OPA server takes to load
  the bundle (not yet timed cleanly).

## 3. Memory (RSS) — idle and under load, 80k data, single-thread

Sampled every 500 ms during a 300,000-call bench; peak is the max sample,
mean is the average across the load window. Idle is three 1-second samples
after warm-up.

| config | idle (KiB) | peak (KiB) | mean (KiB) | note |
|--------|---:|---:|---:|------|
| **A** | 49,912 | 50,724 | 50,583 | Go binary, one prepared query. |
| **B.compile** (JVM defaults) | 402,584 | 492,224 | 428,460 | JVM25 defaults; Endive compiler. |
| **B.compile** (`-Xmx256m -XX:+UseSerialGC`) | 283,604 | 495,196 | 428,201 | **`-Xmx` doesn't cap RSS** — the wasm→JVM JIT lives in metaspace / code-cache / direct buffers, outside the Java heap. |
| **D** (JVM, HTTP client) | 212,696 | 276,340 | 264,817 | JVM25 defaults; no Endive, no wasm. |
| **D** (opa server) | 28,628 | 41,064 | 40,323 | A stock `opa run --server`. |
| **D total (sum)** | 241,324 | 317,404 | 305,140 | Peak JVM + peak OPA. |

Observations:

- **A is roughly an order of magnitude smaller than any JVM option.** ~50 MiB.
- **D total (317 MiB) is ~65% of B.compile's peak (492 MiB).** Within the JVM
  options, pushing the engine into a separate OPA process keeps the JVM
  footprint smaller, because the Endive JIT'd wasm code is big.
- **Container-like flags (`-Xmx256m -XX:+UseSerialGC`) don't shrink B's peak.**
  They cut idle RSS from 402 MiB → 284 MiB (less heap), but peak still hits
  ~495 MiB. The runtime-compile Endive output lives in **non-heap** memory
  that `-Xmx` cannot touch, and the mean under load is unchanged. This is a
  finding for anyone planning to deploy B in a tight-memory container.
- OPA server by itself under load: **~40 MiB** on this policy. Cheaper than
  a fresh JVM at idle.

### 3.1 D under tight JVM flags — RSS vs latency

D is the deployable Java path, so sweep its JVM flags
to find how small it compresses without giving back too much latency. Same
bench (50k calls, warm, single-thread, 80k data, incl HTTP localhost hop).

| variant | idle (KiB) | peak (KiB) | p50 (µs) | p95 (µs) | throughput (/s) | flags |
|---------|---:|---:|---:|---:|---:|------|
| D.defaults          | 237,504 | 289,168 | 488 | 768 | 1,889 | (JVM25 defaults) |
| D.small-heap        | 137,744 | 148,536 | 485 | 795 | 1,893 | `-Xmx64m -XX:+UseSerialGC` |
| D.small-all         | 134,936 | 143,580 | 484 | 808 | 1,873 | ...+ `-XX:MaxMetaspaceSize=64m -XX:ReservedCodeCacheSize=32m -Xss256k` |
| **D.small-all-C1only** | **97,324** | **98,384** | **549** | **853** | **1,674** | ...+ `-XX:TieredStopAtLevel=1` |

OPA server's RSS is roughly flat across these (~29 MiB idle, ~41 MiB peak).

**Call-outs:**

- `-Xmx64m -XX:+UseSerialGC` alone **halves** the JVM peak (289 MiB → 149 MiB)
  at essentially zero latency cost. That's the lowest-hanging fruit.
- Adding metaspace/code-cache/stack caps on top saves another ~3 MiB peak
  and still costs nothing in p50.
- `-XX:TieredStopAtLevel=1` (C1 compiler only — no C2) drops peak to
  **~98 MiB JVM + ~41 MiB OPA = ~138 MiB total** — **~2.7x A's 51 MiB.** The
  latency cost is +12% at p50 (549 µs vs 488 µs) and +11% at p95. Throughput
  drops 11%.
- Switching off C2 is the structural saving: C2's heavier JIT output and
  metadata dominate the "non-heap" portion that `-Xmx` cannot touch. The
  earlier -Xmx256m-doesn't-cap-B observation applies to D too, just at a
  smaller magnitude because D has no Endive.

Note: A is a single Go process
that embeds `github.com/open-policy-agent/opa/v1/rego` as a library. There is
no separate OPA for A; A's ~51 MiB is engine-included. So the correct
comparison for the follow-up is:

- **D.small-heap** (JVM + OPA) ≈ **190 MiB total** vs A's **51 MiB** — a
  per-pod cost of **~139 MiB**, with no latency penalty.
- **D.small-all-C1only** ≈ **139 MiB total** vs A's **51 MiB** — **~88 MiB**
  per pod, with +12% p50 and +11% p95.

Native image's role, framed against those numbers: for **D-tight**, the open
question was whether GraalVM native image can bring D's JVM RSS from ~98 MiB
closer to ~30-50 MiB (typical native-image footprint for a JDK HttpClient +
Jackson app), which would land D total at ~70-90 MiB — a narrower ~20-40 MiB
gap over A. §3.2 below measures it: native-image lands D total at
**~80-89 MiB** (median of 3 runs at `-Xmx32m` / `-Xmx64m`), inside the
projection, with p50 latency within 8% of the JVM.

Scale sweep (1m / 10m) and concurrent-workers runs: **TODO**.

### 3.2 D as GraalVM native image

The Java side of D (remote-OPA path) is a plain HttpClient + Jackson
client — no Endive, no wasm. A dedicated subproject,
`java-core/cli-native/`, drops the wasm engine entirely so the native
image has a minimal reachability surface.

**Distribution.** GraalVM CE 25.0.1, JDK 25 (`openjdk 25.0.1 2025-10-21`),
Substrate VM serial GC, macOS x64. GPLv2 with Classpath Exception —
same licence as OpenJDK itself; compiled application binaries are not
GPL-contaminated. Download: `graalvm-community-jdk-25.0.1_macos-x64_bin.tar.gz`
from the official `graalvm/graalvm-ce-builds` releases page, sha256
`a3d895b4cd1c783badbd277ec70409806bd4102fca0d2a60dbaeb0bab41aec30`. GraalVM
CE 25.0.1 is explicitly **the last CE release that supports macOS x86_64**
— later versions (25.0.4+) ship Apple Silicon only. Linux x64 CE
continues to ship.

**Build.** One subproject, no framework, no AOT scanner, no plugin. The
native-image invocation lives in `java-core/cli-native/build.gradle.kts`
as a custom `Exec` task against `installDist`'s lib directory.
Reachability metadata (443 lines of reflection + resources +
JNI/services entries) was captured once by running the JVM build under
`-agentlib:native-image-agent` against one full 12,770-fixture export
plus a 500-call bench, and is committed at
`java-core/cli-native/src/main/resources/META-INF/native-image/net.harborlight.spike/cli-native/reachability-metadata.json`.
Jackson 2.23's own native-image hints JAR covers most of its ser/de
paths; the agent fills in JDK HttpClient and macOS security-provider
reflection. Build time: **~1m 25s** cold on the i7-9750H.

**Correctness.** `cli-native export` evaluated all 12,770 fixtures
against a running `opa run --server`. The resulting
`decisions.D-native.jsonl` is byte-identical to `decisions.A.jsonl`
(same sha256: `5b479f5ecb66da7b85ec5b37a755aecb46835e37a17033e6e8eceb2adeb52d5d`).
**0 disagreements.**

**Bench** (50,000 warm calls after 2,000 warmup + 10s settle, single
thread, 80k data, fresh `opa run --server` per run, 3 runs per config,
median reported, HTTP localhost in the timer). TSV with every row at
`build/native-bench.tsv`.

| config | p50 µs | p95 µs | p99 µs | p999 µs | tput /s | boot ms | client peak MiB | OPA peak MiB | total peak MiB |
|--------|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **native.default** (no `-Xmx`) | 526 | 821 | 1,399 | 1,768 | 1,760 | 113 | 129 | 41 | **171** |
| **native.64m** (`-Xmx64m`) | 526 | 819 | 1,380 | 1,738 | 1,755 | 115 | 48 | 41 | **89** |
| **native.32m** (`-Xmx32m`) | 526 | 822 | 1,400 | 1,754 | 1,756 | 119 | 39 | 41 | **80** |
| **jvm.D.small-heap** (`-Xmx64m -XX:+UseSerialGC`, same GraalVM CE JDK) | 488 | 754 | 1,320 | 1,648 | 1,895 | 605 | 232 | 41 | **274** |
| **jvm.D.small-heap** + `-XX:-UseJVMCICompiler` (same JDK, libgraal off) | 487 | 806 | 1,323 | 1,629 | 1,891 | 577 | 154 | 41 | **195** |

Observations:

- **Native-image RSS lands exactly where the projection said it would.**
  Default-heap client peak is ~129 MiB; capping heap at 32 MiB brings
  client peak to **~39 MiB** (practically all of it in reserved binary
  image, code and the Substrate VM runtime — the 32 MiB Java heap is a
  rounding error at this scale). Adding OPA's ~41 MiB gives a total
  **~80 MiB per pod**. That is ~1.6× A's 51 MiB and ~1.7× tighter than
  D.small-all-C1only's 138 MiB in §3.1.
- **Latency is p50=526 µs regardless of heap cap** on native. The
  HotSpot-JVM version is ~8% faster at p50 (488 µs) — C2 at steady
  state still edges out Substrate's AOT-only code. The native p95/p99
  story tracks the JVM's within ~10%.
- **Startup collapses** from 605 ms (JVM, cold-class-init) to
  **113-119 ms** (native image). The 605 ms is not fair to the JVM in
  isolation — it covers cold `cli-native` class loading plus the first
  HTTP round-trip; a pre-warmed JVM pays closer to 300 ms. Native
  image is still ~5× faster to first decision.
- **GC pressure is invisible** at 32m. p50 is unchanged across 32m /
  64m / default. Substrate's serial GC collects the short-lived request
  objects well within the 32 MiB budget. Lower caps were not swept —
  32m already leaves client peak RSS dominated by the binary image, not
  the heap.
- **The right JVM reference is stock HotSpot, not the GraalVM CE JDK
  running libgraal by default.** §3.1's D.small-heap on stock OpenJDK 25
  (Homebrew HotSpot C2) peaked at 149 MiB client — 3.1× the native
  image's 48 MiB. The 232 MiB same-row figure above is on the GraalVM
  CE JDK with JVMCI/libgraal enabled by default, which adds ~74 MiB of
  non-heap RSS for the Graal compiler itself. Disabling it
  (`-XX:-UseJVMCICompiler`, row above) brings client peak to 154 MiB —
  essentially the stock-HotSpot number, with p50 unchanged at 487 µs.
  So the honest comparison is: **native vs HotSpot C2 ≈ 3× smaller
  client RSS** (48 MiB vs ~150 MiB), not 5×. **Startup to first
  decision** stays ~5× faster on native (113 ms vs 577-605 ms on either
  JVM configuration).

**Caveat (distribution).** These numbers use GraalVM CE 25.0.1 (open
source, GPLv2+CPE). Oracle GraalVM 25 may differ slightly — it adds G1
and further optimisations — so re-measure on the distribution you
deploy. Linux x64 CE continues to ship for JDK 25+; for macOS x64
stay on CE 25.0.1 or re-measure on aarch64 with Mandrel 25.0.5.1+.

**Caveat (fixture-in-memory).** `Bench.loadFixtures` reads all 12,770
input maps into an `ArrayList` at startup. That is ~20-25 MiB of parsed
Jackson state on both sides, equally. The native-vs-JVM idle gap
(~92 MiB vs ~184 MiB) is dominated by JVM runtime overhead the native
image does not carry: JIT code cache, metaspace, class metadata for
JDK and third-party jars Substrate elided during analysis.

**Verdict (native-image).** If memory is the constraint, native-image
is the right shape for the deployable Java core. At `-Xmx32m` it hits
**~80 MiB total per pod** (client + OPA), ~1.6× A's footprint and
~1.7× tighter than the best JVM tuning (§3.1). Startup is ~5× faster.
The cost is an 8% p50 latency delta vs the JVM and a GraalVM build
toolchain on the CI path. The `:cli-native` subproject intentionally
has no Spring or other AOT scanner — the sidecar story does not need
one.

## 4. Built-in coverage

Derived empirically from the compiled `policy.wasm` (`strings build/policy.wasm
| grep -iE '^(io\.jwt|crypto|time\.|regex|sprintf|object\.|base64|json\.|yaml\.)'`).

OPA's wasm compiler emits these as **imports** (host-provided):

- `crypto.hmac.sha256`
- `io.jwt.decode`
- `io.jwt.verify_hs256`
- `sprintf`
- `time.clock`
- `time.now_ns`
- `time.parse_rfc3339_ns`

All other operators the policy uses (`in`, set comprehension `{x | some y in ...}`,
set intersection `&`, `object.get`, `regex.match`, `base64.decode`, `sort`,
`count`, `is_number`, `is_string`) are compiled in natively (internal functions
like `opa_set_intersection`).

**opa-java-wasm 2.1.1 ships four default builtins** (`sprintf`, `json.is_valid`,
`yaml.{is_valid, marshal, unmarshal}`). For the other six the policy needs, we
wrote host builtins in `policy-engine-wasm/HostBuiltins.java` (~15 lines each
on average, Jackson `JsonNode → JsonNode` via the SDK's `OpaBuiltin.from()`
factory — the SDK handles wasm linear memory for us).

Known wasm gap (not in the policy): `io.jwt.verify_eddsa`. Confirmed
unsupported by OPA's own wasm test matrix (`ignore.yaml`: "No native EdDSA
support"). Workaround for consumers: do JWT verification in Java host code
before calling the policy; see §7.

Our host `sprintf` is a custom implementation. The SDK's default sprintf threw
`"Formatting error: d != java.lang.String"` on rule 5's
`sprintf("%s|%s|%s|%s|%d|%d", [...])` call because its `%d` verb can't format
Java `Long` arguments. Our replacement supports `%s / %d / %v` in a way that
matches OPA's own Go sprintf on the shapes a rego policy can hand to it: a
scalar string under `%v` is emitted bare (`sprintf("%v", "X")` → `X`, not
`"X"`), strings inside composites keep their quotes (`[a, "x", true]`), and
objects render with `"k": v` spacing. 13 fixture cases captured from `opa eval`
are driven by `HostBuiltinsSprintfTest` so this stays honest. The scalar
`%v`-unquoting was a latent bug — Harborlight only used `%v` on arrays and
never tripped it, but a policy that writes `sprintf("%v::%v", [a, b])` would
have gotten `"a"::"b"` instead of `a::b`.

## 5. Operations gap — what OPA server gives free

An OPA sidecar binary (the D path) ships this with no additional code:

| Capability | Status in D | Status in B (if we were to deploy B) |
|------------|-------------|----------------------------------------|
| `/v1/data/*`, `/v1/policies/*` HTTP APIs | shipped | would need HTTP controller (easy) |
| Bundle plugin (signed-bundle fetch, ETag, atomic swap) | shipped | **documented, ~2-3 dev weeks to match OPA's semantics** |
| Decision log plugin (console/HTTP/Kafka sinks) | shipped | documented only; port in decision-core goes to stdout jsonl |
| Status plugin | shipped | documented only |
| Discovery plugin (dynamic config) | shipped | out of scope for B |
| `/metrics` (Prometheus) + `/health` | shipped | documented only; easy via Micrometer |
| `/v1/compile` partial evaluation (query residualisation) | shipped | **out of scope for B.** Non-trivial Go win. |
| TLS/SNI/cert mgmt | shipped | trivial via JDK |

**D reuses all of this for free.** B would need to rebuild each one in Java —
the bundle plugin alone is weeks of work to match OPA's signature semantics.
If the deployed system ever needs `/v1/compile` for push-down (SQL/Elasticsearch
query residualisation), **B cannot stand in for OPA at all** without a
substantial new implementation.

## 6. Shape of the Java core (observed)

```
java-core/
├── decision-core/          plain Java, no framework
│   ports: PolicyEngine, AttributeSource, TokenVerifier, DecisionSink
│   records: Decision, CanonicalJson
├── policy-engine-wasm/     opa-java-wasm 2.1.1 + Endive 1.2.0
│   WasmPolicyEngine, HostBuiltins (six host-imports + sprintf override)
├── policy-engine-remote/   contestant D's PolicyEngine impl
│   RemotePolicyEngine (JDK HttpClient against /v1/data/...)
└── cli/                    export + bench (-Dengine=wasm|remote)
```

Service, sidecar, and in-process wrappers: **not yet built.** The disagreement
harness proof that one core evaluates identically from every wrapper is
pending; currently only the `cli` consumer runs the fixture suite. The ports
exist so the wrappers are plumbing, not redesign.

## 7. Verdict (preview — refine after the remaining matrix)

Both B.compile and D produce byte-identical decisions to A on the
fixture suite. The choice between them is not a correctness tradeoff any
more — it's a tradeoff between in-process latency and the operational
surface that `opa run --server` ships with.

**For a Java-only deployment with in-process authorization (B.compile):**
- **Correct.** 100% match to A on 12,770 fixtures. Build-skew is the one
  thing that can break this — the `build/policy.wasm.sha256` guard in
  `policy/build.sh` closes that loop (§1).
- **Fast.** ~4x faster than A at p50 (~53 µs vs 230 µs), ~4.2x throughput.
- **Heavy.** ~10x A's RSS (~492 MiB peak vs 50 MiB). `-Xmx` cannot cap it
  — the Endive wasm→JVM JIT lives in metaspace / code-cache / direct
  buffers outside the Java heap. This is a real deploy constraint: tight
  containers will not shrink B below ~400 MiB without GraalVM native image
  or a mode change.
- **No ops surface.** No bundle plugin, no decision logs, no partial
  evaluation, no `/metrics`, no discovery. Every one of those is a build
  item.

**For a two-process deployment (Java service + sidecar engine, D):**
- **Correct.** 100% match to A on 12,770 fixtures in both the original
  and fresh runs.
- **Reuses OPA's operations surface.** Bundle plugin (signed-bundle fetch,
  atomic swap, ETag), decision-log plugin (console/HTTP/Kafka sinks),
  status, discovery, `/metrics`, TLS. §5 enumerates. If you need
  `/v1/compile` for query push-down, D is the only path that has it
  without re-implementing OPA.
- **Costs** ~2x A at p50 (~487 µs, HTTP localhost round-trip), ~138–190 MiB
  per pod on top of A depending on JVM flags (§3.1). ~100 ms boot for
  the JVM side plus the OPA server's bundle load.

**If the comparison is "stay on Go sidecar entirely" vs "ship Java-core + OPA
sidecar":**
- Go wins on memory (50 MiB vs ~138–317 MiB) and raw latency (230 µs vs
  487 µs p50).
- D wins on **architectural locality** — business logic, input assembly,
  response shape, token verification and attribute enrichment all live in one
  Java codebase. The authorization *decision* is delegated to a mature engine
  via a stable HTTP contract. OPA's operational surface is preserved.
- Pick B.compile for pure in-process latency inside a Java service, with
  the memory footprint accepted. Pick D for the OPA operational surface.
  Both work from the same `decision-core` (plain Java with a
  `PolicyEngine` port) — which impl ships is a build config, not a
  redesign.

**Drift guard — regardless of outcome.** Run the fixture suite against every
live decision-maker as a CI step and on bundle updates. The spike's own
7.7% false alarm was itself a drift finding (stale compiled artifact vs
fresh library). The same check that caught that will catch real engine
drift the next time.

## 8. What is not done

Open items:

- 3-run median / spread for every bench row.
- Concurrent bench: A goroutines × NCPU vs B.compile under `OpaPolicyPool` ×
  NCPU vs D with concurrent HTTP clients. Needs the pool wiring in `cli` and
  a JDK HttpClient threadpool knob.
- Data-size sweep: 1m (1.7 MiB) and 10m (27 MiB) RSS and latency.
- Input-size sweep: 1 KiB vs 20 KiB input serialisation cost.
- Java 25 AOT cache run (`-XX:AOTCache`, JEP 483/515). Expected: cuts B's
  boot by hundreds of ms; latency likely unchanged.
- Bundle hot-swap experiment: `policy.wasm` reload + atomic instance swap in
  B; swap-time and memory-spike measurement.
- Decision log plugin: documented only, not built.
- Service / sidecar / in-process wrappers + disagreement run across every
  deployment (the structural check that matters most).
- Contestant C (B.compile as a GraalVM native image) — see §2.1 note on
  why Endive's runtime compiler blocks this today.
- OPA server boot-to-ready (bundle loaded) for D's total startup.
- Java 21 single run for the common-production-LTS comparison.

## 9. Reproducing

Prerequisites (any machine that satisfies these should work):

- **OPA v1.23.0+** on `PATH` (`brew install opa`, or download from
  <https://github.com/open-policy-agent/opa/releases>). `policy/build.sh`
  falls back to `$(command -v opa)` if `~/opt/opa` is not present.
- **Go 1.26+** (`brew install go`).
- **JDK 25** (`brew install openjdk`, or any 25-compatible JDK). Gradle is
  supplied via the wrapper in `java-core/`, so no separate Gradle install
  is needed.
- **Python 3** (preinstalled on macOS/Linux) — only used to re-generate
  fixtures if you want to change the seed; the 80k fixtures are committed.

```bash
# 1. Build policy wasm (fixtures/data.80k.json and inputs.jsonl are committed;
#    run the Python generators only if you want to re-seed).
./policy/build.sh

# 2. A — Go baseline
(cd go-baseline && go build -o bin/go-baseline .)
./go-baseline/bin/go-baseline export       # writes decisions.A.jsonl
./go-baseline/bin/go-baseline bench -calls 50000 -warmup 2000

# 3. B — Java + Endive
(cd java-core && ./gradlew :cli:build -q)
dist=$(pwd)/java-core/cli/build/install/java-cli
rm -rf "$dist" && tar -xf java-core/cli/build/distributions/java-cli.tar -C java-core/cli/build/install/
JAVA_OPTS="-Dpolicy.wasm=$(pwd)/build/policy.wasm -Ddata.json=$(pwd)/fixtures/data.80k.json -Dinputs=$(pwd)/fixtures/inputs.jsonl -Dout=$(pwd)/decisions.B.jsonl" \
  "$dist/bin/java-cli" export

# 4. D — Java + remote OPA (keep opa on PATH, or prefix with its full path)
opa run --server --addr=127.0.0.1:8181 policy/harborlight.rego fixtures/data.80k.json &
JAVA_OPTS="-Dengine=remote -Dinputs=$(pwd)/fixtures/inputs.jsonl -Dout=$(pwd)/decisions.D.jsonl -Dremote.base=http://127.0.0.1:8181" \
  "$dist/bin/java-cli" export
# Stop the server once the export completes: pkill -f "opa run --server"

# 5. Conformance check (A is the oracle)
diff decisions.A.jsonl decisions.D.jsonl | wc -l   # 0
diff decisions.A.jsonl decisions.B.jsonl | wc -l   # 0 (on a fresh wasm; see §1)

# 6. Latency bench — A and B
./go-baseline/bin/go-baseline bench -calls 50000 -warmup 2000
JAVA_OPTS="-Dcalls=50000 -Dwarmup=2000 -Dpolicy.wasm=$(pwd)/build/policy.wasm -Ddata.json=$(pwd)/fixtures/data.80k.json -Dinputs=$(pwd)/fixtures/inputs.jsonl" \
  "$dist/bin/java-bench"

# 7. D as GraalVM native image — build and bench
# Prereq: a GraalVM distribution with bin/native-image on $GRAALVM_HOME.
# This repo pins GraalVM CE 25.0.1, macOS x64, sha256
#   a3d895b4cd1c783badbd277ec70409806bd4102fca0d2a60dbaeb0bab41aec30
# downloaded from the official graalvm/graalvm-ce-builds releases page
# (GPLv2+CPE; last CE release that supports macOS x86_64; Linux x64 CE
# continues).
export GRAALVM_HOME=~/opt/graalvm-community-openjdk-25.0.1+8.1/Contents/Home  # adjust to your extract path
export JAVA_HOME=$GRAALVM_HOME
(cd java-core && ./gradlew :cli-native:installDist :cli-native:nativeCompile -q)
NATIVE=java-core/cli-native/build/native/nativeCompile/cli-native

# Correctness gate — write decisions.D-native.jsonl, diff against A.
opa run --server --addr=127.0.0.1:8181 policy/harborlight.rego fixtures/data.80k.json &
"$NATIVE" export               # writes decisions.D-native.jsonl
diff decisions.A.jsonl decisions.D-native.jsonl | wc -l   # 0
pkill -f "opa run --server"

# Bench: 3 runs per heap setting + JVM D.small-heap side-by-side (median of 3)
CALLS=50000 WARMUP=2000 SETTLE_MS=10000 RUNS=3 ./scripts/native-bench.sh
cat build/native-bench.tsv
```

**Build-skew guard.** `policy/build.sh` refuses to run if the latest
`.rego` input is newer than the resulting wasm in `build/`, and it
writes `build/policy.wasm.sha256` alongside every build. On a mismatch
rerun `./policy/build.sh` before `*/export`. This is what the §1
root-cause finding closes.

**Historical repro ladder.** `repro/set-intersection/` and the draft
upstream report in `ISSUE.md` are preserved under a withdrawn banner.
They investigate a phantom (the "step-6 aggregation divergence" was the
same stale-wasm symptom at the policy entrypoint) and stay in the tree
as a worked example of how far a wrong hypothesis can run before the
simpler explanation is ruled in.

### Behind a corporate mirror

The repo defaults to the public web — Maven Central for the Java
dependencies, `services.gradle.org` for the Gradle wrapper. Two
overrides make it reproducible on networks that cannot reach either:

- **Maven mirror** — pass `-PmavenRepoUrl=<url>` or set
  `MAVEN_REPO_URL=<url>` in the environment. The root `build.gradle.kts`
  picks it up for every subproject in place of `mavenCentral()`. No
  credentials are hardcoded; if the mirror requires auth, supply it
  through the usual Gradle properties (`-PrepoUser=…`, `-PrepoPass=…`)
  or `~/.gradle/gradle.properties`.
- **Local Gradle distribution** — the committed wrapper downloads
  Gradle from `services.gradle.org`. On a sealed network, install
  Gradle 9.1 from a local mirror and invoke it directly:
  `gradle -I /path/to/init.gradle --no-daemon :cli:build`. The init
  script typically wires the Maven mirror at the `settings`/`project`
  level so IDE builds pick it up too. No file in this repo needs to
  change for either path.

A reproduction on an Apple M3 Pro behind a private mirror is written up
at [`docs/REPRODUCED-m3pro.md`](REPRODUCED-m3pro.md): A/B/D decisions
all byte-identical to the reference, latency shape intact.

### A note on JVM RSS portability

The §3 / §3.1 RSS numbers were taken on one Intel i7-9750H. **JVM
memory footprint varies by machine**, in two ways that matter here:

- **Default heap scales with system RAM.** The JVM's default max heap
  is a fraction of physical memory, so B.compile and D with "JVM
  defaults" can grow significantly more RSS on a 36 GiB laptop than on
  a 16 GiB one. The M3 Pro reproduction saw D.default at ~491–534 MiB
  vs the reference's 270. Pin `-Xmx` to make the numbers comparable
  across machines.
- **Tuned flags narrow the gap but do not close it.** D.small-heap
  (`-Xmx64m -XX:+UseSerialGC`) and D.C1-only were +182 / +103 MiB over
  A on the M3 Pro vs +139 / +87 MiB on the i7-9750H. Direct buffers,
  code cache sizing defaults, and the native allocator behave slightly
  differently across OS/CPU/JDK builds, so some drift is expected.

**The native image (§3.2) is the configuration whose footprint is
least machine-dependent.** Substrate VM links what the reachability
analysis proved live into a fixed-size image, and `-Xmx` really does
cap the Java heap. Expect the client peak to track the binary image
size plus the heap cap plus a small runtime constant — reproducible
across machines within a few MiB.

---
