package net.harborlight.spike.core;

import java.util.Map;
import java.util.Optional;

/**
 * Port for attributes the request carries into the decision beyond what the
 * policy's bundled data document covers. The spike has a local-map impl and an
 * HTTP stub impl (port proof).
 */
public interface AttributeSource {

    /** Return extra attributes to merge into the OPA input, or empty if none. */
    Optional<Map<String, Object>> enrich(Map<String, Object> input);
}
