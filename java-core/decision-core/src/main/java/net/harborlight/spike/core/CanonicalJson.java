package net.harborlight.spike.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Canonical JSON helpers so B's decisions.jsonl is byte-identical to A's for
 * the same inputs.
 *
 *  - map keys written in sorted order (TreeMap view),
 *  - fields we know come from rego sets (allowed_rules, deny_reasons) are
 *    sorted alphabetically before serialising — if Endive emits the set in a
 *    different order from Go's rego lib, this normalises both sides.
 *
 * Scope is tight: this is not a general-purpose JSON serialiser. We render
 * exactly the shapes the decision tree holds (nested maps, arrays, strings,
 * numbers, booleans, nulls). The OPA SDK returns the decision as a
 * {@code Map<String,Object>}; we do not accept custom types here.
 */
public final class CanonicalJson {

    // Field names whose list values must be sorted before serialising.
    private static final Set<String> SORT_AS_STRING_SET =
            Set.of("allowed_rules", "deny_reasons");

    private CanonicalJson() {}

    public static String encode(Object value) {
        StringBuilder sb = new StringBuilder();
        append(sb, value, null);
        return sb.toString();
    }

    private static void append(StringBuilder sb, Object value, String parentKey) {
        if (value == null) {
            sb.append("null");
            return;
        }
        if (value instanceof String s) {
            appendString(sb, s);
            return;
        }
        if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
            return;
        }
        if (value instanceof Number n) {
            // OPA numbers may be integers or doubles. Emit as JSON number.
            if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
                sb.append(n);
            } else {
                double d = n.doubleValue();
                // Keep integer-valued doubles without a decimal point, matches encoding/json.
                if (d == Math.floor(d) && !Double.isInfinite(d) && Math.abs(d) < 1e16) {
                    sb.append((long) d);
                } else {
                    sb.append(n);
                }
            }
            return;
        }
        if (value instanceof Map<?, ?> mRaw) {
            Map<String, Object> m = coerceMap(mRaw);
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : new TreeMap<>(m).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                appendString(sb, e.getKey());
                sb.append(':');
                append(sb, e.getValue(), e.getKey());
            }
            sb.append('}');
            return;
        }
        if (value instanceof List<?> listRaw) {
            List<Object> list = coerceList(listRaw);
            if (parentKey != null && SORT_AS_STRING_SET.contains(parentKey)) {
                List<String> strs = new ArrayList<>(list.size());
                for (Object o : list) if (o instanceof String s) strs.add(s);
                Collections.sort(strs);
                sb.append('[');
                for (int i = 0; i < strs.size(); i++) {
                    if (i > 0) sb.append(',');
                    appendString(sb, strs.get(i));
                }
                sb.append(']');
                return;
            }
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                append(sb, list.get(i), null);
            }
            sb.append(']');
            return;
        }
        throw new IllegalArgumentException("unsupported type: " + value.getClass());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> coerceMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> coerceList(List<?> l) {
        return (List<Object>) l;
    }

    private static void appendString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
