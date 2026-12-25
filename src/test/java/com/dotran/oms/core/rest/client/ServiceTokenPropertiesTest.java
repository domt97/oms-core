package com.dotran.oms.core.rest.client;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import java.time.Duration;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/** The settings, and the two beans a service declares (README, Service token). */
@DisplayName("app.clients.service-token")
class ServiceTokenPropertiesTest {

    private static final String PREFIX = "app.clients.service-token.";
    private static final String URI = "http://idp/realms/oms/protocol/openid-connect/token";

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties
    static class AsInTheReadme {

        @Bean
        @ConfigurationProperties("app.clients.service-token")
        ServiceTokenProperties serviceTokenProperties() {
            return new ServiceTokenProperties();
        }

        @Bean
        ServiceTokenClient serviceTokenClient(ServiceTokenProperties properties) {
            return new ServiceTokenClient(properties, Clock.systemUTC(), ServiceTokenFailureListener.NONE);
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AsInTheReadme.class)
            .withPropertyValues(PREFIX + "client-id=cart-service", PREFIX + "client-secret=TOPSECRET", PREFIX + "uri=" + URI);

    private static ServiceTokenProperties valid(Consumer<ServiceTokenProperties> change) {
        ServiceTokenProperties properties = new ServiceTokenProperties();
        properties.setClientId("cart-service");
        properties.setClientSecret("TOPSECRET");
        properties.setUri(URI);
        change.accept(properties);
        return properties;
    }

    @Test
    @DisplayName("bound by prefix, with the defaults 1 s to connect, 2 s for a fetch, no pause")
    void defaults() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            ServiceTokenProperties p = context.getBean(ServiceTokenProperties.class);
            assertThat(p.getClientId()).isEqualTo("cart-service");
            assertThat(p.getUri()).isEqualTo(URI);
            assertThat(p.getConnectTimeout()).isEqualTo(Duration.ofSeconds(1));
            assertThat(p.getCallTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(p.getRetryPause()).isZero();
        });
        runner.withPropertyValues(PREFIX + "call-timeout=PT1S", PREFIX + "retry-pause=PT5S").run(context -> {
            assertThat(context.getBean(ServiceTokenProperties.class).getCallTimeout()).isEqualTo(Duration.ofSeconds(1));
            assertThat(context.getBean(ServiceTokenProperties.class).getRetryPause()).isEqualTo(Duration.ofSeconds(5));
        });
    }

    @Test
    @DisplayName("a wrong setting stops the startup; nothing of the failure shows the secret")
    void failedStartup() {
        for (String wrong : new String[]{"uri=idp/token", "uri=http://idp/${NOT_SET:}{x", "client-id=", "call-timeout=PT0S",
                "retry-pause=PT-1S"}) {
            runner.withPropertyValues(PREFIX + wrong).run(context -> {
                assertThat(context).hasFailed();
                StringWriter all = new StringWriter();
                context.getStartupFailure().printStackTrace(new PrintWriter(all, true));
                assertThat(all.toString()).contains(PREFIX + wrong.substring(0, wrong.indexOf('=')))
                        .doesNotContain("TOPSECRET");
            });
        }
    }

    @Test
    @DisplayName("each missing or wrong value is refused by name; no message and no toString shows the secret")
    void refusedWithoutTheSecret() {
        refused("uri", p -> p.setUri(null), p -> p.setUri(" "), p -> p.setUri("idp/token"), p -> p.setUri("ftp://idp/token"),
                p -> p.setUri("http:// idp/token"), p -> p.setUri("${OMS_SERVICE_TOKEN_URI}"));
        refused("client-id", p -> p.setClientId(null), p -> p.setClientId(""));
        refused("client-secret", p -> p.setClientSecret(null), p -> p.setClientSecret(" "),
                p -> p.setClientSecret("${CART_SERVICE_CLIENT_SECRET}"));
        refused("connect-timeout", p -> p.setConnectTimeout(Duration.ZERO), p -> p.setConnectTimeout(null));
        refused("call-timeout", p -> p.setCallTimeout(Duration.ofSeconds(-1)), p -> p.setCallTimeout(null));
        refused("retry-pause", p -> p.setRetryPause(Duration.ofMillis(-1)), p -> p.setRetryPause(null));
        valid(p -> p.setRetryPause(Duration.ZERO)).validate();
    }

    @SafeVarargs
    private static void refused(String setting, Consumer<ServiceTokenProperties>... changes) {
        for (Consumer<ServiceTokenProperties> change : changes) {
            ServiceTokenProperties p = valid(change);
            assertThatIllegalStateException().isThrownBy(p::validate)
                    .withMessage(PREFIX + setting + " is missing or invalid");
            assertThat(p.toString()).doesNotContain("TOPSECRET");
        }
    }
}
