package com.dotran.oms.core.rest.client;

import lombok.Getter;
import lombok.Setter;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;

/**
 * Settings of {@link ServiceTokenClient}. Not bound by oms-core: the service declares
 * {@code @Bean @ConfigurationProperties("app.clients.service-token") ServiceTokenProperties}. {@link #validate()} runs when
 * the client is built, so a wrong value stops the service at startup; not while binding, because Spring Boot's report of a
 * failed binding prints the value of a setting.
 */
@Getter
@Setter
public class ServiceTokenProperties {

    /** The service's own client at the identity provider, e.g. {@code cart-service}. */
    private String clientId;
    private String clientSecret;
    /** The token endpoint, e.g. {@code https://<host>/realms/oms/protocol/openid-connect/token}. */
    private String uri;
    private Duration connectTimeout = Duration.ofSeconds(1);
    /** One fetch as a whole, body included; the caller's time left can make it shorter. */
    private Duration callTimeout = Duration.ofSeconds(2);
    /**
     * How long no caller asks again after a failed fetch without a held token, and how long a new token is kept although a
     * service refused it. Zero: every call tries again. A fetch without an answer counts only when it had the whole
     * {@link #callTimeout}, so set that below the time callers bring.
     */
    private Duration retryPause = Duration.ZERO;

    /** Refuses a missing or wrong value; the message names the setting, never a value. */
    void validate() {
        require(isSet(clientId), "client-id");
        require(isSet(clientSecret), "client-secret");
        require(isHttpUrl(uri), "uri");
        require(isPositive(connectTimeout), "connect-timeout");
        require(isPositive(callTimeout), "call-timeout");
        require(retryPause != null && !retryPause.isNegative(), "retry-pause");
    }

    /** An environment variable that is not set stays in the value as the text {@code ${NAME}}. */
    private static boolean isSet(String value) {
        return value != null && !value.isBlank() && !value.contains("${");
    }

    private static boolean isHttpUrl(String value) {
        if (!isSet(value)) {
            return false;
        }
        try {
            URI parsed = new URI(value);
            return ("http".equals(parsed.getScheme()) || "https".equals(parsed.getScheme())) && parsed.getHost() != null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static boolean isPositive(Duration value) {
        return value != null && !value.isNegative() && !value.isZero();
    }

    private static void require(boolean ok, String setting) {
        if (!ok) {
            throw new IllegalStateException("app.clients.service-token." + setting + " is missing or invalid");
        }
    }

    @Override
    public String toString() {
        return "ServiceTokenProperties[clientId=" + clientId + ", clientSecret=redacted]";
    }
}
