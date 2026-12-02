# Set-intersection divergence — root cause ladder

Each step reduces the surface area to find where the divergence first appears.
Only step 6 fails. See `ISSUE.md` for a draft upstream bug report.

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
