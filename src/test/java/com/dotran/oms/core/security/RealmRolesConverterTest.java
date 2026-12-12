package com.dotran.oms.core.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RealmRolesConverter")
class RealmRolesConverterTest {

    private final RealmRolesConverter converter = new RealmRolesConverter("realm_access.roles");

    private static Jwt jwt(String claim, Object value) {
        return Jwt.withTokenValue("t").header("alg", "RS256").claim("sub", "u").claim(claim, value).build();
    }

    private List<String> roles(Jwt jwt) {
        return converter.convert(jwt).stream().map(GrantedAuthority::getAuthority).toList();
    }

    @Test
    @DisplayName("roles get the ROLE_ prefix; non-strings and blanks are skipped")
    void roles() {
        assertThat(roles(jwt("realm_access", Map.of("roles", List.of("platform-admin", 7, " ", "ops")))))
                .containsExactly("ROLE_platform-admin", "ROLE_ops");
    }

    @Test
    @DisplayName("missing claim or wrong types → no roles, never an exception")
    void wrongShapes() {
        assertThat(roles(jwt("other", "x"))).isEmpty();
        assertThat(roles(jwt("realm_access", "platform-admin"))).isEmpty();
        assertThat(roles(jwt("realm_access", Map.of("roles", "platform-admin")))).isEmpty();
        assertThat(roles(jwt("realm_access", Map.of("other", List.of("x"))))).isEmpty();
    }
}
