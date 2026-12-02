package net.harborlight.spike.core;

import java.util.List;
import java.util.Map;

/**
 * The shape of a Harborlight decision. Mirrors the rego policy's
 * data.harborlight.decision object exactly so JSON from A (Go) and
 * B (Java) are directly comparable.
 */
public record Decision(
        boolean allow,
        List<String> allowedRules,
        List<String> denyReasons,
        String audit) {

    /** Parse from the decoded JSON map an OPA engine returns. */
    public static Decision fromMap(Map<String, Object> m) {
        @SuppressWarnings("unchecked")
        List<String> allowed = (List<String>) m.getOrDefault("allowed_rules", List.of());
        @SuppressWarnings("unchecked")
        List<String> deny = (List<String>) m.getOrDefault("deny_reasons", List.of());
        boolean ok = Boolean.TRUE.equals(m.get("allow"));
        String audit = (String) m.getOrDefault("audit", "");
        return new Decision(ok, allowed, deny, audit);
    }
}
