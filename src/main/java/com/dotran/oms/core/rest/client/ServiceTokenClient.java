package com.dotran.oms.core.rest.client;

import com.dotran.oms.core.rest.client.ServiceTokenFailureListener.FailureReason;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A service's own token for other services' {@code /internal} paths (ADR 0008): the client-credentials grant of the
 * identity provider, audience {@code oms-internal}. Fetched when a call needs it and kept in memory until it ends.
 * Not a Spring bean: a service that needs it declares one instance (README, <i>Service token</i>). Thread-safe.
 * <ul>
 *   <li>From {@link #RENEW_BEFORE} before the end a caller renews it. While the held token is valid nobody waits for
 *       another caller's renewal, and after a failed one the next is tried {@link #RENEWAL_PAUSE} later, so a slow
 *       identity provider cannot use up the time of the calls the token is for.</li>
 *   <li>Without a valid token one caller fetches and the others wait for it, never longer than their time left. After a
 *       failed fetch nobody asks again for {@code retry-pause} (zero: the next caller does), also not those who waited;
 *       unless the caller's own time or an interrupt ended the fetch.</li>
 *   <li>A fetch ends after {@code call-timeout} as a whole, body included: the JDK {@link HttpClient} call is cancelled
 *       (a blocking {@code HttpURLConnection} read could only be limited per read).</li>
 * </ul>
 * The secret travels in the Basic header, never in a body. Nothing here logs a header, a body or an exception message.
 */
@Slf4j
public final class ServiceTokenClient {

    static final Duration RENEW_BEFORE = Duration.ofSeconds(30);
    static final Duration RENEWAL_PAUSE = Duration.ofSeconds(5);

    /** Bounds the caller's time and a token's life, so that no value, however large, overflows. */
    private static final Duration ONE_DAY = Duration.ofDays(1);
    /** The JDK client's timer runs on another clock than ours: a failure this close to the limit was the limit. */
    private static final Duration TIMER_TOLERANCE = Duration.ofMillis(50);

    private static final ObjectMapper JSON = new ObjectMapper();

    private record Held(String token, Instant fetchedAt, Instant expiresAt) {

        private boolean validAt(Instant now) {
            return now.isBefore(expiresAt);
        }

        private boolean freshAt(Instant now) {
            return now.isBefore(expiresAt.minus(RENEW_BEFORE));
        }

        @Override
        public String toString() {
            return "Held[redacted]";
        }
    }

    /**
     * How a fetch failed, for the log, the listener and the pause.
     *
     * @param callersTime the caller's time ended it, not the identity provider: says nothing about the next fetch
     */
    private record Failure(FailureReason reason, String why, boolean callersTime) {
    }

    private final Clock clock;
    private final ServiceTokenFailureListener listener;
    private final HttpClient http;
    private final URI uri;
    private final String authorization;
    private final Duration callTimeout;
    private final Duration retryPause;

    private final AtomicReference<Held> held = new AtomicReference<>();
    private final ReentrantLock fetching = new ReentrantLock();
    private volatile Instant noRenewalBefore = Instant.MIN;
    /** When the last fetch without a held token failed; null: no pause. */
    private volatile Instant failedAt;

    /** @throws IllegalStateException on a missing or wrong setting; the message names it, never a value */
    public ServiceTokenClient(ServiceTokenProperties properties, Clock clock, ServiceTokenFailureListener listener) {
        requireNoJdkClientLogging(System.getProperties());
        properties.validate();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.uri = URI.create(properties.getUri());
        this.callTimeout = properties.getCallTimeout();
        this.retryPause = properties.getRetryPause();
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY) // the secret goes to the identity provider only
                .connectTimeout(properties.getConnectTimeout()).build();
        // Both parts form-encoded before Base64 (RFC 6749, 2.3.1); Spring's setBasicAuth does not do that.
        this.authorization = "Basic " + Base64.getEncoder().encodeToString((encode(properties.getClientId()) + ":"
                + encode(properties.getClientSecret())).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Fails the startup when the JDK HTTP client's own logging is switched on: it logs headers past logback, so no logger
     * level can stop it.
     */
    static void requireNoJdkClientLogging(Properties system) {
        for (String property : new String[]{"jdk.httpclient.HttpClient.log", "jdk.internal.httpclient.debug"}) {
            if (system.getProperty(property) != null) {
                throw new IllegalStateException("System property " + property
                        + " must not be set in a service that fetches a service token");
            }
        }
    }

    /**
     * A token that is valid now, or empty when none could be had. Never throws for a failed fetch.
     *
     * @param timeLeft no wait and no fetch lasts longer; zero or less gives the held token or empty
     */
    public Optional<String> token(Duration timeLeft) {
        return heldOrFetched(timeLeft.compareTo(ONE_DAY) > 0 ? ONE_DAY : timeLeft);
    }

    private Optional<String> heldOrFetched(Duration timeLeft) {
        Instant now = clock.instant();
        Held current = held.get();
        if (current == null || !current.validAt(now)) {
            return firstToken(timeLeft);
        }
        if (current.freshAt(now) || now.isBefore(noRenewalBefore) || !fetching.tryLock()) {
            return Optional.of(current.token());
        }
        Failure failure = null;
        try {
            Held latest = held.get();
            if (latest != null && !latest.freshAt(clock.instant())) {
                // Half the time at most: the call this token is for needs the rest.
                Duration half = timeLeft.dividedBy(2);
                if (half.toMillis() >= 1) {
                    failure = fetch(half);
                    if (failure != null) {
                        noRenewalBefore = clock.instant().plus(RENEWAL_PAUSE);
                    }
                }
            }
        } finally {
            fetching.unlock();
        }
        report(failure);
        return valid();
    }

    /**
     * A service answered 401 to this token: it is not used again, unless it was fetched less than {@code retry-pause}
     * ago (a newer one would not be accepted either): {@link #token} then answers the same token, so repeat the call only
     * when it differs. One that has replaced it meanwhile stays.
     */
    public void refused(String token) {
        Held now = held.get();
        if (now != null && now.token().equals(token) && !within(now.fetchedAt())) {
            held.compareAndSet(now, null);
        }
    }

    private Optional<String> firstToken(Duration timeLeft) {
        if (paused()) {
            return valid();
        }
        long deadline = System.nanoTime() + timeLeft.toNanos();
        try {
            if (!fetching.tryLock(timeLeft.toNanos(), TimeUnit.NANOSECONDS)) {
                return valid();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        Failure failure = null;
        try {
            Duration left = Duration.ofNanos(deadline - System.nanoTime());
            // Again under the lock: the caller waited for may have got a token, or failed.
            if (valid().isEmpty() && !paused() && left.toMillis() >= 1) {
                failure = fetch(left);
                failedAt = failure != null && !failure.callersTime() ? clock.instant() : null;
            }
        } finally {
            fetching.unlock();
        }
        report(failure);
        return valid();
    }

    private Optional<String> valid() {
        Held now = held.get();
        return now != null && now.validAt(clock.instant()) ? Optional.of(now.token()) : Optional.empty();
    }

    private boolean paused() {
        Instant start = failedAt;
        return start != null && within(start);
    }

    /** Less than {@code retry-pause} since then. A clock set back ends the pause instead of extending it. */
    private boolean within(Instant start) {
        Duration elapsed = Duration.between(start, clock.instant());
        return !elapsed.isNegative() && elapsed.compareTo(retryPause) < 0;
    }

    /** Replaces the held token and answers null, or leaves it as it is and says why. */
    private Failure fetch(Duration timeLeft) {
        boolean shortened = timeLeft.compareTo(callTimeout) < 0;
        Duration limit = shortened ? timeLeft : callTimeout;
        Instant asked = clock.instant();
        long started = System.nanoTime();
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(
                HttpRequest.newBuilder(uri).timeout(limit)
                        .header("Authorization", authorization).header("Accept", "application/json")
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        try {
            HttpResponse<byte[]> answer = call.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            if (answer.statusCode() != 200) {
                return new Failure(reasonOf(answer.statusCode()), "HTTP " + answer.statusCode(), false);
            }
            JsonNode body = JSON.readTree(answer.body());
            String token = body.path("access_token").asText("");
            long seconds = body.path("expires_in").asLong(0);
            if (token.isBlank() || seconds <= 0) {
                return new Failure(FailureReason.UNUSABLE_ANSWER, "an answer without a usable token", false);
            }
            held.set(new Held(token, clock.instant(), asked.plusSeconds(Math.min(seconds, ONE_DAY.toSeconds()))));
            return null;
        } catch (TimeoutException e) {
            call.cancel(true);
            return new Failure(FailureReason.UNAVAILABLE, "no answer in time", shortened);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            return new Failure(FailureReason.INTERRUPTED, "interrupted", true);
        } catch (ExecutionException e) {
            // The client's own timer may be the first to end it, under several exception types: the time used decides.
            boolean outOfTime = System.nanoTime() - started >= limit.minus(TIMER_TOLERANCE).toNanos();
            return new Failure(FailureReason.UNAVAILABLE, e.getCause().getClass().getSimpleName(),
                    shortened && outOfTime);
        } catch (IOException e) {
            // The message of a JSON error quotes the answer.
            return new Failure(FailureReason.UNUSABLE_ANSWER, "an answer that is not JSON", false);
        }
    }

    private static FailureReason reasonOf(int status) {
        if (status == 408 || status == 429 || status >= 500) {
            return FailureReason.UNAVAILABLE;
        }
        return status >= 400 ? FailureReason.REFUSED : FailureReason.UNUSABLE_ANSWER;
    }

    /** Outside the lock: a slow listener must not hold up the other callers. */
    private void report(Failure failure) {
        if (failure == null) {
            return;
        }
        log.error("Service token not fetched ({}); a valid one is held: {}", failure.why(), valid().isPresent());
        try {
            listener.failed(failure.reason());
        } catch (RuntimeException e) {
            log.warn("The service token failure listener failed ({})", e.getClass().getSimpleName());
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
