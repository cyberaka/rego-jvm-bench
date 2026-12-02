package net.harborlight.spike.engine.remote;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.harborlight.spike.core.Decision;
import net.harborlight.spike.core.PolicyEngine;

/**
 * PolicyEngine backed by a real OPA server (contestant D).
 *
 * <p>Sends a POST to {@code /v1/data/<entrypoint>} with
 * {@code {"input": <input>}} and parses the {@code result} back.
 *
 * <p>Thread-safe: holds a single {@link HttpClient} which is safe for
 * concurrent use. No eval state lives in this class.
 *
 * <p>Startup to first decision does NOT include the OPA server's own
 * boot — that's measured separately.
 */
public final class RemotePolicyEngine implements PolicyEngine {

    private final HttpClient http;
    private final URI endpoint;
    private final ObjectMapper json = new ObjectMapper();

    public RemotePolicyEngine(String baseUrl, String entrypoint) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        // /v1/data/harborlight/decision
        this.endpoint = URI.create(baseUrl + "/v1/data/" + entrypoint.replace('.', '/').replace('/', '/'));
    }

    @Override
    public Decision evaluate(Map<String, Object> input) {
        try {
            String body = json.writeValueAsString(Map.of("input", input));
            HttpRequest req = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new RuntimeException("OPA server returned HTTP " + resp.statusCode() + ": " + resp.body());
            }
            JsonNode tree = json.readTree(resp.body());
            JsonNode result = tree.get("result");
            if (result == null) {
                return new Decision(false, List.of(), List.of("no_result"), "");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = json.convertValue(result, Map.class);
            return Decision.fromMap(m);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("marshal: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new RuntimeException("remote eval: " + e.getMessage(), e);
        }
    }
}
