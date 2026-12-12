package com.dotran.oms.core.security;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Roles from a dotted claim path (Keycloak: {@code realm_access.roles}) as {@code ROLE_<role>} authorities. A missing
 * claim or one of the wrong type gives no roles; it never throws, so a token without roles gets 403, not 500.
 */
final class RealmRolesConverter implements Converter<Jwt, Collection<GrantedAuthority>> {

    private final String[] path;

    RealmRolesConverter(String claimPath) {
        if (claimPath == null || claimPath.isBlank()) {
            throw new IllegalArgumentException("rolesClaim must not be empty");
        }
        this.path = claimPath.split("\\.");
    }

    @Override
    public Collection<GrantedAuthority> convert(Jwt jwt) {
        Object node = jwt.getClaims();
        for (String part : path) {
            if (!(node instanceof Map<?, ?> map)) {
                return List.of();
            }
            node = map.get(part);
        }
        if (!(node instanceof Collection<?> roles)) {
            return List.of();
        }
        List<GrantedAuthority> authorities = new ArrayList<>();
        for (Object role : roles) {
            if (role instanceof String name && !name.isBlank()) {
                authorities.add(new SimpleGrantedAuthority("ROLE_" + name));
            }
        }
        return List.copyOf(authorities);
    }
}
