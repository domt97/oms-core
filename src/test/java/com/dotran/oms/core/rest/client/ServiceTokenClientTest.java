package com.dotran.oms.core.rest.client;

import com.dotran.oms.core.rest.client.ServiceTokenFailureListener.FailureReason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/** Against a real local token endpoint, so the time limits are real; only the token's age runs on a test clock. */
@DisplayName("ServiceTokenClient")
class ServiceTokenClientTest {

    private static final Duration PLENTY = Duration.ofSeconds(20);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-24T03:00:00Z"));
    private final List<FailureReason> failures = new CopyOnWriteArrayList<>();
    private StubTokenServer idp;

    @BeforeEach
    void start() throws IOException {
        idp = new StubTokenServer();
    }

    @AfterEach
    void stop() {
        idp.close();
    }

    private ServiceTokenClient client() {
        return client(Duration.ofSeconds(2));
    }

    private ServiceTokenClient client(Duration callTimeout) {
        return new ServiceTokenClient(idp.properties(callTimeout), clock, failures::add);
    }

    @Test
    @DisplayName("nothing is fetched before the first call; then one fetch serves every call")
    void reused() {
        ServiceTokenClient client = client();
        assertThat(idp.calls).hasValue(0);
        for (int i = 0; i < 3; i++) {
            assertThat(client.token(PLENTY)).contains("token-1");
        }
        assertThat(idp.calls).hasValue(1);
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("client credentials in the Basic header, both parts form-encoded; the body holds no secret")
    void basicHeader() {
        client().token(PLENTY);
        String basic = idp.authorizations.get(0);
        assertThat(basic).startsWith("Basic ");
        assertThat(new String(Base64.getDecoder().decode(basic.substring(6)), StandardCharsets.UTF_8))
                .isEqualTo("cart-service:s%25c%2Br%3Ae+t%26SECRET");
        assertThat(idp.bodies).containsExactly("grant_type=client_credentials");
    }

    @Test
    @DisplayName("31 s before the end: still the same token; from 30 s before: renewed")
    void renewedBeforeTheEnd() {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        clock.advance(Duration.ofSeconds(269));
        assertThat(client.token(PLENTY)).contains("token-1");
        clock.advance(Duration.ofSeconds(1));
        assertThat(client.token(PLENTY)).contains("token-2");
        assertThat(idp.calls).hasValue(2);
    }

    @Test
    @DisplayName("a failed renewal keeps the held token and pauses 5 s; after the token's end there is none")
    void failedRenewal() {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 503, "");
        clock.advance(Duration.ofSeconds(275));
        for (int i = 0; i < 10; i++) {
            assertThat(client.token(PLENTY)).contains("token-1");
        }
        assertThat(idp.calls).as("one try, then the pause").hasValue(2);
        clock.advance(Duration.ofSeconds(5));
        assertThat(client.token(PLENTY)).contains("token-1");
        assertThat(idp.calls).hasValue(3);
        clock.advance(Duration.ofSeconds(20));
        assertThat(client.token(PLENTY)).as("exactly at its end").isEmpty();
        assertThat(failures).hasSize(3);
    }

    @Test
    @DisplayName("a slow identity provider and 10 calls in a row: one renewal is waited for, not ten")
    void slowRenewalOnce() {
        ServiceTokenClient client = client(Duration.ofMillis(800));
        client.token(PLENTY);
        idp.answer = (exchange, call) -> StubTokenServer.pause(4_000);
        clock.advance(Duration.ofSeconds(280));
        long start = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            assertThat(client.token(PLENTY)).contains("token-1");
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(idp.calls).hasValue(2);
    }

