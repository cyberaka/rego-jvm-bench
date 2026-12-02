package net.harborlight.spike.engine.wasm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.harborlight.spike.core.Decision;
import net.harborlight.spike.core.PolicyEngine;
import org.openpolicyagent.wasm.OpaPolicy;

/**
 * PolicyEngine backed by OPA-compiled wasm, hosted in Endive via
 * {@code org.openpolicyagent:opa-java-wasm:2.1.1}.
 *
 * <p>Thread-safety: an {@code OpaPolicy} instance is NOT safe for concurrent
 * evaluation (SDK javadoc). This engine owns a single instance and is
 * intended for single-threaded use. For concurrent eval use {@link
 * WasmPolicyEnginePool}.
 */
public final class WasmPolicyEngine implements PolicyEngine {

    /** Rego path for the Harborlight decision (default entrypoint). */
    public static final String HARBORLIGHT_DECISION = "harborlight/decision";

    private final OpaPolicy policy;
    private final String entrypoint;
    private final ObjectMapper json = new ObjectMapper();

    private WasmPolicyEngine(OpaPolicy policy, String dataJson, String entrypoint) {
        this.policy = policy;
        this.policy.data(dataJson);
        this.entrypoint = entrypoint;
        if (entrypoint != null) this.policy.entrypoint(entrypoint);
    }

    public static WasmPolicyEngine of(Path policyWasm, Path dataJson, boolean interpreterMode) throws IOException {
        return of(policyWasm, dataJson, interpreterMode, null);
    }

    /**
     * @param entrypoint rego path (e.g. {@code harborlight/decision}), or null to
     *     use the wasm's default entrypoint. Must have been declared at
     *     {@code opa build -t wasm -e <entrypoint>} time.
     */
    public static WasmPolicyEngine of(Path policyWasm, Path dataJson, boolean interpreterMode,
                                       String entrypoint) throws IOException {
        var builder = OpaPolicy.builder()
                .withPolicy(policyWasm)
                // Turn off the SDK's default builtins — our host sprintf must win
                // over the SDK's (its %d handling trips on long args), and the
                // policy doesn't use json.is_valid/yaml.* anyway.
                .withDefaultBuiltins(false)
                .addBuiltins(HostBuiltins.all());
        if (interpreterMode) builder.disableCompiler();
        OpaPolicy p = builder.build();
        if (entrypoint != null && p.findEntrypoint(entrypoint) < 0) {
            throw new IllegalArgumentException(
                "entrypoint '" + entrypoint + "' not in wasm; available=" + p.entrypoints());
        }
        return new WasmPolicyEngine(p, Files.readString(dataJson), entrypoint);
    }

    public Map<String, Integer> entrypoints() {
        return policy.entrypoints();
    }

    public String entrypoint() {
        return entrypoint;
    }

    /**
     * Raw per-entrypoint eval: returns the decision value's {@link JsonNode}
     * without attempting to parse it as a {@link Decision}. Suitable for
     * entrypoints whose shape isn't Harborlight's.
     */
    public JsonNode evaluateRaw(Map<String, Object> input) {
        String inputJson;
        try {
            inputJson = json.writeValueAsString(input);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("marshal input: " + e.getMessage(), e);
        }
        String resultJson = policy.evaluate(inputJson);
        try {
            JsonNode top = json.readTree(resultJson);
            // OPA wasm's evaluate returns a JSON array at the top: [{"result": decision}]
            // (confirmed by inspection; the SDK may also return it wrapped).
            JsonNode decisionNode = null;
            if (top.isArray() && top.size() > 0 && top.get(0).has("result")) {
                decisionNode = top.get(0).get("result");
            } else if (top.isObject() && top.has("result")) {
                JsonNode inner = top.get("result");
                if (inner.isArray() && inner.size() > 0) {
                    decisionNode = inner.get(0);
                    if (decisionNode.has("result")) decisionNode = decisionNode.get("result");
                }
            }
            if (decisionNode == null) {
                throw new RuntimeException("unexpected OPA wasm result shape: " + resultJson);
            }
            return decisionNode;
        } catch (IOException e) {
            throw new RuntimeException("parse result: " + e.getMessage(), e);
        }
    }

    @Override
    public Decision evaluate(Map<String, Object> input) {
        JsonNode decisionNode = evaluateRaw(input);
        @SuppressWarnings("unchecked")
        Map<String, Object> m = json.convertValue(decisionNode, Map.class);
        return Decision.fromMap(m);
    }

    @Override
    public void close() {
        // OpaPolicy has no close; leave to GC.
    }
}
