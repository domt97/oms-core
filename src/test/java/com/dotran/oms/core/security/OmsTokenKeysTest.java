package com.dotran.oms.core.security;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("OmsTokenKeys")
class OmsTokenKeysTest {

    private static RSAKey k1;
    private static RSAKey k2;

    /** Fake monotonic time in nanoseconds. */
    private final AtomicLong now = new AtomicLong(1_000_000_000_000L);
    private final AtomicInteger fetches = new AtomicInteger();
    /** What the next fetch does: return a key set or throw. */
    private final AtomicReference<OmsTokenKeys.KeyFetcher> behaviour = new AtomicReference<>();
    private final List<CountDownLatch> toRelease = new ArrayList<>();
    private ExecutorService pool;

    @BeforeAll
    static void generateKeys() throws Exception {
        k1 = new RSAKeyGenerator(2048).keyID("k1").keyUse(KeyUse.SIGNATURE).generate();
        k2 = new RSAKeyGenerator(2048).keyID("k2").generate();
    }

    @AfterEach
    void cleanup() throws Exception {
        toRelease.forEach(CountDownLatch::countDown);
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private OmsTokenKeys keys(Consumer<OmsSecurityProperties> settings, boolean async) {
        OmsSecurityProperties props = new OmsSecurityProperties();
        props.setIssuerUri("http://localhost:8180/realms/oms");
        props.setJwkSetUri("http://localhost:8180/realms/oms/protocol/openid-connect/certs");
        props.setJwksRefreshWait(Duration.ofMillis(200));
        settings.accept(props);
        java.util.concurrent.Executor executor;
        if (async) {
            pool = Executors.newCachedThreadPool();
            executor = pool;
        } else {
            executor = Runnable::run;
        }
        OmsTokenKeys.KeyFetcher counting = () -> {
            fetches.incrementAndGet();
            return behaviour.get().fetch();
        };
        return new OmsTokenKeys(counting, executor, now::get, "localhost", props);
    }

    private OmsTokenKeys keys() {
        return keys(p -> { }, false);
    }

    private void serve(JWK... jwks) {
        behaviour.set(() -> new JWKSet(List.of(jwks)));
    }

    private void fail(Exception e) {
        behaviour.set(() -> { throw e; });
    }

    private CountDownLatch block(JWK... jwks) {
        CountDownLatch latch = new CountDownLatch(1);
        toRelease.add(latch);
        behaviour.set(() -> {
            latch.await();
            return new JWKSet(List.of(jwks));
        });
        return latch;
    }

    private void advance(Duration d) {
        now.addAndGet(d.toNanos());
    }

    private static JWKSelector kid(String id) {
        return new JWKSelector(new JWKMatcher.Builder().keyID(id).build());
    }

    private static List<String> ids(List<JWK> keys) {
        return keys.stream().map(JWK::getKeyID).toList();
    }

    // ---- tests ---------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("first use fetches once; a fresh cache answers without fetching; only public keys are kept")
    void coldThenWarm() throws Exception {
        OmsTokenKeys keys = keys();
        serve(k1);

        assertThat(ids(keys.get(kid("k1"), null))).containsExactly("k1");
        advance(Duration.ofMinutes(4));
        List<JWK> again = keys.get(kid("k1"), null);

        assertThat(ids(again)).containsExactly("k1");
        assertThat(again.get(0).isPrivate()).isFalse();
        assertThat(fetches).hasValue(1);
    }

    @Test
    @DisplayName("cold cache, fetch fails: no usable keys → KeysUnavailableException; no new fetch for 30 s")
    void coldFailure() throws Exception {
        OmsTokenKeys keys = keys();
        fail(new java.io.IOException("connection refused"));

        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
        advance(Duration.ofSeconds(10));
        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
        assertThat(fetches).hasValue(1);
        assertThat(keys.retryAfterSeconds()).isEqualTo(20);

        advance(Duration.ofSeconds(21));
        serve(k1);
        assertThat(keys.get(kid("k1"), null)).hasSize(1);
        assertThat(fetches).hasValue(2);
    }

    @Test
    @DisplayName("any exception from a fetch (also a RuntimeException) is a failed fetch, never another exception")
    void runtimeExceptionIsAFailedFetch() throws Exception {
        OmsTokenKeys keys = keys();
        fail(new IllegalStateException("bug"));

        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isExactlyInstanceOf(KeysUnavailableException.class);
    }

    @Test
    @DisplayName("unknown kid with keys loaded: one fetch at most per 30 s, otherwise an empty answer (→ 401)")
    void unknownKid() throws Exception {
        OmsTokenKeys keys = keys();
        serve(k1);
        keys.get(kid("k1"), null);

        advance(Duration.ofSeconds(1));
        for (int i = 0; i < 20; i++) {
            assertThat(keys.get(kid("bogus-" + i), null)).isEmpty();
        }
        assertThat(fetches).hasValue(1);

        advance(Duration.ofSeconds(30));
        assertThat(keys.get(kid("bogus"), null)).isEmpty();
        assertThat(fetches).hasValue(2);
    }

    @Test
    @DisplayName("key rotation: a new kid gets nothing until the next allowed fetch, then is found")
    void rotation() throws Exception {
        OmsTokenKeys keys = keys();
        serve(k1);
        keys.get(kid("k1"), null);
        serve(k1, k2);

        advance(Duration.ofSeconds(10));
        assertThat(keys.get(kid("k2"), null)).isEmpty();
        assertThat(fetches).hasValue(1);

        advance(Duration.ofSeconds(21));
        assertThat(ids(keys.get(kid("k2"), null))).containsExactly("k2");
        assertThat(fetches).hasValue(2);
    }

    @Test
    @DisplayName("one fetch per interval for any mix of causes: unknown-kid fetch, then a stale cache 10 s later")
    void mixedCauses() throws Exception {
        OmsTokenKeys keys = keys(p -> p.setJwksCacheTtl(Duration.ofSeconds(35)), false);
        serve(k1);
        keys.get(kid("k1"), null);

        advance(Duration.ofSeconds(31));
        fail(new java.io.IOException("down"));
        assertThat(keys.get(kid("bogus"), null)).isEmpty();
        assertThat(fetches).hasValue(2);

        advance(Duration.ofSeconds(10)); // 41 s after the load: stale, but the last attempt was 10 s ago
        assertThat(ids(keys.get(kid("k1"), null))).containsExactly("k1");
        assertThat(fetches).hasValue(2);
    }

    @Test
    @DisplayName("outage: stale keys stay in use until cache TTL + outage tolerance, then no usable keys")
    void outageTolerance() throws Exception {
        OmsTokenKeys keys = keys();
        serve(k1);
        keys.get(kid("k1"), null);
        fail(new java.io.IOException("down"));

        advance(Duration.ofMinutes(5).plusSeconds(1));
        assertThat(keys.get(kid("k1"), null)).hasSize(1);
        advance(Duration.ofMinutes(60).minusSeconds(2));
        assertThat(keys.get(kid("k1"), null)).hasSize(1);
        advance(Duration.ofSeconds(2));
        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
    }

    @Test
    @DisplayName("a key set with no RSA signing key (only use=enc, or EC) is a failed fetch: old keys stay, cold stays unavailable")
    void noSigningKeyIsAFailure() throws Exception {
        RSAKey enc = new RSAKeyGenerator(2048).keyID("e1").keyUse(KeyUse.ENCRYPTION).generate();
        JWK ec = new com.nimbusds.jose.jwk.gen.ECKeyGenerator(com.nimbusds.jose.jwk.Curve.P_256).keyID("ec").generate();

        OmsTokenKeys cold = keys();
        serve(enc, ec);
        assertThatThrownBy(() -> cold.get(kid("e1"), null)).isInstanceOf(KeysUnavailableException.class);

        OmsTokenKeys warm = keys();
        serve(k1);
        warm.get(kid("k1"), null);
        serve(enc);
        advance(Duration.ofMinutes(6));
        assertThat(ids(warm.get(kid("k1"), null))).containsExactly("k1");
        assertThat(OmsTokenKeys.signingKeys(new JWKSet(List.of(enc, ec, k1))).getKeys()).extracting(JWK::getKeyID)
                .containsExactly("k1");
    }

    @Test
    @DisplayName("20 concurrent callers on a cold cache: exactly one fetch, all get the keys")
    void concurrentColdStart() throws Exception {
        OmsTokenKeys keys = keys(p -> p.setJwksRefreshWait(Duration.ofSeconds(5)), true);
        CountDownLatch release = block(k1);
        ExecutorService callers = Executors.newFixedThreadPool(20);
        CountDownLatch started = new CountDownLatch(20);
        try {
            List<Future<List<JWK>>> results = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                results.add(callers.submit(() -> {
                    started.countDown();
                    return keys.get(kid("k1"), null);
                }));
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200); // let every caller reach the wait
            release.countDown();
            for (Future<List<JWK>> result : results) {
                assertThat(ids(result.get(5, TimeUnit.SECONDS))).containsExactly("k1");
            }
            assertThat(fetches).hasValue(1);
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    @DisplayName("a hanging fetch: cold callers give up after refreshWait; callers with stale keys never wait")
    void hangingFetch() throws Exception {
        OmsTokenKeys cold = keys(p -> { }, true);
        block(k1);
        long start = System.nanoTime();
        assertThatThrownBy(() -> cold.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));

        // A second instance with keys loaded, then every later fetch hangs.
        OmsTokenKeys staleOwner = keys(p -> { }, true);
        serve(k1);
        assertThat(staleOwner.get(kid("k1"), null)).hasSize(1);
        block(k1); // every later fetch hangs
        advance(Duration.ofMinutes(6));
        long staleStart = System.nanoTime();
        assertThat(staleOwner.get(kid("k1"), null)).hasSize(1);
        assertThat(staleOwner.get(kid("bogus"), null)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - staleStart)).isLessThan(Duration.ofMillis(150));
    }

