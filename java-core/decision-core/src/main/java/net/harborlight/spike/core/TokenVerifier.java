package net.harborlight.spike.core;

import java.util.Map;
import java.util.Optional;

/**
 * Port for JWT verification done on the Java side of the policy call. The
 * policy still verifies internally via io.jwt.verify_hs256, but a central
 * service may also want to short-circuit on an invalid JWT before calling OPA.
 *
 * This port is unused on the primary spike path (the policy itself verifies)
 * but exists to show the shape of the ports-and-adapters decomposition.
 */
public interface TokenVerifier {

    /** Decode and verify a bearer token, returning its claims on success. */
    Optional<Map<String, Object>> verify(String token);
}
