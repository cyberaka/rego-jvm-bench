package net.harborlight.spike.engine.wasm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.openpolicyagent.wasm.OpaBuiltin;
import org.openpolicyagent.wasm.OpaBuiltin.Builtin;

/**
 * Host implementations of the OPA builtins the compiled policy.wasm imports.
 * We derived the exact list by `strings` on the wasm module:
 *
 *   crypto.hmac.sha256
 *   io.jwt.decode
 *   io.jwt.verify_hs256
 *   sprintf            (shipped by opa-java-wasm by default)
 *   time.clock
 *   time.now_ns
 *   time.parse_rfc3339_ns
 *
 * Semantics must match OPA's Go runtime byte-for-byte on the fixture set; the
 * disagreement check catches any drift. OPA's compiled wasm handles the many
 * other builtins (regex.match, object.get, set &, sprintf-style plumbing, in,
 * count, sort, …) natively inside the module, so we don't implement those.
 *
 * Shape of each builtin: a `JsonNode -> JsonNode` function wrapped by
 * OpaBuiltin.from(name, lambda). The SDK handles wasm linear-memory marshal
 * for us via Jackson.
 */
public final class HostBuiltins {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;
    private static final HexFormat HEX = HexFormat.of();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Decoder B64URL = Base64.getUrlDecoder();

    private HostBuiltins() {}

    public static Builtin[] all() {
        return new Builtin[] {
            timeNowNs(),
            timeParseRfc3339Ns(),
            timeClock(),
            cryptoHmacSha256(),
            ioJwtDecode(),
            ioJwtVerifyHs256(),
            sprintf(),
        };
    }

    // ---- sprintf -----------------------------------------------------------
    // The SDK ships a sprintf, but its %d handling trips over longs returned by
    // our policy (not_before/not_after ns timestamps). Override with a strict
    // implementation that matches OPA's own Go sprintf for the verbs we care
    // about: %s, %d, %v. Everything else is passed through literally.
    public static Builtin sprintf() {
        return OpaBuiltin.from("sprintf",
                (wasm, fmt, args) -> NF.textNode(formatSprintf(fmt.asText(), args)));
    }

    // Package-private so HostBuiltinsSprintfTest can exercise the format loop
    // without standing up a wasm policy. {@code args} is an ArrayNode (its
    // iterable+indexable JsonNode); only its scalar/composite shape matters.
    static String formatSprintf(String f, JsonNode args) {
        StringBuilder out = new StringBuilder();
        int argIdx = 0;
        for (int i = 0; i < f.length(); i++) {
            char c = f.charAt(i);
            if (c != '%' || i + 1 >= f.length()) {
                out.append(c);
                continue;
            }
            char verb = f.charAt(++i);
            if (verb == '%') { out.append('%'); continue; }
            JsonNode arg = args.get(argIdx++);
            switch (verb) {
                case 's' -> out.append(arg.asText());
                case 'd' -> out.append(arg.asLong());
                case 'v' -> out.append(formatV(arg));
                default -> out.append('%').append(verb);
            }
        }
        return out.toString();
    }

    /**
     * Reproduces {@code opa eval}'s sprintf %v for the shapes Rego policies
     * actually emit. OPA's %v on a scalar string is plain text (no quotes),
     * so {@code sprintf("%v::%v", ["a", "b"])} is {@code a::b} — not
     * {@code "a"::"b"}. Inside a composite (array / object) the elements
     * are rendered in JSON form with quotes on strings.
     */
    static String formatV(JsonNode n) {
        if (n.isTextual()) return n.asText();
        return formatInner(n);
    }

