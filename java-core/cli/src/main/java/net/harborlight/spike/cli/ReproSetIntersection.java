package net.harborlight.spike.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import net.harborlight.spike.engine.wasm.HostBuiltins;
import net.harborlight.spike.engine.wasm.HostBuiltinsMinSprintf;
import org.openpolicyagent.wasm.OpaBuiltin;
import org.openpolicyagent.wasm.OpaPolicy;

/**
 * Minimal-repro driver for the r8-set-intersection divergence. Runs the
 * compiled wasm at {@code repro/set-intersection/build/policy.wasm} through
 * opa-java-wasm, once per Endive execution mode, and prints each result. Any
 * {@code false} is the bug.
 *
 * <p>Expected everywhere: {@code [true]}. OPA's own CLI (rego interpreter and
 * {@code -t wasm}) both return true on the same module and data.
 *
 * <p>System properties:
 * <ul>
 *   <li>{@code -Drepro.dir=<path>} — override the repro directory</li>
 * </ul>
 */
public final class ReproSetIntersection {

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(System.getProperty("repro.dir", "repro/set-intersection"));
        Path wasm = Path.of(System.getProperty("wasm", dir.resolve("build/policy.wasm").toString()));
        Path dataJson = Path.of(System.getProperty("data", dir.resolve("data.json").toString()));
        Path inputJson = Path.of(System.getProperty("input", dir.resolve("input.json").toString()));
        Path primer = System.getProperty("primer") == null ? null : Path.of(System.getProperty("primer"));
        String data = Files.readString(dataJson);
        String input = Files.readString(inputJson);
        String primerInput = primer == null ? null : Files.readString(primer);

        System.out.printf("wasm=%s%n  data=%s%n  input=%s%n", wasm, dataJson, inputJson);
        if (primerInput != null) {
            System.out.printf("  primer=%s (run first to prime the eval state)%n", primer);
        }

        runOnce("runtime-compile (default)", wasm, data, input, primerInput, false);
        runOnce("interpreter (.disableCompiler)", wasm, data, input, primerInput, true);
    }

    private static void runOnce(String label, Path wasm, String data, String input, String primerInput, boolean interpreter) {
        OpaBuiltin.Builtin[] builtins = Boolean.getBoolean("constantSprintf")
                ? HostBuiltinsMinSprintf.all()
                : HostBuiltins.all();
        var builder = OpaPolicy.builder()
                .withPolicy(wasm)
                .withDefaultBuiltins(false)
                .addBuiltins(builtins);
        if (interpreter) builder.disableCompiler();
        OpaPolicy policy = builder.build();
        policy.data(data);
        if (primerInput != null) {
            String p = policy.evaluate(primerInput);
            System.out.printf("[%s PRIMER] %s%n", label, truncate(p, 120));
        }
        String result = policy.evaluate(input);
        System.out.printf("[%s] %s%n", label, truncate(result, 200));
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
