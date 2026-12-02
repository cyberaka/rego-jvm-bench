package net.harborlight.spike.core;

import java.util.Map;

/**
 * Port for whichever OPA engine implementation evaluates the decision.
 * Two implementations today: embedded wasm (primary) and a remote OPA HTTP
 * client (port proof).
 */
public interface PolicyEngine extends AutoCloseable {

    /** Evaluate the policy's entry point against {@code input} and return the decision. */
    Decision evaluate(Map<String, Object> input);

    @Override
    default void close() {}
}
