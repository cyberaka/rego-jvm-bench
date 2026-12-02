package net.harborlight.spike.engine.wasm;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.openpolicyagent.wasm.OpaBuiltin;
import org.openpolicyagent.wasm.OpaBuiltin.Builtin;

/**
 * Minimal-builtins set used to isolate whether our host sprintf is the cause
 * of the r8 decision-aggregation divergence. sprintf is overridden to return
 * a constant string, bypassing any format-string parsing or arg traversal.
 * All other host builtins come from {@link HostBuiltins} unchanged.
 *
 * <p>Hypothesis under test: a host built-in that writes its result into linear
 * memory without going through opa_malloc/opa_json_parse properly, or that
 * frees or reuses an address, could clobber the already-built allowed_rules
 * set. If replacing sprintf with a constant restores the right decision, the
 * bug is ours, not Endive's.
 */
public final class HostBuiltinsMinSprintf {

    private static final JsonNodeFactory NF = JsonNodeFactory.instance;

    private HostBuiltinsMinSprintf() {}

    public static Builtin[] all() {
        return new Builtin[] {
            HostBuiltins.timeNowNs(),
            HostBuiltins.timeParseRfc3339Ns(),
            HostBuiltins.timeClock(),
            HostBuiltins.cryptoHmacSha256(),
            HostBuiltins.ioJwtDecode(),
            HostBuiltins.ioJwtVerifyHs256(),
            constantSprintf(),
        };
    }

    public static Builtin constantSprintf() {
        return OpaBuiltin.from("sprintf", (wasm, fmt, args) -> NF.textNode("CONST"));
    }
}
