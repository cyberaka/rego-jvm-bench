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
| **B** Java + OPA wasm (compiled) | 92.3% original run / **100% fresh re-run** — see note | 53 / 118 / 146 µs | ~492 MiB; `-Xmx` can't cap it |
| **D** Java core + OPA server | **100%** | 487 / 797 / 1,299 µs | ~290 MiB default; **~190 MiB** with `-Xmx64m -XX:+UseSerialGC`; ~138 MiB C1-only (+12% p50) |

What this says:
1. **B's correctness result depends on when you ran it.** The original spike run recorded 987 mismatches, all on one Rego pattern (a top-level rule aggregating `contains … if` rules whose body uses set intersection); a from-scratch re-run of this repo produced B byte-identical to A on 12,770 fixtures. The investigation that narrowed the original divergence is preserved under [`repro/set-intersection/`](repro/set-intersection/) and in RESULTS §1. The bug surface has not been ruled out — only observed to not reproduce here today. The lesson for anyone deploying an OPA-equivalent engine is still the same: **run a conformance suite**, because "two engines of the same policy can still disagree" is now an observed event, not a hypothetical.
2. **D is the correct Java path today on ops grounds alone.** One Java decision core, real OPA, zero disagreements in both runs. It costs about +0.25 ms per decision and about +90 to +140 MiB per pod over A, and reuses OPA's mature bundle / decision-log / partial-eval surface for free (RESULTS §5).
3. **Run a conformance suite on every deployment,** on day one and continuously. The fixture set in this repo is a working example you can adapt.

Full numbers, timer boundaries, the JVM flag sweep, the built-in coverage and the operations gap are in [`docs/RESULTS.md`](docs/RESULTS.md).

## Not measured yet

D as a GraalVM native image, concurrency, 1 MB / 10 MB data, three-run medians, the Java 25 AOT cache, bundle hot-swap. See RESULTS §8.

## Caveats

- One laptop, single runs, one invented policy. Treat the numbers as shape, not a benchmark of record; re-run them on your own hardware and policy.
- B's original 7.7% divergence does not reproduce on a from-scratch re-run of this repo. The six-step narrowing ladder and the draft upstream report (`repro/set-intersection/ISSUE.md`) are preserved as the investigation record; neither has been filed upstream. If you can reproduce the divergence from this commit, please open an issue.
- No `gradlew` is required; the Gradle wrapper is checked in at `java-core/gradlew`.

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

Toolchain: OPA v1.23.0+ on `PATH`, Go 1.26+, JDK 25. Gradle 9.1 is supplied via the wrapper in `java-core/`. Full steps are in [`docs/RESULTS.md` §9](docs/RESULTS.md#9-reproducing).

All data, users and tenants are invented ("Harborlight", a made-up conference platform). The JWTs in the fixtures are signed with a dummy test key.

## License

Apache-2.0
