package com.dotran.oms.core.rest.client;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Clock;
import java.time.Duration;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** Real calls with the root logger at DEBUG: neither the client secret nor a token may be in any log line. */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("Service token: no secret in the logs, root at DEBUG")
class ServiceTokenSecretLoggingTest {

    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private Level before;

    @BeforeEach
    void debug() {
        before = root.getLevel();
        root.setLevel(Level.DEBUG);
    }

    @AfterEach
    void putBack() {
        root.setLevel(before);
    }

    @Test
    @DisplayName("a good, an unreadable and a refused answer")
    void nothingLeaks(CapturedOutput output) throws Exception {
        root.debug("DEBUG is on");
        try (StubTokenServer idp = new StubTokenServer()) {
            ServiceTokenClient client = new ServiceTokenClient(idp.properties(Duration.ofSeconds(2)), Clock.systemUTC(),
                    ServiceTokenFailureListener.NONE);
            assertThat(client.token(Duration.ofSeconds(5))).contains("token-1");
            client.refused("token-1");
            idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 200, "token-2 SECRET is not JSON");
            assertThat(client.token(Duration.ofSeconds(5))).isEmpty();
            idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 401, "{\"error\":\"SECRET\"}");
            assertThat(client.token(Duration.ofSeconds(5))).isEmpty();
        }
        assertThat(output.getAll()).as("the calls did happen, and DEBUG is on").contains("DEBUG is on")
                .contains("Service token not fetched (an answer that is not JSON)")
                .contains("Service token not fetched (HTTP 401)");
        assertThat(output.getAll()).doesNotContain("Basic ", "token-1", "token-2", "SECRET",
                Base64.getEncoder().encodeToString("cart-service:s%25c%2Br%3Ae+t%26SECRET".getBytes()));
    }
}
