package net.harborlight.spike.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
        // Comma-separated list of rego entrypoints to evaluate per input.
        // Default: the Harborlight decision, which produces the shape A/B
        // compare on. Any other value switches to raw-JSON output.
        String entrypointSpec = System.getProperty("entrypoint", WasmPolicyEngine.HARBORLIGHT_DECISION);
        List<String> entrypoints = parseEntrypoints(entrypointSpec);

        if (cmd.equals("export")) {
            runExport(policyWasm, dataJson, inputs, out, interpreter, engineKind, remoteBase, entrypoints);
        } else {
            System.err.println("unknown command: " + cmd);
            System.exit(2);
        }
    }

    private static List<String> parseEntrypoints(String spec) {
        var out = new ArrayList<String>();
        for (String s : spec.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) out.add(t);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("entrypoint: empty");
        return out;
    }

    private static void runExport(Path policyWasm, Path dataJson, Path inputs, Path out,
                                   boolean interpreter, String engineKind, String remoteBase,
                                   List<String> entrypoints) throws IOException {
        boolean harborlight = engineKind.equals("remote")
                || (entrypoints.size() == 1
                    && entrypoints.get(0).equals(WasmPolicyEngine.HARBORLIGHT_DECISION));

        if (harborlight) {
            runHarborlightExport(policyWasm, dataJson, inputs, out, interpreter, engineKind, remoteBase,
                                 entrypoints.get(0));
        } else {
            if (!engineKind.equals("wasm")) {
                throw new IllegalArgumentException(
                    "entrypoint overrides require -Dengine=wasm (got: " + engineKind + ")");
            }
            runRawExport(policyWasm, dataJson, inputs, out, interpreter, entrypoints);
        }
    }

    private static void runHarborlightExport(Path policyWasm, Path dataJson, Path inputs, Path out,
                                              boolean interpreter, String engineKind, String remoteBase,
                                              String entrypoint) throws IOException {
        long bootStart = System.nanoTime();
        PolicyEngine engine = switch (engineKind) {
            case "wasm"   -> WasmPolicyEngine.of(policyWasm, dataJson, interpreter, entrypoint);
            case "remote" -> new RemotePolicyEngine(remoteBase, entrypoint);
            default       -> throw new IllegalArgumentException("unknown engine: " + engineKind);
        };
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

    // Non-Harborlight entrypoints: write the raw result JsonNode per
    // entrypoint per fixture. Single entrypoint → {"id","rule","result":...};
    // multiple → {"id","rule","entrypoints":{name: raw, …}}.
    private static void runRawExport(Path policyWasm, Path dataJson, Path inputs, Path out,
                                      boolean interpreter, List<String> entrypoints) throws IOException {
        long bootStart = System.nanoTime();
        var engines = new LinkedHashMap<String, WasmPolicyEngine>();
        for (String ep : entrypoints) {
            engines.put(ep, WasmPolicyEngine.of(policyWasm, dataJson, interpreter, ep));
        }
        long bootNs = System.nanoTime() - bootStart;
        boolean multi = entrypoints.size() > 1;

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

                var rec = new LinkedHashMap<String, Object>();
                rec.put("id", id);
                rec.put("rule", rule);
                if (multi) {
                    var per = new LinkedHashMap<String, Object>();
                    for (var e : engines.entrySet()) {
                        long t0 = System.nanoTime();
                        JsonNode raw = e.getValue().evaluateRaw(input);
                        evalNs += System.nanoTime() - t0;
                        per.put(e.getKey(), mapper.convertValue(raw, Object.class));
                    }
                    rec.put("entrypoints", per);
                } else {
                    long t0 = System.nanoTime();
                    JsonNode raw = engines.values().iterator().next().evaluateRaw(input);
                    evalNs += System.nanoTime() - t0;
                    rec.put("result", mapper.convertValue(raw, Object.class));
                }
                // Not using CanonicalJson here — raw values can be sets whose
                // ordering CanonicalJson's name-keyed guard cannot normalise
                // (see §1 note in docs/RESULTS.md). Jackson's compact JSON is
                // enough to feed a per-policy diff/oracle externally.
                bw.write(mapper.writeValueAsString(rec));
                bw.write('\n');
                count++;
            }
        }
        long wallNs = System.nanoTime() - wallStart;
        System.err.printf(
            "B.raw: exported %d records (%s) boot=%.1fms wall=%.3fs (%.1f/s) eval=%.3fs%n",
            count, String.join(",", entrypoints),
            bootNs / 1e6, wallNs / 1e9, count / (wallNs / 1e9), evalNs / 1e9);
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
