package com.dotran.oms.core.security;

import java.util.Locale;
import java.util.Set;

/** An Ant pattern with an optional HTTP method: {@code "/v1/x/**"} or {@code "GET /v1/x/**"}. */
record MethodPattern(String method, String pattern) {

    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    static MethodPattern parse(String value) {
        if (value == null || value.isBlank()) {
            throw OmsSecurityProperties.invalid("empty path pattern");
        }
        String[] parts = value.trim().split("\\s+");
        if (parts.length == 1) {
            return new MethodPattern(null, parts[0]);
        }
        if (parts.length == 2) {
            return new MethodPattern(method(parts[0]), parts[1]);
        }
        throw OmsSecurityProperties.invalid("path pattern '" + value + "' must be '<pattern>' or '<METHOD> <pattern>'");
    }

    static String method(String value) {
        String method = value.trim().toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) {
            throw OmsSecurityProperties.invalid("unknown HTTP method " + value);
        }
        return method;
    }
}
