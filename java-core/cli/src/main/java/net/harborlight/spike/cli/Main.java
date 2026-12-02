package net.harborlight.spike.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import net.harborlight.spike.core.CanonicalJson;
import net.harborlight.spike.core.Decision;
import net.harborlight.spike.core.PolicyEngine;
import net.harborlight.spike.engine.remote.RemotePolicyEngine;
import net.harborlight.spike.engine.wasm.WasmPolicyEngine;

/**
 * B's command-line driver, mirroring {@code go-baseline}'s {@code export}
 * subcommand. Reads fixtures/inputs.jsonl line by line, evaluates each with
 * the wasm-backed {@link WasmPolicyEngine}, and writes
 * {@code decisions.B.jsonl} in the same shape as A so the disagreement check
 * ({@code scripts/disagree.sh}) can diff byte-for-byte.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "export";
        Path policyWasm = Path.of(System.getProperty("policy.wasm", "build/policy.wasm"));
        Path dataJson = Path.of(System.getProperty("data.json", "fixtures/data.80k.json"));
        Path inputs = Path.of(System.getProperty("inputs", "fixtures/inputs.jsonl"));
        Path out = Path.of(System.getProperty("out", "decisions.B.jsonl"));
        boolean interpreter = Boolean.parseBoolean(System.getProperty("interpreter", "false"));
        String engineKind = System.getProperty("engine", "wasm");  // wasm | remote
        String remoteBase = System.getProperty("remote.base", "http://127.0.0.1:8181");

        if (cmd.equals("export")) {
            runExport(policyWasm, dataJson, inputs, out, interpreter, engineKind, remoteBase);
        } else {
            System.err.println("unknown command: " + cmd);
            System.exit(2);
        }
    }

    private static PolicyEngine buildEngine(String kind, Path policyWasm, Path dataJson,
                                             boolean interpreter, String remoteBase) throws IOException {
        return switch (kind) {
            case "wasm"   -> WasmPolicyEngine.of(policyWasm, dataJson, interpreter);
            case "remote" -> new RemotePolicyEngine(remoteBase, "harborlight/decision");
            default       -> throw new IllegalArgumentException("unknown engine: " + kind);
        };
    }

    private static void runExport(Path policyWasm, Path dataJson, Path inputs, Path out,
                                   boolean interpreter, String engineKind, String remoteBase) throws IOException {
        long bootStart = System.nanoTime();
        var engine = buildEngine(engineKind, policyWasm, dataJson, interpreter, remoteBase);
        long bootNs = System.nanoTime() - bootStart;

        var mapper = new ObjectMapper();
        long count = 0;
        long evalNs = 0;
        long wallStart = System.nanoTime();
        try (BufferedReader in = Files.newBufferedReader(inputs, StandardCharsets.UTF_8);
             BufferedWriter bw = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) continue;
                JsonNode fx = mapper.readTree(line);
                String id = fx.get("id").asText();
                String rule = fx.get("rule").asText();
                @SuppressWarnings("unchecked")
                Map<String, Object> input = mapper.convertValue(fx.get("input"), Map.class);

                long t0 = System.nanoTime();
                Decision decision = engine.evaluate(input);
                evalNs += System.nanoTime() - t0;

                Map<String, Object> rec = new TreeMap<>();
                rec.put("id", id);
                rec.put("rule", rule);
                rec.put("decision", decisionToMap(decision));
                bw.write(CanonicalJson.encode(rec));
                bw.write('\n');
                count++;
            }
        }
        long wallNs = System.nanoTime() - wallStart;
        System.err.printf(
            "%s: exported %d decisions  boot=%.1fms  wall=%.3fs (%.1f/s)  eval=%.3fs (%.1f eval/s pure)%n",
            engineKind.equals("remote") ? "D" : "B",
            count,
            bootNs / 1e6,
            wallNs / 1e9,
            count / (wallNs / 1e9),
            evalNs / 1e9,
            count / (evalNs / 1e9));
    }

    private static Map<String, Object> decisionToMap(Decision d) {
        Map<String, Object> m = new TreeMap<>();
        m.put("allow", d.allow());
        m.put("allowed_rules", d.allowedRules());
        m.put("deny_reasons", d.denyReasons());
        m.put("audit", d.audit());
        return m;
    }
}
