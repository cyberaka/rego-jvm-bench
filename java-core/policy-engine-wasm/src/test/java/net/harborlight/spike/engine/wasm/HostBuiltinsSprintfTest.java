package net.harborlight.spike.engine.wasm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Table-driven test for {@link HostBuiltins#formatSprintf(String, JsonNode)}.
 *
 * <p>Expected values are from {@code opa eval} output captured once and
 * committed at {@code src/test/resources/sprintf_v.fixture.json}, so this
 * test defends against drift between our host sprintf and OPA's own
 * Go-side sprintf on the shapes a Rego policy can hand to {@code %v}.
 */
final class HostBuiltinsSprintfTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    static Stream<Arguments> cases() throws IOException {
        try (InputStream in = HostBuiltinsSprintfTest.class.getResourceAsStream(
                "/sprintf_v.fixture.json")) {
            if (in == null) throw new IllegalStateException("sprintf_v.fixture.json not on classpath");
            JsonNode arr = JSON.readTree(in);
            return java.util.stream.StreamSupport.stream(arr.spliterator(), false)
                    .map(c -> Arguments.of(
                            c.get("name").asText(),
                            c.get("fmt").asText(),
                            c.get("args"),
                            c.get("expected").asText()));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void matchesOpaEval(String name, String fmt, JsonNode args, String expected) {
        assertEquals(expected, HostBuiltins.formatSprintf(fmt, args), name);
    }
}
