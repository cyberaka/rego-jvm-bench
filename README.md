# rego-jvm-bench

Provenance: a personal project built on invented data (the Harborlight demo policy); no employer code, schemas or data.

**Can one Java decision core use real OPA, so the same authorization code runs centrally and as a sidecar, without a second implementation in Go?**

This repo measures three ways to run the same Rego policy and checks every decision against OPA's Go engine as the reference.

| | Option | Engine |
|---|---|---|
| **A** | Go service, OPA as a library (`opa/v1/rego`) | OPA (Go), the reference |
| **B** | Java service, OPA policy compiled to WebAssembly (`opa build -t wasm`), run in the JVM by [Endive](https://github.com/bytecodealliance/endive) via `org.openpolicyagent:opa-java-wasm` | OPA's compiler, executed as wasm in the JVM |
| **D** | Java decision core calling a stock `opa run --server` on localhost | OPA (Go), out of process |
| **D.native** | D, built as a GraalVM native image (framework-free; no wasm engine linked) | same OPA server, Java side AOT-compiled |

## Results so far

Invented policy (10 rules, one built-in family each), 80 KB data, 12,770 fixtures, single thread, one Intel i7-9750H laptop, single runs.

| | Same decision as A | p50 / p95 / p99 | Peak memory (RSS) |
|---|---|---|---|
| **A** Go + OPA library | reference | 230 / 345 / 862 µs | ~51 MiB |
| **B** Java + OPA wasm (compiled) | **100%** (fresh build) | 53 / 119 / 174 µs | ~444 MiB; `-Xmx` can't cap it |
| **D** Java core + OPA server | **100%** | 487 / 797 / 1,299 µs | ~320 MiB default (JVM ~280 + OPA ~40); **~185–190 MiB** with `-Xmx64m -XX:+UseSerialGC`; ~138–140 MiB C1-only (+12% p50) |
| **D.native** Java core (native image) + OPA server | **100%** | 526 / 821 / 1,399 µs (median of 3) | ~171 MiB default; **~89 MiB** with `-Xmx64m`; **~80 MiB** with `-Xmx32m` (~113 ms boot; GraalVM CE 25.0.1) |

What this says:
1. **Both JVM paths are correct.** The spike originally reported 987 r8-pattern mismatches in B and drafted an upstream bug report against Endive / opa-java-wasm. Root cause was mundane: `build/policy.wasm` was compiled from the pre-fix rule-8 rego and never rebuilt, while A was reading the fixed `.rego` source through its Go library. Rebuilding the wasm closes the gap byte-for-byte. The draft upstream report ([`repro/set-intersection/ISSUE.md`](repro/set-intersection/ISSUE.md)) is **withdrawn** — not an engine bug — and stays in the tree as the investigation record. See [RESULTS §1](docs/RESULTS.md#1-correctness--the-drift-harness-finding-stale-build-artifact).
2. **The drift harness earned its keep against build skew.** Nothing in the host code, SDK, or wasm runtime was wrong; the artifact on disk was stale. `policy/build.sh` now writes `build/policy.wasm.sha256` on every build and refuses to run if any `.rego` is newer than the wasm. Run a conformance suite on every deployment anyway — the lesson generalises.
3. **B.compile vs D is a latency-vs-ops choice, not correctness.** B is ~4x faster at p50 but has no OPA operational surface (no bundles, no decision logs, no partial evaluation) and ~10x A's RSS that `-Xmx` cannot cap. D is ~2x A at p50, uses ~138–190 MiB per pod in total (about +87 to +139 MiB over A), and reuses OPA's whole ops surface for free. See [RESULTS §5](docs/RESULTS.md#5-operations-gap--what-opa-server-gives-free) and [§7](docs/RESULTS.md#7-verdict-preview--refine-after-the-remaining-matrix).
4. **Native image closes the memory gap for D.** D built as a GraalVM native image (framework-free, no wasm engine) lands at **~80 MiB per pod** at `-Xmx32m` (~1.6x A), ~5x faster to first decision than the JVM, with p50 ~8% slower than the HotSpot JVM. No Spring AOT, no scanner — the sidecar story doesn't need one. See [RESULTS §3.2](docs/RESULTS.md#32-d-as-graalvm-native-image).

Full numbers, timer boundaries, the JVM flag sweep, the built-in coverage and the operations gap are in [`docs/RESULTS.md`](docs/RESULTS.md).

## Not measured yet

Concurrency, 1 MB / 10 MB data, three-run medians for A/B/D (D.native is median of 3), the Java 25 AOT cache, bundle hot-swap. See RESULTS §8.

## Caveats

- One laptop, single runs, one invented policy. Treat the numbers as shape, not a benchmark of record; re-run them on your own hardware and policy.
- B's original 7.7% divergence was traced to a stale `build/policy.wasm`, not an engine bug. The six-step repro ladder and draft upstream report under `repro/set-intersection/` are **withdrawn**; they stay in the tree as the paper trail.
- **JVM RSS varies by machine and RAM.** The JVM's default max heap scales with physical memory, so B.compile and D under "JVM defaults" can grow noticeably more RSS on a larger-RAM host. An Apple M3 Pro reproduction (36 GiB) measured D.default at ~491–534 MiB vs this laptop's 270. Pin `-Xmx` to make the numbers comparable. The native image (`D.native`) is the configuration whose footprint is least machine-dependent — the binary image is fixed and `-Xmx` really does cap the heap. See [`docs/REPRODUCED-m3pro.md`](docs/REPRODUCED-m3pro.md) and [RESULTS §9 "A note on JVM RSS portability"](docs/RESULTS.md#a-note-on-jvm-rss-portability).
- No `gradlew` is required; the Gradle wrapper is checked in at `java-core/gradlew`. For a sealed network, `-PmavenRepoUrl=<url>` (or `MAVEN_REPO_URL=`) overrides Maven Central; see RESULTS §9 "Behind a corporate mirror".

## Layout

```
policy/        harborlight.rego (invented conference-SaaS policy) + wasm build
fixtures/      seeded generators, 80 KB data, 12,770 inputs
go-baseline/   A: Go + OPA library; exports reference decisions, benches
java-core/     decision-core (ports: PolicyEngine, AttributeSource, TokenVerifier, DecisionSink)
               policy-engine-wasm (B), policy-engine-remote (D),
               cli (B/D export + bench), cli-native (D.native, no wasm)
repro/         root-cause ladder for the B divergence
scripts/       determinism guard, RSS sampler, native-image bench harness
```

## Reproduce

Toolchain: OPA v1.23.0+ on `PATH`, Go 1.26+, JDK 25. Gradle 9.1 is supplied via the wrapper in `java-core/`. Native-image build also needs GraalVM CE 25.0.1 (open source, GPLv2+CPE; macOS x64 users: CE 25.0.1 is the last build for this arch). Full steps are in [`docs/RESULTS.md` §9](docs/RESULTS.md#9-reproducing).

All data, users and tenants are invented ("Harborlight", a made-up conference platform). The JWTs in the fixtures are signed with a dummy test key.

## License

Apache-2.0
