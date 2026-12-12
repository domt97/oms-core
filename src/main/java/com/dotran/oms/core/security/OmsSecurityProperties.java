package com.dotran.oms.core.security;

import lombok.Getter;
import lombok.Setter;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Settings of {@link OmsSecurity} (ADR 0008). Not bound by oms-core: the service declares
 * {@code @Bean @ConfigurationProperties("oms.security") OmsSecurityProperties}. {@link #validate()} runs when the
 * {@link OmsSecurity} is built, so a wrong value stops the service at startup.
 */
@Getter
@Setter
public class OmsSecurityProperties {

    public enum V1Mode {
        /** Every /v1 request needs a valid user token, except {@code anonymousPaths}. */
        ENFORCE,
        /** Requests without a token pass (anonymous); a token that is sent must be valid. Logged as a WARN at startup. */
        OPTIONAL
    }

    public enum InternalMode {
        /** Every /internal request needs a valid service token. */
        ENFORCE,
        /** Requests without a token pass; a token that is sent must be valid. Logged as a WARN at startup. */
        OPEN
    }

    /** One rule of {@code rolePaths}: the realm role (and, when set, the client {@code azp}) a path needs. */
    @Getter
    @Setter
    public static class RolePath {
        /** HTTP method, or empty for any. */
        private String method;
        private String pattern;
        private String role;
        /** When set, the token's {@code azp} must be this client (e.g. {@code oms-admin}). */
        private String client;
    }

    /** Must equal the token's {@code iss} exactly, e.g. {@code http://localhost:8180/realms/oms}. */
    private String issuerUri;
    /** Where the signing keys are, e.g. {@code http://localhost:8180/realms/oms/protocol/openid-connect/certs}. */
    private String jwkSetUri;

    private V1Mode v1Mode = V1Mode.ENFORCE;
    private InternalMode internalMode = InternalMode.ENFORCE;

    /** /v1 Ant patterns open without a token in every mode, e.g. {@code GET /v1/store/stores/**}: "GET /v1/...". */
    private List<String> anonymousPaths = new ArrayList<>();
    /** /v1 Ant patterns that need a user token in every mode (also OPTIONAL). */
    private List<String> authenticatedPaths = new ArrayList<>();
    private List<RolePath> rolePaths = new ArrayList<>();

    /** Dotted path of the roles claim. */
    private String rolesClaim = "realm_access.roles";
    /** OpenAPI docs and Swagger UI without a token; local development only. */
    private boolean publicDocs = false;
    /** Ant patterns outside /v1 and /internal open without a token (e.g. a health path). */
    private List<String> otherPermitPaths = new ArrayList<>();

    private String userAudience = "oms-api";
    private String serviceAudience = "oms-internal";

    private Duration jwksConnectTimeout = Duration.ofSeconds(1);
    private Duration jwksReadTimeout = Duration.ofSeconds(2);
    /** At most one key fetch per this interval, whatever the cause (cold start, stale cache, unknown kid). */
    private Duration jwksRefreshMinInterval = Duration.ofSeconds(30);
    /** How long a request waits for another request's key fetch. */
    private Duration jwksRefreshWait = Duration.ofSeconds(3);
    /** The longest one key download may take, connect and read together (DNS lookup excluded). */
    private Duration jwksFetchDeadline = Duration.ofSeconds(3);
    private Duration jwksCacheTtl = Duration.ofMinutes(5);
    /** How long the last keys stay in use after the cache expired while the identity provider cannot be reached. */
    private Duration jwksOutageTolerance = Duration.ofHours(1);

    /** Fails with a message that names the property. */
    public void validate() {
        requireUri("issuerUri", issuerUri);
        requireUri("jwkSetUri", jwkSetUri);
        require(v1Mode != null, "v1Mode is required");
        require(internalMode != null, "internalMode is required");
        require(rolesClaim != null && !rolesClaim.isBlank(), "rolesClaim is required");
        require(notBlank(userAudience) && notBlank(serviceAudience), "userAudience and serviceAudience are required");
        require(!userAudience.equals(serviceAudience), "userAudience and serviceAudience must differ");
        list(anonymousPaths).forEach(p -> requireV1("anonymousPaths", MethodPattern.parse(p).pattern()));
        list(authenticatedPaths).forEach(p -> requireV1("authenticatedPaths", MethodPattern.parse(p).pattern()));
        for (RolePath rolePath : list(rolePaths)) {
            require(rolePath != null && notBlank(rolePath.getRole()), "rolePaths: every entry needs a role");
            requireV1("rolePaths", rolePath.getPattern());
            if (notBlank(rolePath.getMethod())) {
                MethodPattern.method(rolePath.getMethod());
            }
        }
        list(otherPermitPaths).forEach(p -> {
            require(notBlank(p), "otherPermitPaths: empty pattern");
            require(!p.startsWith("/v1") && !p.startsWith("/internal"),
                    "otherPermitPaths: " + p + " is under /v1 or /internal (use anonymousPaths or internalMode)");
        });
        positive("jwksConnectTimeout", jwksConnectTimeout);
        positive("jwksReadTimeout", jwksReadTimeout);
        positive("jwksRefreshMinInterval", jwksRefreshMinInterval);
        positive("jwksRefreshWait", jwksRefreshWait);
        positive("jwksFetchDeadline", jwksFetchDeadline);
        positive("jwksCacheTtl", jwksCacheTtl);
        positive("jwksOutageTolerance", jwksOutageTolerance);
    }

    private static <T> List<T> list(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static void requireUri(String name, String value) {
        require(notBlank(value), name + " is required");
        try {
            URI uri = new URI(value);
            require(("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null,
                    name + " must be an http(s) URL");
        } catch (java.net.URISyntaxException e) {
            throw invalid(name + " is not a URL");
        }
    }

    private static void requireV1(String name, String pattern) {
        require(pattern != null && pattern.startsWith("/v1/"), name + ": " + pattern + " must start with /v1/");
    }

    private static void positive(String name, Duration value) {
        require(value != null && !value.isNegative() && !value.isZero(), name + " must be positive");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw invalid(message);
        }
    }

    static IllegalStateException invalid(String message) {
        return new IllegalStateException("Invalid oms.security: " + message);
    }
}