    @Test
    @DisplayName("a renewal takes at most half of the time left: the call the token is for needs the rest")
    void renewalLeavesTimeForTheCall() {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        idp.answer = (exchange, call) -> StubTokenServer.pause(3_000);
        clock.advance(Duration.ofSeconds(280));
        long start = System.nanoTime();
        assertThat(client.token(Duration.ofMillis(1_600))).contains("token-1");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(700), Duration.ofMillis(1_400));
        assertThat(idp.calls).hasValue(2);
    }

    @Test
    @DisplayName("while one caller renews, another gets the held token at once")
    void nobodyWaitsForARenewal() throws Exception {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        idp.answer = (exchange, call) -> {
            asked.countDown();
            await(release);
            StubTokenServer.respond(exchange, 200, StubTokenServer.grant("token-" + call, 300));
        };
        clock.advance(Duration.ofSeconds(280));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Optional<String>> renewing = pool.submit(() -> client.token(PLENTY));
            assertThat(asked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(client.token(PLENTY)).contains("token-1");
            release.countDown();
            assertThat(renewing.get(5, TimeUnit.SECONDS)).contains("token-2");
        } finally {
            pool.shutdownNow();
        }
        assertThat(idp.calls).hasValue(2);
    }

    @Test
    @DisplayName("8 callers without a token: one fetch, all get it")
    void parallelCallersFetchOnce() throws Exception {
        ServiceTokenClient client = client();
        idp.answer = (exchange, call) -> {
            StubTokenServer.pause(200);
            StubTokenServer.respond(exchange, 200, StubTokenServer.grant("token-" + call, 300));
        };
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Optional<String>>> all = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                all.add(pool.submit(() -> client.token(PLENTY)));
            }
            for (Future<Optional<String>> one : all) {
                assertThat(one.get(5, TimeUnit.SECONDS)).contains("token-1");
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(idp.calls).hasValue(1);
    }

    @Test
    @DisplayName("refused: the token is dropped and the next call fetches; refusing an older one keeps the newer")
    void refused() {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        client.refused("token-1");
        assertThat(client.token(PLENTY)).contains("token-2");
        client.refused("token-1");
        assertThat(client.token(PLENTY)).contains("token-2");
        assertThat(idp.calls).hasValue(2);
    }

    @Test
    @DisplayName("refused during the pause after a failed renewal: the next call still fetches")
    void refusedDuringThePause() {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 503, "");
        clock.advance(Duration.ofSeconds(275));
        client.token(PLENTY);
        idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 200, StubTokenServer.grant("token-new", 300));
        client.refused("token-1");
        assertThat(client.token(PLENTY)).contains("token-new");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"no answer", "body that drips", "body that stalls"})
    @DisplayName("the fetch ends after call-timeout as a whole, or after the time left if that is shorter")
    void endsInTime(String how) {
        idp.answer = (exchange, call) -> {
            if (!how.equals("no answer")) {
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 30; i++) {
                    if (how.equals("body that drips") || i == 0) {
                        exchange.getResponseBody().write(' ');
                        exchange.getResponseBody().flush();
                    }
                    StubTokenServer.pause(100);
                }
            } else {
                StubTokenServer.pause(3_000);
            }
        };
        long start = System.nanoTime();
        assertThat(client(Duration.ofMillis(300)).token(PLENTY)).isEmpty();
        assertThat(client(Duration.ofSeconds(10)).token(Duration.ofMillis(300))).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2_000));
        assertThat(failures).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not json", "{}", "[]", "{\"access_token\":\"\",\"expires_in\":300}",
            "{\"access_token\":\"t\"}", "{\"access_token\":\"t\",\"expires_in\":0}",
            "{\"access_token\":\"t\",\"expires_in\":-5}", "{\"access_token\":null,\"expires_in\":300}"})
    @DisplayName("a 200 without a usable token is a failure")
    void unusableAnswers(String body) {
        idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 200, body);
        assertThat(client().token(PLENTY)).isEmpty();
        assertThat(failures).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 400, 401, 500})
    @DisplayName("any other status is a failure; a redirect is not followed")
    void otherStatuses(int status) {
        idp.answer = (exchange, call) -> {
            exchange.getResponseHeaders().set("Location", idp.uri());
            StubTokenServer.respond(exchange, status, "");
        };
        assertThat(client().token(PLENTY)).isEmpty();
        assertThat(idp.calls).hasValue(1);
    }

    @Test
    @DisplayName("absurd values do not throw: a token for ever, renewed within a day; a caller with no limit")
    void hugeValues() {
        idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 200,
                StubTokenServer.grant("token-" + call, Long.MAX_VALUE));
        ServiceTokenClient client = client();
        assertThat(client.token(Duration.ofMillis(Long.MAX_VALUE))).contains("token-1");
        assertThat(client.token(Duration.ofSeconds(Long.MAX_VALUE))).contains("token-1");
        clock.advance(Duration.ofDays(1));
        assertThat(client.token(Duration.ofSeconds(Long.MAX_VALUE))).contains("token-2");
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("nobody listens → empty, no exception")
    void connectionRefused() {
        ServiceTokenClient client = client();
        idp.close();
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(failures).hasSize(1);
    }

    @Test
    @DisplayName("the JDK client's own logging is on → the startup stops")
    void jdkClientLogging() {
        for (String property : List.of("jdk.httpclient.HttpClient.log", "jdk.internal.httpclient.debug")) {
            Properties system = new Properties();
            system.setProperty(property, "all");
            assertThatIllegalStateException().isThrownBy(() -> ServiceTokenClient.requireNoJdkClientLogging(system))
                    .withMessageContaining(property);
        }
        ServiceTokenClient.requireNoJdkClientLogging(new Properties());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
