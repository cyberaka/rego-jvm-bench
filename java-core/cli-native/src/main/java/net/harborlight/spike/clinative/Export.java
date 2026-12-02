package net.harborlight.spike.clinative;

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
import net.harborlight.spike.engine.remote.RemotePolicyEngine;

/**
 * Remote-engine export, byte-compatible with {@code cli/Main.java}'s
 * remote path so {@code scripts/disagree.sh} diffs cleanly against A.
 */
public final class Export {

    public static void run(String[] args) throws IOException {
        Path inputs    = Path.of(System.getProperty("inputs", "fixtures/inputs.jsonl"));
        Path out       = Path.of(System.getProperty("out", "decisions.D-native.jsonl"));
        String base    = System.getProperty("remote.base", "http://127.0.0.1:8181");
        String ep      = System.getProperty("entrypoint", "harborlight/decision");

        long bootStart = System.nanoTime();
        var engine = new RemotePolicyEngine(base, ep);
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
            "D-native: exported %d decisions  boot=%.1fms  wall=%.3fs (%.1f/s)  eval=%.3fs (%.1f eval/s pure)%n",
            count, bootNs / 1e6, wallNs / 1e9, count / (wallNs / 1e9),
            evalNs / 1e9, count / (evalNs / 1e9));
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
