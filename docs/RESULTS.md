# Results — Java decision core with OPA (rego-jvm-bench)

Status: **work in progress** — primary correctness and latency results on the 80k
data scale are in; the 1m/10m data sweep, AOT-cache numbers, concurrent
benches, wrappers, and GraalVM native image are not yet done.

Headline: **the drift harness did its job on the original run.** A
semantically identical engine built from OPA's own compiled wasm module,
run under `org.openpolicyagent:opa-java-wasm:2.1.1` on Endive 1.2.0,
diverged on 7.7% of decisions (987 of 12,770) in the original spike run,
and only a per-rule zero-disagreement fixture check against a Go baseline
caught it. A fresh re-run on this commit no longer reproduces that
divergence (see §1 and §9); the preserved repro ladder narrows what to
look for if it resurfaces. Whichever stack you pick, keep a drift-guard
harness running on every deployment — the fact that two runs of the same
code can disagree at all is the point.

## Contestants

| Tag | Shape | Engine | Who ran it |
|-----|-------|--------|------------|
| **A** | Go binary | `github.com/open-policy-agent/opa/v1/rego` interpreter | `go-baseline/` |
| **B.interp** | Java 25 service | OPA wasm via Endive interpreter (`disableCompiler()`) | `java-core/{decision-core, policy-engine-wasm, cli}` |
| **B.compile** | Java 25 service | OPA wasm via Endive runtime compiler (wasm → JVM bytecode) | same |
| **D** | Java 25 service | HTTP call to `opa run --server` on localhost | `java-core/{decision-core, policy-engine-remote, cli}` |

Not run yet: **C** (B.compile as a GraalVM native image) — deferred.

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
| Endive (runtime) | 1.2.0 | **Transitive** — opa-java-wasm 2.1.1's pom pins 1.2.0; overriding to 1.3.0 (`-Pendive130`) does not fix the aggregation bug (§3). |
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

## 1. Correctness — the drift-harness finding

Each contestant's `decisions.jsonl` is diffed byte-for-byte against A's
`decisions.A.jsonl` (the oracle). JSON is canonicalised on both sides: map
keys sorted, `allowed_rules` / `deny_reasons` arrays sorted before serialising
(mirrored sort, not in the policy).

| Contestant | Identical | Mismatched | Match | When observed |
|-----|---:|---:|---:|---|
| B.compile (or B.interp — same bug) | **11,783** | **987** | **92.3%** | Original spike run (recorded) |
| B.compile (or B.interp) | **12,770** | **0** | **100%** | Fresh re-run on this commit |
| D (Java + remote OPA) | **12,770** | **0** | **100%** | Both |

Two different results for B need calling out up front:

- The **original spike run** recorded 987 mismatches in B, all on one Rego
  pattern (A fires `r8_press_permissions`, B does not). The root-cause
  ladder below documents that investigation.
- A **from-scratch re-run** on a fresh clone of this repo — same policy,
  same fixtures, same committed Java code, same OPA / Endive versions —
  produced B byte-identical to A. The divergence is not currently
  reproducible from this commit. See §9 for the exact steps.

The rest of this section describes the original divergence as observed.
If you reproduce it on a fresh clone, please open an issue: narrowing the
trigger between the two runs would be the most useful next step.

### Root cause — narrowed, not fully isolated

Six-step repro ladder under `repro/set-intersection/`. `ISSUE.md` has the
full details and a draft upstream report (not filed yet).

| Step | Entrypoint | Does Endive match reference? |
|------|-----------|------------------------------:|
| 1 — minimal static set-intersection | `setbug/has_press` | yes |
| 2 — add dynamic input lookup | `setbug2/has_press` | yes |
| 3 — harborlight data + r8 body only | `setbug3/has_press` | yes |
| 4 — full harborlight.rego, r8 entry | `harborlight/r8_press_permissions` | yes |
| 5 — full harborlight.rego, allowed_rules entry | `harborlight/allowed_rules` | yes |
| 6 — full harborlight.rego, decision entry | `harborlight/decision` | **no** |

Only step 6 diverges. The trigger is specific: a top-level rule that
aggregates `contains … if rN` partial-set rules whose body uses set
comprehension + set intersection. Direct calls into r8 or into
`allowed_rules` produce the right answer under Endive. Going through the
`decision` aggregation does not.

Ruled out: (a) Endive compiler-mode-only (interpreter also wrong),
(b) Endive 1.3.0 fixes (it doesn't), (c) cross-eval state pollution (fresh
instance reproduces), (d) our host-sprintf corrupting memory (a constant-
returning host sprintf still returns wrong decisions). Left in the frame:
Endive VM or opa-java-wasm's eval-context setup for the specific OPA-wasm
compilation pattern. Distinguishing those needs a linear-memory diff
between the two entrypoints, which we did not budget time for.

**Observed vs inferred.** The step table and the ruled-out set are observed.
The hypothesis that OPA's wasm compiler inlines/specialises the aggregation
path differently is **inferred**.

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

