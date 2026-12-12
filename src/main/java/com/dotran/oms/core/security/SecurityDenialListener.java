package com.dotran.oms.core.security;

/**
 * Told about every request the security chains turn away, e.g. to count {@code <service>.security.denied{reason}}
 * without oms-core depending on a metrics library. It gets the reason, the HTTP method and the path (no query string),
 * never the request or its headers, so it cannot see the token. Called inside a try/catch: an exception here is logged
 * and never changes the response.
 */
@FunctionalInterface
public interface SecurityDenialListener {

    SecurityDenialListener NONE = (reason, method, path) -> { };

    void denied(DenialReason reason, String method, String path);

    enum DenialReason {
        /** No bearer token on a path that needs one (401). */
        MISSING_TOKEN,
        /** A token that is malformed, expired, wrongly signed, for another audience... (401). */
        INVALID_TOKEN,
        /** A valid token without the role or client the path needs (403). */
        FORBIDDEN,
        /** No signing key could be loaded from the identity provider, so no token can be checked (503). */
        KEYS_UNAVAILABLE
    }
}
