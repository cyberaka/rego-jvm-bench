# Draft issue: Endive / opa-java-wasm diverges from OPA reference wasm on aggregated-rule entrypoint

> **WITHDRAWN — NOT AN UPSTREAM BUG.** The 987-mismatch finding this draft
> report was going to raise against Endive / opa-java-wasm was traced to
> a stale `build/policy.wasm` on the spike machine: B was evaluating a
> wasm compiled from the pre-fix rule-8 rego (commit `120bb23`, old r8
> body: `allowed := session.allowed_personas & {"press"}`, `array & set`
> on raw JSON arrays), while A was evaluating the fixed rego source
> (commit `ec5d303` onwards, r8 rewritten to use set comprehension on
> both sides). A reads `.rego` directly through `rego.PreparedEvalQuery`
> and recompiles per process, so it is always fresh; B loads the
> pre-compiled artifact once, so stale artifacts persist.
>
> Rebuilding the wasm from the current rego and re-running B produces B
> ≡ A on all 12,770 fixtures. The step-6 "aggregation divergence" in
> the ladder was the same symptom at the `harborlight/decision`
> entrypoint, which also depends on the stale r8 body through
> `allowed_rules`.
>
> This draft is retained as the paper trail for the wrong hypothesis.
> See `../../docs/RESULTS.md` §1 for the final root cause, and
> `policy/build.sh` for the staleness guard that would have caught
> this at build time. **Nothing below here was ever filed.** All the
> hypotheses listed (Endive codegen variance, opa-java-wasm eval
> context, memory-dump test needed) are superseded.

---

## Title

opa-java-wasm 2.1.1 + Endive 1.3.0 diverges from the reference OPA wasm runtime
when a top-level rule aggregates `contains … if …` partial-set rules whose body
uses set intersection

## Versions

- `org.openpolicyagent:opa-java-wasm:2.1.1`
- `run.endive:runtime:1.2.0` (transitive pin by opa-java-wasm 2.1.1)
  Also reproduces with `run.endive:runtime:1.3.0` (override).
- OPA `opa build -t wasm`: v1.23.0 (2026-11-26)
- Java 25 (OpenJDK Homebrew), macOS 26.7.3, Intel x86_64

## Summary

A compiled OPA policy.wasm, invoked through opa-java-wasm's `OpaPolicy.evaluate()`,
returns a different decision from the one OPA's own reference wasm runtime
(`opa eval -t wasm`) and the rego interpreter (`opa eval`) return — on the same
module, with the same data and the same input.

Divergence appears only when the wasm's entrypoint is a rule that aggregates
other rules through `allowed_rules contains X if rN`. Called directly, every
individual rule and the `allowed_rules` aggregate both return correctly under
Endive.

## Repro

Minimal is in `repro/set-intersection/`. Isolated step-by-step:

| Step | Entrypoint | Expected | OPA interp | OPA -t wasm | opa-java-wasm (Endive 1.2.0, default) | opa-java-wasm (Endive 1.2.0, interpreter) | opa-java-wasm (Endive 1.3.0) |
|------|------------|----------|-----------:|------------:|--------------------------------------:|------------------------------------------:|-----------------------------:|
| 1 — minimal: static set-intersection | `setbug/has_press` | true | true | true | true | true | n/a |
| 2 — dynamic input lookup | `setbug2/has_press` | true | true | true | true | true | n/a |
| 3 — harborlight data + r8 body only | `setbug3/has_press` | true | true | true | true | true | n/a |
| 4 — full harborlight policy, r8 entry | `harborlight/r8_press_permissions` | true | true | true | **true** | true | n/a |
| 5 — full harborlight policy, allowed_rules entry | `harborlight/allowed_rules` | `["r8_press_permissions"]` | ok | ok | **`["r8_press_permissions"]`** | ok | n/a |
| 6 — full harborlight policy, decision entry | `harborlight/decision` | allow=true, `allowed_rules:["r8_press_permissions"]` | ok | ok | **allow=false, `allowed_rules:[]`** | same (broken) | same (broken) |

Only step 6 diverges.

The rule patterns involved:

```rego
# Aggregator (partial set over all r* rules)
allowed_rules contains "r8_press_permissions" if r8_press_permissions
# ...r1..r10 analogous

# The rule whose body uses set comprehension + set intersection.
r8_press_permissions if {
    input.action in {"read", "view_pii"}
    input.resource.type == "session"
    session := data.harborlight.sessions[input.resource.id]
    user_set := {p | some p in data.harborlight.users[input.user_id].personas}
    sess_set := {p | some p in session.allowed_personas}
    overlap := user_set & sess_set
    "press" in overlap
}

# Top-level decision reads the aggregate.
default decision := { "allow": false, "allowed_rules": [], ... }
decision := out if {
    fired := allowed_rules
    count(fired) > 0
    out := { "allow": true, "allowed_rules": fired, ... }
}
```

