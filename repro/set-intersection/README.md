# Set-intersection divergence — root cause ladder

Each step reduces the surface area to find where the divergence first appears.
Only step 6 failed in the original spike run. See `ISSUE.md` for a draft
upstream bug report.

**On this commit, step 6 no longer reproduces.** A from-scratch run of the
ladder against a freshly built `policy.wasm` and an r8-matching input returns
`allow:true, allowed_rules:["r8_press_permissions"]` under both Endive modes,
matching OPA's reference. The ladder is kept as the investigation record;
if the divergence resurfaces, this is where to re-anchor the narrowing.
See `../../docs/RESULTS.md` §1 and §9 for the full note.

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
