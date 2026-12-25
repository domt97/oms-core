package com.dotran.oms.core.rest.client;

import com.dotran.oms.core.rest.client.ServiceTokenFailureListener.FailureReason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** What a failed fetch means for the next callers, and what the listener hears. */
@DisplayName("ServiceTokenClient: retry-pause and listener")
@ExtendWith(OutputCaptureExtension.class)
class ServiceTokenRetryPauseTest {

    private static final Duration PLENTY = Duration.ofSeconds(20);
    private static final Duration PAUSE = Duration.ofSeconds(5);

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

    private ServiceTokenClient client(Duration callTimeout, Duration retryPause) {
        ServiceTokenProperties properties = idp.properties(callTimeout);
        properties.setRetryPause(retryPause);
        return new ServiceTokenClient(properties, clock, failures::add);
    }

    private ServiceTokenClient client() {
        return client(Duration.ofSeconds(1), PAUSE);
    }

    private void idpAnswers(int status) {
        idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, status, "");
    }

    private void idpWorks() {
        idp.answer = (exchange, call) -> StubTokenServer.respond(exchange, 200, StubTokenServer.grant("token-" + call, 300));
    }

    private static long count(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("Service token not fetched")).count();
    }

    @Test
    @DisplayName("8 callers at once and a failing server: one call, one report, one ERROR line, and nobody gets a token")
    void queuedCallersDoNotFetch(CapturedOutput output) throws Exception {
        ServiceTokenClient client = client();
        idp.answer = (exchange, call) -> {
            StubTokenServer.pause(300);
            StubTokenServer.respond(exchange, 503, "");
        };
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Optional<String>>> all = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                all.add(pool.submit(() -> client.token(PLENTY)));
            }
            for (Future<Optional<String>> one : all) {
                assertThat(one.get(5, TimeUnit.SECONDS)).isEmpty();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(idp.calls).hasValue(1);
        assertThat(failures).containsExactly(FailureReason.UNAVAILABLE);
        assertThat(count(output)).isEqualTo(1);
    }

    @Test
    @DisplayName("during the pause nothing is asked, logged or reported; at its end a fetch works again")
    void pauseEnds(CapturedOutput output) {
        ServiceTokenClient client = client();
        idpAnswers(503);
        assertThat(client.token(PLENTY)).isEmpty();
        idpWorks();
        clock.advance(PAUSE.minusMillis(1));
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(idp.calls).hasValue(1);
        assertThat(failures).hasSize(1);
        assertThat(count(output)).isEqualTo(1);
        clock.advance(Duration.ofMillis(1));
        assertThat(client.token(PLENTY)).contains("token-2");
        // Back to 2 s after the failure: inside its pause, had the good fetch not ended it.
        clock.advance(Duration.ofSeconds(-3));
        client.refused("token-2");
        assertThat(client.token(PLENTY)).as("the old failure does not count any more").contains("token-3");
    }

    @Test
    @DisplayName("zero (the default): every call tries again")
    void off() {
        assertThat(new ServiceTokenProperties().getRetryPause()).isZero();
        ServiceTokenClient client = client(Duration.ofSeconds(1), Duration.ZERO);
        idpAnswers(503);
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(idp.calls).hasValue(2);
        assertThat(failures).hasSize(2);
    }

    @Test
    @DisplayName("cart-service's numbers (1 s per fetch, 1.5 s left) and a server that hangs: the pause starts")
    void hangingServer() {
        ServiceTokenClient client = client();
        idp.answer = (exchange, call) -> StubTokenServer.pause(3_000);
        assertThat(client.token(Duration.ofMillis(1_500))).isEmpty();
        long start = System.nanoTime();
        assertThat(client.token(Duration.ofMillis(1_500))).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
        assertThat(idp.calls).hasValue(1);
    }

    @Test
    @DisplayName("a caller with 300 ms left and a server that hangs: no pause for the others")
    void callersOwnTime() {
        ServiceTokenClient client = client();
        idp.answer = (exchange, call) -> StubTokenServer.pause(1_000);
        assertThat(client.token(Duration.ofMillis(300))).isEmpty();
        idpWorks();
        assertThat(client.token(PLENTY)).isPresent();
        assertThat(failures).containsExactly(FailureReason.UNAVAILABLE);
    }

    @ParameterizedTest(name = "{0} ms left: calls after it = {1}")
    @CsvSource({"300, 1", "1500, 0"})
    @DisplayName("a connection that stalls: a pause only when the caller's time was not the limit")
    void stalledConnect(long timeLeft, int laterCalls) throws Exception {
        List<Socket> filler = new ArrayList<>();
        // A full backlog: further connects get no answer (or, on some systems, a connection nobody serves).
        try (ServerSocket full = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            for (int i = 0; i < 4; i++) {
                Socket socket = new Socket();
                filler.add(socket);
                try {
                    socket.connect(full.getLocalSocketAddress(), 100);
                } catch (IOException e) {
                    break;
                }
            }
            ServiceTokenProperties properties = idp.properties(Duration.ofSeconds(1));
            properties.setUri("http://127.0.0.1:" + full.getLocalPort() + "/token");
            properties.setRetryPause(PAUSE);
            ServiceTokenClient client = new ServiceTokenClient(properties, clock, failures::add);
            assertThat(client.token(Duration.ofMillis(timeLeft))).isEmpty();
            assertThat(failures).containsExactly(FailureReason.UNAVAILABLE);
            client.token(Duration.ofMillis(200));
            assertThat(failures).as("a second report = a second try").hasSize(1 + laterCalls);
        } finally {
            for (Socket socket : filler) {
                socket.close();
            }
        }
    }

    @ParameterizedTest(name = "{0} ms left")
    @ValueSource(longs = {20_000, 500})
    @DisplayName("nobody listens: the pause starts, also for a caller with less than call-timeout left")
    void connectionRefused(long timeLeft) {
        ServiceTokenClient client = client();
        idp.close();
        assertThat(client.token(Duration.ofMillis(timeLeft))).isEmpty();
        assertThat(client.token(Duration.ofMillis(timeLeft))).isEmpty();
        assertThat(failures).containsExactly(FailureReason.UNAVAILABLE);
    }

    @Test
    @DisplayName("a quick 503 for a caller with less than call-timeout left: the pause starts")
    void quickErrorWithLittleTime() {
        ServiceTokenClient client = client();
        idpAnswers(503);
        assertThat(client.token(Duration.ofMillis(500))).isEmpty();
        assertThat(client.token(Duration.ofMillis(500))).isEmpty();
        assertThat(failures).containsExactly(FailureReason.UNAVAILABLE);
    }

    @Test
    @DisplayName("no time left: empty, nothing asked, no pause; with a held token, that token")
    void noTimeLeft() {
        ServiceTokenClient client = client();
        assertThat(client.token(Duration.ZERO)).isEmpty();
        assertThat(client.token(Duration.ofSeconds(-1))).isEmpty();
        assertThat(idp.calls).hasValue(0);
        assertThat(client.token(PLENTY)).contains("token-1");
        clock.advance(Duration.ofSeconds(280));
        assertThat(client.token(Duration.ZERO)).contains("token-1");
        assertThat(client.token(PLENTY)).as("it did not stop the renewal").contains("token-2");
    }

    @Test
    @DisplayName("an interrupted caller keeps its interrupt flag and does not start the pause")
    void interrupted() throws Exception {
        ServiceTokenClient client = client(Duration.ofSeconds(5), PAUSE);
        CountDownLatch asked = new CountDownLatch(1);
        idp.answer = (exchange, call) -> {
            asked.countDown();
            StubTokenServer.pause(3_000);
        };
        AtomicBoolean flag = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            client.token(PLENTY);
            flag.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        assertThat(asked.await(5, TimeUnit.SECONDS)).isTrue();
        caller.interrupt();
        caller.join(5_000);
        assertThat(flag).isTrue();
        assertThat(failures).containsExactly(FailureReason.INTERRUPTED);
        idpWorks();
        assertThat(client.token(PLENTY)).contains("token-2");
    }

    @Test
    @DisplayName("a held token is given out while the renewal fails; its own pause stays 5 s whatever retry-pause says")
    void heldTokenDuringThePause() {
        ServiceTokenClient client = client(Duration.ofSeconds(1), Duration.ofMinutes(1));
        client.token(PLENTY);
        idpAnswers(503);
        clock.advance(Duration.ofSeconds(275));
        assertThat(client.token(PLENTY)).contains("token-1");
        clock.advance(ServiceTokenClient.RENEWAL_PAUSE);
        idpWorks();
        assertThat(client.token(PLENTY)).contains("token-3");
    }

    @Test
    @DisplayName("a clock set back ends the pause instead of extending it")
    void clockSetBack() {
        ServiceTokenClient client = client();
        idpAnswers(503);
        assertThat(client.token(PLENTY)).isEmpty();
        idpWorks();
        clock.advance(Duration.ofHours(-1));
        assertThat(client.token(PLENTY)).contains("token-2");
    }

    @Test
    @DisplayName("refused: a token younger than retry-pause is kept, an older one dropped")
    void refusedYoungToken() {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        client.refused("token-1");
        assertThat(client.token(PLENTY)).contains("token-1");
        clock.advance(PAUSE);
        client.refused("token-1");
        assertThat(client.token(PLENTY)).contains("token-2");
        assertThat(idp.calls).hasValue(2);
    }

    @Test
    @DisplayName("refused, then a failed fetch: the pause starts")
    void refusedThenFailed() {
        ServiceTokenClient client = client();
        client.token(PLENTY);
        clock.advance(PAUSE);
        client.refused("token-1");
        idpAnswers(503);
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(idp.calls).hasValue(2);
    }

    @ParameterizedTest
    @CsvSource({"302, UNUSABLE_ANSWER", "204, UNUSABLE_ANSWER", "200, UNUSABLE_ANSWER", "400, REFUSED", "401, REFUSED",
            "408, UNAVAILABLE", "429, UNAVAILABLE", "500, UNAVAILABLE", "503, UNAVAILABLE"})
    @DisplayName("the reason by status (200: with an empty body); each starts the pause")
    void reasons(int status, FailureReason reason) {
        ServiceTokenClient client = client();
        idpAnswers(status);
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(client.token(PLENTY)).isEmpty();
        assertThat(failures).containsExactly(reason);
        assertThat(idp.calls).hasValue(1);
    }

    @Test
    @DisplayName("a listener that hangs does not hold up another caller; one that throws changes nothing")
    void listener(CapturedOutput output) throws Exception {
        CountDownLatch called = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServiceTokenClient client = new ServiceTokenClient(idp.properties(Duration.ofSeconds(1)), clock, reason -> {
            called.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("SECRET");
        });
        idpAnswers(503);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Optional<String>> failing = pool.submit(() -> client.token(PLENTY));
            assertThat(called.await(5, TimeUnit.SECONDS)).isTrue();
            idpWorks();
            assertThat(client.token(Duration.ofSeconds(1))).contains("token-2");
            release.countDown();
            assertThat(failing.get(5, TimeUnit.SECONDS)).as("the token the other caller got").contains("token-2");
        } finally {
            pool.shutdownNow();
        }
        assertThat(output.getAll()).contains("listener failed (IllegalStateException)").doesNotContain("SECRET");
    }
}
