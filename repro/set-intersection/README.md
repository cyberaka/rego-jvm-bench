# Set-intersection divergence — root cause ladder (WITHDRAWN)

> **Withdrawn.** The divergence this ladder was narrowing turned out to
> be a stale `build/policy.wasm` on the spike machine, not an Endive /
> opa-java-wasm bug. Rebuilding the wasm from the current rego and
> re-running B closes the gap byte-for-byte on all 12,770 fixtures. See
> `../../docs/RESULTS.md` §1 for the full root cause, and `ISSUE.md`
> for the withdrawal banner on the draft upstream report.
>
> The ladder is preserved below as the paper trail. Everything it
> narrowed toward (step-6-only failure, ruled out codegen / state /
> host-sprintf, Endive 1.3.0 reproduction) was consistent with the
> stale-wasm symptom, since step 6 used the stale `build/policy.wasm`
> while steps 1–5 each compiled their own fresh wasm per entrypoint.

Each step reduces the surface area to find where the divergence first appears.
Only step 6 failed in the original spike run.

## Files

| File | Entrypoint | Does Endive match reference? |
|------|-----------|------------------------------:|
| `policy.rego` (step 1) | `setbug/has_press` | yes |
| `policy-dynamic.rego` (step 2) | `setbug2/has_press` | yes |
| `policy-harbordata.rego` (step 3) | `setbug3/has_press` | yes |
| `../../policy/harborlight.rego` + step-4 entrypoint | `harborlight/r8_press_permissions` | yes |
| `../../policy/harborlight.rego` + step-5 entrypoint | `harborlight/allowed_rules` | yes |
| `../../policy/harborlight.rego` + step-6 entrypoint | `harborlight/decision` | **NO** |

## Running

See `ISSUE.md` for the full command set.

The driver lives at `java-core/cli/src/main/java/net/harborlight/spike/cli/ReproSetIntersection.java`
and exposes three system properties: `-Dwasm`, `-Ddata`, `-Dinput`. Both
Endive execution modes are exercised per invocation.

To test with Endive 1.3.0 instead of the transitive 1.2.0, rebuild the CLI
with `-Pendive130`:

```bash
cd java-core && gradle :cli:build -Pendive130
```

The divergence reproduces on both 1.2.0 and 1.3.0.
