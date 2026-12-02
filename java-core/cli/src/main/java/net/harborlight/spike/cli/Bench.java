package net.harborlight.spike.cli;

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
import net.harborlight.spike.core.PolicyEngine;
import net.harborlight.spike.engine.remote.RemotePolicyEngine;
import net.harborlight.spike.engine.wasm.WasmPolicyEngine;

/**
 * B's benchmark harness, apples-to-apples with {@code go-baseline bench}.
 *
 * <p>Measures pure-eval latency per call (nanosecond clock around the engine's
 * {@code evaluate} call, not including JSONL scan or canonical marshal) and
 * reports p50/p95/p99/p999. Single-thread; concurrent will plug an
 * {@code OpaPolicyPool} in when wrappers are wired.
 *
 * <p>Warm-up: 2,000 calls discarded (same as A's default). JVM: add an extra
 * 10 s discard on top for HotSpot settling under the current compiler mode.
 *
 * <p>Modes selected by system property {@code -Dmode}:
 * <ul>
 *   <li>{@code runtime-compile} (default) — Endive's runtime wasm→JVM compiler</li>
 *   <li>{@code interpreter} — Endive's interpreter mode via {@code disableCompiler()}</li>
 * </ul>
 */
public final class Bench {

    public static void main(String[] args) throws Exception {
        Path policyWasm = Path.of(System.getProperty("policy.wasm", "build/policy.wasm"));
        Path dataJson = Path.of(System.getProperty("data.json", "fixtures/data.80k.json"));
        Path inputs = Path.of(System.getProperty("inputs", "fixtures/inputs.jsonl"));
        int warmup = Integer.parseInt(System.getProperty("warmup", "2000"));
        int calls = Integer.parseInt(System.getProperty("calls", "200000"));
        String mode = System.getProperty("mode", "runtime-compile");
        String engineKind = System.getProperty("engine", "wasm");
        String remoteBase = System.getProperty("remote.base", "http://127.0.0.1:8181");

        boolean interpreter = mode.equals("interpreter");
        System.err.printf("bench: engine=%s mode=%s warmup=%d calls=%d%n",
                engineKind, mode, warmup, calls);

        long bootStart = System.nanoTime();
        PolicyEngine engine = switch (engineKind) {
            case "wasm"   -> WasmPolicyEngine.of(policyWasm, dataJson, interpreter);
            case "remote" -> new RemotePolicyEngine(remoteBase, "harborlight/decision");
            default       -> throw new IllegalArgumentException("unknown engine: " + engineKind);
        };
        long bootNs = System.nanoTime() - bootStart;
        System.err.printf("  boot_to_first_decision_ms=%.1f%n", bootNs / 1e6);

        var fixtures = loadFixtures(inputs);
        if (fixtures.isEmpty()) {
            System.err.println("no fixtures");
            System.exit(2);
        }
        System.err.printf("  fixtures=%d%n", fixtures.size());

        // Warm-up pass.
        long warmStart = System.nanoTime();
        for (int i = 0; i < warmup; i++) {
            engine.evaluate(fixtures.get(i % fixtures.size()));
        }
        long warmNs = System.nanoTime() - warmStart;
        // Extra JVM settling: 10s of calls or 50,000 whichever first.
        long settleUntil = System.nanoTime() + 10_000_000_000L;
        int settled = 0;
        while (System.nanoTime() < settleUntil && settled < 50_000) {
            engine.evaluate(fixtures.get(settled % fixtures.size()));
            settled++;
        }
        System.err.printf("  warmup=%dc (%.3fs) settle=%dc%n", warmup, warmNs / 1e9, settled);

        // Measured pass — pure eval time per call.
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
        long p50 = ns[(int) (calls * 0.50)];
        long p95 = ns[(int) (calls * 0.95)];
        long p99 = ns[(int) (calls * 0.99)];
        long p999 = ns[(int) (calls * 0.999)];
        double throughput = calls / (wallNs / 1e9);
        String configName = engineKind.equals("remote")
                ? "D.remote-opa"
                : "B." + mode;
        System.out.printf(
            "# config: %s single_thread%n" +
            "calls=%d wall=%.3fs throughput=%.1f/s p50=%.0fµs p95=%.0fµs p99=%.0fµs p999=%.0fµs%n",
            configName, calls, wallNs / 1e9, throughput,
            p50 / 1e3, p95 / 1e3, p99 / 1e3, p999 / 1e3);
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
