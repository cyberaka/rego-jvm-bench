package net.harborlight.spike.clinative;

import java.util.Arrays;

/**
 * Entry point for the native-image build of the remote-engine (D) CLI.
 *
 * <p>No wasm engine is linked here, by design: the point of this subproject
 * is to measure D's Java side as a native image without Endive or opa-java-wasm
 * on the classpath.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "export";
        String[] rest = args.length == 0 ? args : Arrays.copyOfRange(args, 1, args.length);
        switch (cmd) {
            case "export" -> Export.run(rest);
            case "bench"  -> Bench.run(rest);
            default -> {
                System.err.println("usage: cli-native (export|bench) [args]");
                System.exit(2);
            }
        }
    }
}
