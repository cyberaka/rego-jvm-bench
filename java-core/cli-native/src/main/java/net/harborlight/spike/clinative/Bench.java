package net.harborlight.spike.clinative;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.harborlight.spike.engine.remote.RemotePolicyEngine;

/**
 * Remote-engine bench, same shape as {@code cli/Bench.java} for D.
 *
 * <p>Single-thread. Settle is kept as a plain delay (HotSpot settling is
 * a no-op in native image but keeping the delay aligns the measured window
 * with the JVM numbers in RESULTS §3.1).
 */
public final class Bench {

    public static void run(String[] args) throws IOException {
        Path inputs    = Path.of(System.getProperty("inputs", "fixtures/inputs.jsonl"));
        int warmup     = Integer.parseInt(System.getProperty("warmup", "2000"));
        int calls      = Integer.parseInt(System.getProperty("calls", "50000"));
        String base    = System.getProperty("remote.base", "http://127.0.0.1:8181");
        String ep      = System.getProperty("entrypoint", "harborlight/decision");
        long settleMs  = Long.parseLong(System.getProperty("settle.ms", "10000"));
        int settleMax  = Integer.parseInt(System.getProperty("settle.max", "50000"));

        System.err.printf("bench: engine=remote-native warmup=%d calls=%d settle.ms=%d settle.max=%d%n",
                warmup, calls, settleMs, settleMax);

        long bootStart = System.nanoTime();
        var engine = new RemotePolicyEngine(base, ep);
        long bootNs = System.nanoTime() - bootStart;

        var fixtures = loadFixtures(inputs);
        if (fixtures.isEmpty()) {
            System.err.println("no fixtures");
            System.exit(2);
        }
        // Boot-to-first-decision timer: ends after the first successful eval.
        long firstEvalStart = System.nanoTime();
        engine.evaluate(fixtures.get(0));
        long bootToFirstMs = (System.nanoTime() - bootStart) / 1_000_000;
        System.err.printf("  boot_to_first_decision_ms=%d (construct=%.1fms, first_eval=%.1fms)%n",
                bootToFirstMs, bootNs / 1e6,
                (System.nanoTime() - firstEvalStart) / 1e6);
        System.err.printf("  fixtures=%d%n", fixtures.size());

        // Warm-up.
        long warmStart = System.nanoTime();
        for (int i = 0; i < warmup; i++) {
            engine.evaluate(fixtures.get(i % fixtures.size()));
        }
        long warmNs = System.nanoTime() - warmStart;

        // Settle: same shape as JVM bench, for comparable window length.
        long settleUntil = System.nanoTime() + settleMs * 1_000_000L;
        int settled = 0;
        while (System.nanoTime() < settleUntil && settled < settleMax) {
            engine.evaluate(fixtures.get(settled % fixtures.size()));
            settled++;
        }
        System.err.printf("  warmup=%dc (%.3fs) settle=%dc%n", warmup, warmNs / 1e9, settled);

        // Measured pass.
        long[] ns = new long[calls];
        long wallStart = System.nanoTime();
        for (int i = 0; i < calls; i++) {
            Map<String, Object> input = fixtures.get(i % fixtures.size());
            long t0 = System.nanoTime();
            engine.evaluate(input);
            ns[i] = System.nanoTime() - t0;
        }
        long wallNs = System.nanoTime() - wallStart;

        Arrays.sort(ns);
        long p50  = ns[(int) (calls * 0.50)];
        long p95  = ns[(int) (calls * 0.95)];
        long p99  = ns[(int) (calls * 0.99)];
        long p999 = ns[(int) (calls * 0.999)];
        double throughput = calls / (wallNs / 1e9);
        System.out.printf(
            "# config: D.native single_thread%n" +
            "calls=%d wall=%.3fs throughput=%.1f/s p50=%.0fµs p95=%.0fµs p99=%.0fµs p999=%.0fµs boot_to_first_decision_ms=%d%n",
            calls, wallNs / 1e9, throughput,
            p50 / 1e3, p95 / 1e3, p99 / 1e3, p999 / 1e3, bootToFirstMs);
    }

    private static List<Map<String, Object>> loadFixtures(Path inputs) throws IOException {
        var mapper = new ObjectMapper();
        var out = new ArrayList<Map<String, Object>>(13_000);
        try (BufferedReader r = Files.newBufferedReader(inputs, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty()) continue;
                JsonNode fx = mapper.readTree(line);
                @SuppressWarnings("unchecked")
                Map<String, Object> input = mapper.convertValue(fx.get("input"), Map.class);
                out.add(input);
            }
        }
        return out;
    }
}
