package net.harborlight.spike.core;

/**
 * Port for where decision logs land. The spike's only implementation is a
 * JSONL writer to stdout — a documented stand-in for OPA's decision log
 * plugin, which this spike doesn't attempt to rebuild in Java.
 */
public interface DecisionSink extends AutoCloseable {

    /** Record one decision. Format is a single JSON line. */
    void record(String fixtureId, String rule, Decision decision);

    @Override
    default void close() {}
}
