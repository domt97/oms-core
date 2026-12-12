package com.dotran.oms.core.security;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** A local JWKS endpoint (JDK HttpServer) and token signing for the security tests. */
final class TestKeyServer implements AutoCloseable {

    enum Mode { UP, DOWN, STALL }

    static final String ISSUER = "http://localhost:8180/realms/oms";

    private final HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private volatile Mode mode = Mode.UP;
    private volatile List<JWK> published;

    TestKeyServer(RSAKey... keys) throws IOException {
        this.published = List.of(keys);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "test-jwks");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/certs", exchange -> {
            requests.incrementAndGet();
            switch (mode) {
                case DOWN -> {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                }
                case STALL -> {
                    exchange.sendResponseHeaders(200, 0);
                    OutputStream out = exchange.getResponseBody();
                    try {
                        for (int i = 0; i < 30; i++) {
                            out.write(' ');
                            out.flush();
                            Thread.sleep(500);
                        }
                    } catch (InterruptedException | IOException e) {
                        // client gave up
                    }
                    exchange.close();
                }
                default -> {
                    byte[] body = new JWKSet(published).toPublicJWKSet().toString().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                }
            }
        });
        server.start();
    }

    String jwkSetUri() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/certs";
    }

    void mode(Mode mode) {
        this.mode = mode;
    }

    void publish(RSAKey... keys) {
        this.published = List.of(keys);
    }

    int requests() {
        return requests.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /** A valid user token for /v1 (audience oms-api) unless changed. */
    static JWTClaimsSet.Builder userClaims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience("oms-api")
                .subject(UUID.randomUUID().toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("azp", "oms-gateway")
                .claim("realm_access", Map.of("roles", List.of()));
    }

    /** A valid service token for /internal (audience oms-internal). */
    static JWTClaimsSet.Builder serviceClaims() {
        return userClaims().audience("oms-internal").subject("service-account-order-service").claim("azp", "order-service");
    }

    static String sign(RSAKey key, JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
                    .type(JOSEObjectType.JWT).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