Scale of the drift in the full spike's fixture suite: **987 of 12,770 fixtures
(7.7%) disagree**; all 987 are the same pattern (A fires r8, B does not). Other
nine rules are byte-identical across engines.

## Running the repro

From the repo root:

```bash
# Build the four wasm variants (one per step).
~/opt/opa build -t wasm -e setbug/has_press       repro/set-intersection/policy.rego          -o repro/set-intersection/build/repro.tar.gz
~/opt/opa build -t wasm -e setbug2/has_press      repro/set-intersection/policy-dynamic.rego  -o repro/set-intersection/build/repro-dynamic.tar.gz
~/opt/opa build -t wasm -e setbug3/has_press      repro/set-intersection/policy-harbordata.rego -o repro/set-intersection/build/repro-hd.tar.gz
~/opt/opa build -t wasm -e harborlight/decision                   policy/harborlight.rego -o build/policy.tar.gz
~/opt/opa build -t wasm -e harborlight/r8_press_permissions       policy/harborlight.rego -o repro/set-intersection/build/repro-r8only.tar.gz
~/opt/opa build -t wasm -e harborlight/allowed_rules              policy/harborlight.rego -o repro/set-intersection/build/repro-allowed.tar.gz

# Extract policy.wasm out of each tarball and point the Java driver at it.
# See the step table above for expected-vs-observed per entrypoint.
```

## Hypotheses (not yet confirmed)

- OPA's wasm compiler inlines or specialises the body of `r8_press_permissions`
  into the `decision`→`allowed_rules`→`r8_press_permissions` path, and Endive's
  bytecode for the inlined form reads `data.users[..].personas` or
  `session.allowed_personas` in a way that produces an empty source set for the
  comprehension.
- opa-java-wasm 2.1.1's data loading (`policy.data(stringifiedJson)`) might
  serialise nested arrays in a shape the aggregator path reads differently
  from the direct-rule path. Not verified by a memory dump.

A side-by-side memory dump of `data.harborlight.users["u-0034"].personas` just
before `opa_eval` is called under each entrypoint would isolate it: if the
bytes differ, it's the SDK's data write; if identical, it's Endive's bytecode
generation.

## Ruled out by extra tests

- **Not Endive compiler-mode-only.** `.disableCompiler()` (interpreter) also
  produces the wrong result, byte-identical to compiler mode. Rules out
  codegen variance between Endive's two execution paths.
- **Not Endive 1.3.0 fixed upstream.** Overriding the transitive 1.2.0 to
  1.3.0 (`-Pendive130`) still reproduces, same shape.
- **Not cross-eval state pollution.** Repros on a completely fresh `OpaPolicy`
  with no prior `.evaluate()`. A primer eval (an r1 fixture that fires rule 1)
  succeeds correctly; the subsequent r8 fixture still returns the wrong
  answer, same as the fresh-only run. So the eval loop isn't carrying stale
  state across calls.
- **Not host-builtin registration.** The host builtins (sprintf, time.*,
  crypto.*, io.jwt.*) are registered before every `OpaPolicy.build()`, so a
  fresh instance has them available; the policy audit_line via sprintf works
  in both the primer and in the main spike's 11,783 agreeing fixtures.
- **Not host-sprintf memory corruption.** Replaced the host sprintf with a
  constant-returning variant (`HostBuiltinsMinSprintf`) that can't possibly
  clobber linear memory, and `harborlight/decision` still returns
  `allow: false, allowed_rules: []`. Rules out the "our host built-in
  corrupts memory" hypothesis. This moves the finding back toward "Endive
  or opa-java-wasm eval context setup for the specific OPA-compiled
  aggregation pattern", not something in our host code.

## Workaround for consumers

Rewrite the rule body to use `in` membership directly rather than set
comprehension + intersection. Semantically equivalent:

```rego
r8_press_permissions if {
    input.action in {"read", "view_pii"}
    input.resource.type == "session"
    "press" in data.harborlight.users[input.user_id].personas
    "press" in data.harborlight.sessions[input.resource.id].allowed_personas
}
```

Returns byte-identical decisions across all engines on the spike's fixture suite.