    @Test
    @DisplayName("a fetch past its deadline is abandoned: a new one starts after the interval")
    void abandonedFetch() throws Exception {
        OmsTokenKeys keys = keys(p -> p.setJwksFetchDeadline(Duration.ofSeconds(3)), true);
        block(k1);
        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
        assertThat(fetches).hasValue(1);

        advance(Duration.ofSeconds(10)); // past the deadline, inside the interval
        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
        assertThat(fetches).hasValue(1);

        advance(Duration.ofSeconds(21));
        serve(k1);
        List<JWK> found = keys.get(kid("k1"), null);
        assertThat(ids(found)).containsExactly("k1");
        assertThat(fetches).hasValue(2);
    }

    @Test
    @DisplayName("interrupted while waiting: the interrupt flag is kept and the caller gets KeysUnavailableException")
    void interrupted() throws Exception {
        OmsTokenKeys keys = keys(p -> p.setJwksRefreshWait(Duration.ofSeconds(5)), true);
        block(k1);

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("a ticker going backwards never blocks fetching")
    void tickerBackwards() throws Exception {
        OmsTokenKeys keys = keys();
        serve(k1);
        keys.get(kid("k1"), null);

        now.addAndGet(-Duration.ofMinutes(10).toNanos());
        serve(k1, k2);
        assertThat(ids(keys.get(kid("k2"), null))).containsExactly("k2");
        assertThat(fetches).hasValue(2);
    }

    @Test
    @DisplayName("keysAge and retryAfterSeconds")
    void reporting() throws Exception {
        OmsTokenKeys keys = keys();
        assertThat(keys.keysAge()).isEmpty();
        assertThat(keys.retryAfterSeconds()).isEqualTo(1);

        serve(k1);
        keys.get(kid("k1"), null);
        advance(Duration.ofSeconds(12));

        assertThat(keys.keysAge()).contains(Duration.ofSeconds(12));
        assertThat(keys.retryAfterSeconds()).isEqualTo(18);
        advance(Duration.ofSeconds(40));
        assertThat(keys.retryAfterSeconds()).isEqualTo(1);
    }

    @Test
    @DisplayName("consecutive fetch failures count up, also on a cold instance, and reset on success")
    void failureCounter() throws Exception {
        OmsTokenKeys keys = keys();
        fail(new java.io.IOException("down"));
        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
        assertThat(keys.consecutiveFetchFailures()).isEqualTo(1);
        assertThat(keys.keysAge()).isEmpty();

        advance(Duration.ofSeconds(31));
        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);
        assertThat(keys.consecutiveFetchFailures()).isEqualTo(2);

        advance(Duration.ofSeconds(31));
        serve(k1);
        keys.get(kid("k1"), null);
        assertThat(keys.consecutiveFetchFailures()).isZero();
    }

