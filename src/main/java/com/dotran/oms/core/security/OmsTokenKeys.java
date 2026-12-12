package com.dotran.oms.core.security;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyType;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import lombok.extern.slf4j.Slf4j;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * The identity provider's signing keys, one instance per service, shared by every chain (built by
 * {@link OmsSecurity.Builder#build()}). Written for nimbus-jose-jwt 9.24, which has no rate limit or outage tolerance.
 * <ul>
 *   <li>Keys are fetched on a background thread, at most once per {@code jwksRefreshMinInterval} whatever the cause
 *   (first use, stale cache, unknown key id), each fetch bounded by {@code jwksFetchDeadline}.</li>
 *   <li>A request waits for a fetch (at most {@code jwksRefreshWait}) only when no usable key exists. A request
 *   with usable keys never waits.</li>
 *   <li>Keys stay usable for {@code jwksCacheTtl + jwksOutageTolerance} after the last successful fetch.</li>
 *   <li>With usable keys, an unknown key id finds no key, so the token is rejected (401). Without any usable key,
 *   {@link #get} throws {@link KeysUnavailableException} (503). It throws nothing else.</li>
 * </ul>
 * Rotation: a token signed with a key this instance has not fetched yet gets 401 until the next allowed fetch, so add a
 * new key in Keycloak at lower priority first and raise it only after {@code jwksCacheTtl + jwksRefreshMinInterval}
 * (README, Security).
 */
@Slf4j
final class OmsTokenKeys implements JWKSource<SecurityContext> {

    /** Loads the whole key set; any exception is a failed fetch. */
    @FunctionalInterface
    interface KeyFetcher {
        JWKSet fetch() throws Exception;
    }

    /** {@code attempt}: the number of the fetch that loaded it, so a late fetch never replaces a newer one. */
    private record Snapshot(JWKSet keys, long attempt, long loadedAtNanos) { }

    private static final int MAX_KEY_SET_BYTES = 50 * 1024;

    private final KeyFetcher fetcher;
    private final Executor executor;
    private final LongSupplier ticker;
    private final String host;
    private final long ttl;
    private final long usableFor;
    private final long minInterval;
    private final long refreshWait;
    private final long fetchDeadline;

    private volatile Snapshot snapshot;

    /** Guards the fields below; never held during I/O or while waiting. */
    private final ReentrantLock lock = new ReentrantLock();
    private boolean attempted;
    private long lastAttemptNanos;
    private long attempts;
    private CompletableFuture<Void> inFlight;

    /** Failed fetches since the last successful one. */
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private long inFlightStartedNanos;

    static OmsTokenKeys create(OmsSecurityProperties props) {
        props.validate();
        URL url = toUrl(props.getJwkSetUri());
        DeadlineResourceRetriever retriever = new DeadlineResourceRetriever(props.getJwksConnectTimeout(),
                props.getJwksReadTimeout(), props.getJwksFetchDeadline(), MAX_KEY_SET_BYTES);
        return new OmsTokenKeys(() -> JWKSet.parse(retriever.fetch(url)), fetchExecutor(), System::nanoTime,
                url.getHost(), props);
    }

    OmsTokenKeys(KeyFetcher fetcher, Executor executor, LongSupplier ticker, String host,
                 OmsSecurityProperties props) {
        props.validate();
        this.fetcher = fetcher;
        this.executor = executor;
        this.ticker = ticker;
        this.host = host;
        this.ttl = props.getJwksCacheTtl().toNanos();
        this.usableFor = props.getJwksCacheTtl().plus(props.getJwksOutageTolerance()).toNanos();
        this.minInterval = props.getJwksRefreshMinInterval().toNanos();
        this.refreshWait = props.getJwksRefreshWait().toNanos();
        this.fetchDeadline = props.getJwksFetchDeadline().toNanos();
    }

    @Override
    public List<JWK> get(JWKSelector selector, SecurityContext context) throws KeysUnavailableException {
        Snapshot snap = snapshot;
        long now = ticker.getAsLong();
        if (snap != null && now - snap.loadedAtNanos() < ttl) {
            List<JWK> matches = selector.select(snap.keys());
            if (!matches.isEmpty()) {
                return matches;
            }
        }
        CompletableFuture<Void> fetch = startFetchIfAllowed();
        if (fetch != null && !usable(snapshot, ticker.getAsLong())) {
            waitFor(fetch);
        }
        snap = snapshot;
        if (usable(snap, ticker.getAsLong())) {
            return selector.select(snap.keys());
        }
        throw new KeysUnavailableException();
    }

    /** Time since the last successful fetch; empty before the first one. For a {@code security.jwks.age} gauge. */
    Optional<Duration> keysAge() {
        Snapshot snap = snapshot;
        return snap == null ? Optional.empty()
                : Optional.of(Duration.ofNanos(Math.max(0, ticker.getAsLong() - snap.loadedAtNanos())));
    }

    /** Failed fetches since the last successful one (0 after a success). For an alert: the identity provider fails. */
    int consecutiveFetchFailures() {
        return consecutiveFailures.get();
    }

    /** Seconds until a new fetch may start (at least 1): the {@code Retry-After} of a 503. */
    long retryAfterSeconds() {
        lock.lock();
        try {
            if (!attempted) {
                return 1;
            }
            long remaining = minInterval - (ticker.getAsLong() - lastAttemptNanos);
            return Math.max(1, (long) Math.ceil(remaining / 1_000_000_000d));
        } finally {
            lock.unlock();
        }
    }

    private boolean usable(Snapshot snap, long now) {
        return snap != null && now - snap.loadedAtNanos() < usableFor;
    }

    /** Starts a fetch when one is allowed. Time is read under the lock, so a caller that waited never acts on an old time. */
    CompletableFuture<Void> startFetchIfAllowed() {
        lock.lock();
        try {
            long now = ticker.getAsLong();
            if (inFlight != null && (inFlight.isDone() || now - inFlightStartedNanos >= fetchDeadline)) {
                inFlight = null; // finished, or abandoned at its deadline: a late success is still installed
            }
            long sinceLast = now - lastAttemptNanos;
            // A negative elapsed time (ticker went backwards) counts as long ago, so it never blocks fetches.
            if (inFlight == null && (!attempted || sinceLast >= minInterval || sinceLast < 0)) {
                attempted = true;
                lastAttemptNanos = now;
                inFlightStartedNanos = now;
                long attempt = ++attempts;
                try {
                    inFlight = CompletableFuture.runAsync(() -> fetch(attempt), executor);
                } catch (RejectedExecutionException e) {
                    consecutiveFailures.incrementAndGet();
                    log.warn("Signing keys from {} not fetched: no fetch thread free", host);
                    inFlight = null;
                }
            }
            return inFlight;
        } finally {
            lock.unlock();
        }
    }

    private void fetch(long attempt) {
        try {
            JWKSet keys = signingKeys(fetcher.fetch());
            if (keys.getKeys().isEmpty()) {
                consecutiveFailures.incrementAndGet();
                log.warn("Signing keys from {} not loaded: the key set has no RSA signing key", host);
                return;
            }
            if (install(new Snapshot(keys, attempt, ticker.getAsLong()))) {
                consecutiveFailures.set(0); // only a fetch whose keys are now in use ends a failure streak
            }
        } catch (Exception e) {
            consecutiveFailures.incrementAndGet();
            // Never the response body or the message: only where and what kind of failure.
            log.warn("Signing keys from {} not loaded: {}", host, e.getClass().getSimpleName());
        }
    }

    /** Installs {@code fresh} unless a newer fetch already did; true when it was installed. */
    private boolean install(Snapshot fresh) {
        lock.lock();
        try {
            Snapshot current = snapshot;
            if (current == null || fresh.attempt() > current.attempt()) {
                snapshot = fresh; // a late, abandoned fetch never replaces keys from a newer one
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    private void waitFor(CompletableFuture<Void> fetch) {
        try {
            fetch.get(refreshWait, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException | CancellationException e) {
            // go on with whatever keys exist
        }
    }

    static JWKSet signingKeys(JWKSet set) {
        List<JWK> keys = set.getKeys().stream()
                .filter(key -> KeyType.RSA.equals(key.getKeyType()))
                .filter(key -> key.getKeyUse() == null || KeyUse.SIGNATURE.equals(key.getKeyUse()))
                .map(JWK::toPublicJWK)
                .toList();
        return new JWKSet(keys);
    }

    private static URL toUrl(String uri) {
        try {
            return URI.create(uri).toURL();
        } catch (MalformedURLException | IllegalArgumentException e) {
            throw OmsSecurityProperties.invalid("jwkSetUri is not a URL");
        }
    }

    static Executor fetchExecutor() {
        AtomicInteger count = new AtomicInteger();
        ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 2, 60, TimeUnit.SECONDS, new SynchronousQueue<>(),
                task -> {
                    Thread thread = new Thread(task, "oms-jwks-fetch-" + count.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        return executor;
    }
}
