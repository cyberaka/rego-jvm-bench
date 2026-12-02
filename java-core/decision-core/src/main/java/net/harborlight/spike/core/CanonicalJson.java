package net.harborlight.spike.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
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
 * <p><b>Why set-order sorting is driven by a field-name allowlist.</b> A
 * rego {@code set} is JSON-serialised as an array, exactly like a rego
 * {@code array}. Nothing in the on-wire JSON says which is which, so we
 * cannot generalise "sort every array" without destroying ordered arrays
 * that happen to share the shape. The allowlist is a policy-level
 * assertion: these fields are sets; sort them before comparing. Non-
 * Harborlight policies with set-valued outputs should add their field
 * names via {@link #withSetFields(String...)}. Callers of the raw-JSON
 * output path (see {@code cli.Main#runRawExport}) <b>must not</b> depend
 * on set order.
 *
 * <p>Scope is tight: this is not a general-purpose JSON serialiser. We
 * render exactly the shapes the decision tree holds (nested maps,
 * arrays, strings, numbers, booleans, nulls). The OPA SDK returns the
 * decision as a {@code Map<String,Object>}; we do not accept custom
 * types here.
 */
public final class CanonicalJson {

    // Field names whose list values must be sorted before serialising.
    private static final Set<String> SORT_AS_STRING_SET =
            Set.of("allowed_rules", "deny_reasons");

    private CanonicalJson() {}

    public static String encode(Object value) {
        return encode(value, SORT_AS_STRING_SET);
    }

    /**
     * Encode with an extended set-field allowlist. The caller's names are
     * merged with the default {@code allowed_rules} / {@code deny_reasons}.
     */
    public static String encode(Object value, String... extraSetFields) {
        return encode(value, withSetFields(extraSetFields));
    }

    private static String encode(Object value, Set<String> setFields) {
        StringBuilder sb = new StringBuilder();
        append(sb, value, null, setFields);
        return sb.toString();
    }

    /** Returns the default set-field names merged with the caller's extras. */
    public static Set<String> withSetFields(String... extras) {
        var all = new LinkedHashSet<>(SORT_AS_STRING_SET);
        for (String s : extras) if (s != null && !s.isEmpty()) all.add(s);
        return Set.copyOf(all);
    }

    private static void append(StringBuilder sb, Object value, String parentKey, Set<String> setFields) {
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
                append(sb, e.getValue(), e.getKey(), setFields);
            }
            sb.append('}');
            return;
        }
        if (value instanceof List<?> listRaw) {
            List<Object> list = coerceList(listRaw);
            if (parentKey != null && setFields.contains(parentKey)) {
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
                append(sb, list.get(i), null, setFields);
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