    // JSON-ish rendering: strings quoted, arrays as [e, e, …], objects as
    // {"k": v, …}, numbers / bools / null plain. Matches OPA's own output
    // on the fixture captured in sprintf_v.fixture.json.
    private static String formatInner(JsonNode n) {
        if (n.isTextual()) return "\"" + n.asText() + "\"";
        if (n.isNumber())  return n.isLong() ? String.valueOf(n.asLong()) : n.asText();
        if (n.isBoolean()) return String.valueOf(n.asBoolean());
        if (n.isNull())    return "null";
        if (n.isArray()) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < n.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(formatInner(n.get(i)));
            }
            return sb.append("]").toString();
        }
        if (n.isObject()) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            var it = n.fieldNames();
            while (it.hasNext()) {
                String k = it.next();
                if (!first) sb.append(", ");
                first = false;
                sb.append('"').append(k).append("\": ");
                sb.append(formatInner(n.get(k)));
            }
            return sb.append("}").toString();
        }
        return n.toString();
    }

    // ---- time.now_ns -------------------------------------------------------
    // Returns the current time in ns since epoch as an integer JSON number.
    public static Builtin timeNowNs() {
        return OpaBuiltin.from("time.now_ns", wasm -> {
            long ns = Instant.now().getEpochSecond() * 1_000_000_000L + Instant.now().getNano();
            return NF.numberNode(ns);
        });
    }

    // ---- time.parse_rfc3339_ns --------------------------------------------
    // (string) -> number of ns since epoch.
    public static Builtin timeParseRfc3339Ns() {
        return OpaBuiltin.from("time.parse_rfc3339_ns", (wasm, arg) -> {
            String s = arg.asText();
            // RFC3339 with optional nanosecond precision.
            OffsetDateTime odt = OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            Instant i = odt.toInstant();
            long ns = i.getEpochSecond() * 1_000_000_000L + i.getNano();
            return NF.numberNode(ns);
        });
    }

    // ---- time.clock -------------------------------------------------------
    // Accepts either (ns int) or ([ns int, tz string]) and returns [h, m, s].
    public static Builtin timeClock() {
        return OpaBuiltin.from("time.clock", (wasm, arg) -> {
            long ns;
            ZoneId zone;
            if (arg.isArray()) {
                ns = arg.get(0).asLong();
                zone = ZoneId.of(arg.get(1).asText());
            } else {
                ns = arg.asLong();
                zone = ZoneId.of("UTC");
            }
            Instant i = Instant.ofEpochSecond(ns / 1_000_000_000L, ns % 1_000_000_000L);
            ZonedDateTime zdt = i.atZone(zone);
            ArrayNode out = NF.arrayNode();
            out.add(zdt.getHour());
            out.add(zdt.getMinute());
            out.add(zdt.getSecond());
            return out;
        });
    }

    // ---- crypto.hmac.sha256 -----------------------------------------------
    // (message, key) -> hex string of HMAC-SHA256.
    public static Builtin cryptoHmacSha256() {
        return OpaBuiltin.from("crypto.hmac.sha256", (wasm, msg, key) -> {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key.asText().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                byte[] out = mac.doFinal(msg.asText().getBytes(StandardCharsets.UTF_8));
                return NF.textNode(HEX.formatHex(out));
            } catch (Exception e) {
                throw new RuntimeException("hmac sha256: " + e.getMessage(), e);
            }
        });
    }

    // ---- io.jwt.decode ----------------------------------------------------
    // (token) -> [header JSON object, payload JSON object, hex signature string].
    public static Builtin ioJwtDecode() {
        return OpaBuiltin.from("io.jwt.decode", (wasm, tok) -> {
            String[] parts = tok.asText().split("\\.");
            if (parts.length != 3) {
                throw new IllegalArgumentException("io.jwt.decode: not a JWS");
            }
            ArrayNode out = NF.arrayNode();
            try {
                JsonNode header = JSON.readTree(B64URL.decode(pad(parts[0])));
                JsonNode payload = JSON.readTree(B64URL.decode(pad(parts[1])));
                byte[] sig = B64URL.decode(pad(parts[2]));
                out.add(header);
                out.add(payload);
                out.add(NF.textNode(HEX.formatHex(sig)));
                return out;
            } catch (Exception e) {
                throw new RuntimeException("io.jwt.decode: " + e.getMessage(), e);
            }
        });
    }

    // ---- io.jwt.verify_hs256 ----------------------------------------------
    // (token, key) -> boolean.
    public static Builtin ioJwtVerifyHs256() {
        return OpaBuiltin.from("io.jwt.verify_hs256", (wasm, tok, key) -> {
            String[] parts = tok.asText().split("\\.");
            if (parts.length != 3) return NF.booleanNode(false);
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key.asText().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                byte[] expected = mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
                byte[] got = B64URL.decode(pad(parts[2]));
                return NF.booleanNode(java.security.MessageDigest.isEqual(expected, got));
            } catch (Exception e) {
                return NF.booleanNode(false);
            }
        });
    }

    // Base64 URL padding: JDK's getUrlDecoder() requires correct padding.
    private static String pad(String s) {
        int mod = s.length() % 4;
        if (mod == 2) return s + "==";
        if (mod == 3) return s + "=";
        return s;
    }
}