    @Test
    @DisplayName("a late, abandoned fetch never replaces keys from a newer fetch")
    void lateFetchDoesNotOverwrite() throws Exception {
        OmsTokenKeys keys = keys(p -> p.setJwksFetchDeadline(Duration.ofSeconds(3)), true);
        CountDownLatch first = block(k1);
        assertThatThrownBy(() -> keys.get(kid("k1"), null)).isInstanceOf(KeysUnavailableException.class);

        advance(Duration.ofSeconds(31)); // attempt 1 is past its deadline and abandoned
        behaviour.set(() -> new JWKSet(List.of(k2)));
        assertThat(ids(keys.get(kid("k2"), null))).containsExactly("k2");

        first.countDown(); // attempt 1 now finishes with the old key set
        Thread.sleep(200);
        assertThat(ids(keys.get(kid("k2"), null))).containsExactly("k2");
        assertThat(keys.get(kid("k1"), null)).isEmpty();
    }

    @Test
    @DisplayName("the real fetch pool full (two hanging fetches): a third is rejected as a failed fetch, never another exception")
    void fetchPoolFull() throws Exception {
        OmsSecurityProperties props = new OmsSecurityProperties();
        props.setIssuerUri("http://localhost:8180/realms/oms");
        props.setJwkSetUri("http://localhost:8180/realms/oms/protocol/openid-connect/certs");
        props.setJwksRefreshWait(Duration.ofMillis(100));
        CountDownLatch hang = new CountDownLatch(1);
        toRelease.add(hang);
        OmsTokenKeys keys = new OmsTokenKeys(() -> {
            fetches.incrementAndGet();
            hang.await();
            return new JWKSet(List.of(k1));
        }, OmsTokenKeys.fetchExecutor(), now::get, "localhost", props);

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> keys.get(kid("k1"), null)).isExactlyInstanceOf(KeysUnavailableException.class);
            advance(Duration.ofSeconds(31)); // past the deadline and the interval: the next call starts a new fetch
        }
        Thread.sleep(100);
        assertThat(fetches).hasValue(2);
        assertThat(keys.consecutiveFetchFailures()).isEqualTo(1);
    }

    @Test
    @DisplayName("50 threads with unknown kids at once after the interval, time moving on every read: exactly one fetch")
    void unknownKidFlood() throws Exception {
        OmsSecurityProperties props = new OmsSecurityProperties();
        props.setIssuerUri("http://localhost:8180/realms/oms");
        props.setJwkSetUri("http://localhost:8180/realms/oms/protocol/openid-connect/certs");
        serve(k1);
        // A ticker that moves forward on every read, and fetches that finish inside the lock (synchronous executor):
        // a time read before taking the lock would be older than the last attempt and start extra fetches.
        OmsTokenKeys keys = new OmsTokenKeys(() -> {
            fetches.incrementAndGet();
            return behaviour.get().fetch();
        }, Runnable::run, () -> now.addAndGet(1_000), "localhost", props);
        keys.get(kid("k1"), null);
        advance(Duration.ofSeconds(31));
        fetches.set(0);
        ExecutorService callers = Executors.newFixedThreadPool(50);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<List<JWK>>> results = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                int n = i;
                results.add(callers.submit(() -> {
                    go.await();
                    return keys.get(kid("bogus-" + n), null);
                }));
            }
            go.countDown();
            for (Future<List<JWK>> result : results) {
                assertThat(result.get(5, TimeUnit.SECONDS)).isEmpty();
            }
            assertThat(fetches).hasValue(1);
        } finally {
            callers.shutdownNow();
        }
    }
}
