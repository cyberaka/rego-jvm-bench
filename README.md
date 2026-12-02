# rego-jvm-bench

**Can one Java decision core use real OPA, so the same authorization code runs centrally and as a sidecar, without a second implementation in Go?**

This repo measures three ways to run the same Rego policy and checks every decision against OPA's Go engine as the reference.

| | Option | Engine |
|---|---|---|
| **A** | Go service, OPA as a library (`opa/v1/rego`) | OPA (Go), the reference |
| **B** | Java service, OPA policy compiled to WebAssembly (`opa build -t wasm`), run in the JVM by [Endive](https://github.com/bytecodealliance/endive) via `org.openpolicyagent:opa-java-wasm` | OPA's compiler, executed as wasm in the JVM |
| **D** | Java decision core calling a stock `opa run --server` on localhost | OPA (Go), out of process |

## Results so far

Invented policy (10 rules, one built-in family each), 80 KB data, 12,770 fixtures, single thread, one Intel i7-9750H laptop, single runs.

| | Same decision as A | p50 / p95 / p99 | Peak memory (RSS) |
|---|---|---|---|
| **A** Go + OPA library | reference | 230 / 345 / 862 µs | ~51 MiB |
| **B** Java + OPA wasm (compiled) | **92.3%** (987 wrong) | 53 / 118 / 146 µs | ~492 MiB; `-Xmx` can't cap it |
| **D** Java core + OPA server | **100%** | 487 / 797 / 1,299 µs | ~290 MiB default; **~190 MiB** with `-Xmx64m -XX:+UseSerialGC`; ~138 MiB C1-only (+12% p50) |

What this says:
1. **Two engines that should agree, don't.** B runs OPA's own compiled policy and still disagrees on 7.7% of decisions, all on one Rego pattern (a top-level rule aggregating `contains … if` rules whose body uses set intersection). Only a per-rule, zero-disagreement fixture check caught it. Minimal repro: [`repro/set-intersection/`](repro/set-intersection/).
2. **D is the correct Java path today.** One Java decision core, real OPA, zero disagreements. It costs about +0.25 ms per decision and about +90 to +140 MiB per pod over A.
3. **Whatever you choose, run a conformance suite** (the same fixtures, zero disagreement) against every implementation that makes decisions.

Full numbers, timer boundaries, the JVM flag sweep, the built-in coverage and the operations gap are in [`docs/RESULTS.md`](docs/RESULTS.md).

## Not measured yet

D as a GraalVM native image, concurrency, 1 MB / 10 MB data, three-run medians, the Java 25 AOT cache, bundle hot-swap. See RESULTS §8.

## Caveats

- One laptop, single runs, one invented policy. Treat the numbers as shape, not a benchmark of record; re-run them on your own hardware and policy.
- B's divergence is narrowed to a six-step ladder but not attributed to Endive or opa-java-wasm yet. An upstream report is drafted in `repro/set-intersection/ISSUE.md`.

## Layout

```
policy/        harborlight.rego (invented conference-SaaS policy) + wasm build
fixtures/      seeded generators, 80 KB data, 12,770 inputs
go-baseline/   A: Go + OPA library; exports reference decisions, benches
java-core/     decision-core (ports: PolicyEngine, AttributeSource, TokenVerifier, DecisionSink)
               policy-engine-wasm (B), policy-engine-remote (D), cli (export + bench)
repro/         root-cause ladder for the B divergence
scripts/       determinism guard, RSS sampler
```

## Reproduce

Toolchain: OPA v1.23.0, Go 1.26+, JDK 25, Gradle 9.1. Steps are in [`docs/RESULTS.md` §9](docs/RESULTS.md#9-reproducing).

All data, users and tenants are invented ("Harborlight", a made-up conference platform). The JWTs in the fixtures are signed with a dummy test key.

## License

Apache-2.0