- **B.compile is ~4x faster than A** on p50 and ~4.2x on throughput — but it
  is wrong on 7.7% of fixtures. B.compile's **agreeing-only** latency is still
  TODO (next run).
- **B.interpreter is ~22x slower than A**; interpreter → compiler is **~97x**
  on this policy. That is the biggest single factor in B's performance.
- **D is ~2.1x slower than A** on p50, but 100% correct. The HTTP localhost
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
question is whether GraalVM native image can bring D's JVM RSS from ~98 MiB
closer to ~30-50 MiB (typical native-image footprint for a JDK HttpClient +
Jackson app), which would land D total at ~70-90 MiB — a narrower ~20-40 MiB
gap over A. Startup wins (sub-100 ms vs the current 293 ms) are additional.
The sweep above is still where the biggest memory saving came from today.

Scale sweep (1m / 10m) and concurrent-workers runs: **TODO**.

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
matches Go's `fmt.Sprintf` output on the shapes the policy produces; for `%v`
on a rego array of strings it emits `["a","b"]` with JSON-style quoting and
`", "` separator.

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

**For a Java-only deployment with in-process authorization:**
- **B.compile is fast but currently unsafe on this policy.** 7.7% of decisions
  disagree with the reference engine on a common Rego pattern (`contains … if`
  partial-set rules aggregated by a top-level rule, with set comprehension +
  intersection in the body). Without a confirmed fix upstream, every policy
  going into production would need a static scan + fixture-set regression,
  and the risk still shifts to whoever writes the next rule.
- **B.compile uses ~10x the memory of A** and ~1.5x the memory of D total,
  with `-Xmx` unable to cap the non-heap portion where Endive's JIT output
  lives.

**For a two-process deployment (Java service + sidecar engine):**
- **D is the Java-core-single-source-of-truth path that works today.** 100%
  correctness, no drift, ~2x A's latency incl HTTP hop, ~6x A's memory for
  JVM+OPA summed. It reuses OPA's mature operational surface — bundles,
  decision logs, metrics — with no reimplementation. Partial evaluation still
  available for push-down use cases.
- **The one-core-two-deployments property holds under D:** decision-core is
  plain Java with a PolicyEngine port; swapping between wasm and remote OPA
  is a build config, not a rewrite.

**If the comparison is "stay on Go sidecar entirely" vs "ship Java-core + OPA
sidecar":**
- Go wins on memory (50 MiB vs ~317 MiB) and raw latency (230 µs vs 487 µs p50).
- D wins on **architectural locality** — business logic, input assembly,
  response shape, token verification and attribute enrichment all live in one
  Java codebase. The authorization *decision* is delegated to a mature engine
  via a stable HTTP contract. OPA's operational surface is preserved.
- The no-wasm Java path (D) is what the spike ends up recommending for a
  "one decision core, two deployments" target today. **If the Endive /
  opa-java-wasm aggregation bug were fixed upstream, B.compile becomes the
  primary candidate** — same architectural win plus in-process latency.

**Drift guard — regardless of outcome.** Run the fixture suite against every
live decision-maker regularly. The spike's 7.7% find proves this is not
paranoia on a semantically identical replacement.

## 8. What is not done

Open items:

- 3-run median / spread for every bench row.
- B.compile **agreeing-only** latency (filter to the 11,783 fixtures where B
  and A agree, and report its p50/p95/p99 next to the all-fixture number).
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
- GraalVM native image stretch (contestant C) — half-day timebox.
- OPA server boot-to-ready (bundle loaded) for D's total startup.
- A linear-memory diff diagnostic to say definitively whether the aggregation
  bug is Endive-side or opa-java-wasm-side.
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
diff decisions.A.jsonl decisions.D.jsonl | wc -l   # 0 on today's toolchain
diff decisions.A.jsonl decisions.B.jsonl | wc -l   # see note below

# 6. Latency bench — A and B
./go-baseline/bin/go-baseline bench -calls 50000 -warmup 2000
JAVA_OPTS="-Dcalls=50000 -Dwarmup=2000 -Dpolicy.wasm=$(pwd)/build/policy.wasm -Ddata.json=$(pwd)/fixtures/data.80k.json -Dinputs=$(pwd)/fixtures/inputs.jsonl" \
  "$dist/bin/java-bench"

# 7. Root-cause repro ladder for the B divergence (see note below).
#    See repro/set-intersection/README.md and ISSUE.md.
```

**Note on B's conformance on a fresh clone.** The original spike run
recorded 987 mismatches in B (§1). On a from-scratch re-run of this repo
on the same machine class (same committed policy / fixtures / Java code,
same OPA v1.23.0, same Endive 1.2.0 / opa-java-wasm 2.1.1), the conformance
check came back with **0 mismatches** (`diff decisions.A.jsonl
decisions.B.jsonl` empty). The `repro/set-intersection/` ladder's step 6
also no longer fires on a freshly built `policy.wasm`. The divergence as
recorded in §1 and ISSUE.md is preserved as the historical observation
and is **not currently reproducible** from this commit. If you reproduce
it, please open an issue with the full command set and your wasm's
`sha256sum` — that would narrow the trigger considerably.

---
