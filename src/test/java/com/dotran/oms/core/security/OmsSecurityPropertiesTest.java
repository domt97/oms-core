package com.dotran.oms.core.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("OmsSecurityProperties")
class OmsSecurityPropertiesTest {

    private static OmsSecurityProperties valid() {
        OmsSecurityProperties props = new OmsSecurityProperties();
        props.setIssuerUri("http://localhost:8180/realms/oms");
        props.setJwkSetUri("http://localhost:8180/realms/oms/protocol/openid-connect/certs");
        return props;
    }

    private static void invalid(Consumer<OmsSecurityProperties> change, String message) {
        OmsSecurityProperties props = valid();
        change.accept(props);
        assertThatThrownBy(props::validate).isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
    }

    @Test
    @DisplayName("safe defaults: ENFORCE both, docs closed, fixed audiences and key-fetch limits")
    void defaults() {
        OmsSecurityProperties props = valid();
        props.validate();
        assertThat(props.getV1Mode()).isEqualTo(OmsSecurityProperties.V1Mode.ENFORCE);
        assertThat(props.getInternalMode()).isEqualTo(OmsSecurityProperties.InternalMode.ENFORCE);
        assertThat(props.isPublicDocs()).isFalse();
        assertThat(props.getUserAudience()).isEqualTo("oms-api");
        assertThat(props.getServiceAudience()).isEqualTo("oms-internal");
        assertThat(props.getJwksRefreshMinInterval()).isEqualTo(Duration.ofSeconds(30));
        assertThat(props.getJwksFetchDeadline()).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    @DisplayName("a wrong value fails with the property name")
    void invalidValues() {
        invalid(p -> p.setIssuerUri(null), "issuerUri");
        invalid(p -> p.setJwkSetUri("not a url"), "jwkSetUri");
        invalid(p -> p.setJwkSetUri("ftp://x/certs"), "jwkSetUri");
        invalid(p -> p.setAnonymousPaths(List.of("/store/**")), "/v1/");
        invalid(p -> p.setAuthenticatedPaths(List.of("GET /internal/x")), "/v1/");
        invalid(p -> p.setAnonymousPaths(List.of("FETCH /v1/x")), "unknown HTTP method");
        invalid(p -> p.setOtherPermitPaths(List.of("/v1/x")), "otherPermitPaths");
        invalid(p -> p.setServiceAudience("oms-api"), "must differ");
        invalid(p -> p.setJwksRefreshWait(Duration.ZERO), "jwksRefreshWait");
        invalid(p -> p.setJwksFetchDeadline(Duration.ofSeconds(-1)), "jwksFetchDeadline");
        OmsSecurityProperties.RolePath noRole = new OmsSecurityProperties.RolePath();
        noRole.setPattern("/v1/admin/**");
        invalid(p -> p.setRolePaths(List.of(noRole)), "role");
    }
}
