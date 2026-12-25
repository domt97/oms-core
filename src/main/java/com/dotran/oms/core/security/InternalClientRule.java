package com.dotran.oms.core.security;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Only the services named for a path in {@code app.security.internal-access} may call it (ADR 0008, ADR 0011): a valid
 * service token (audience {@code oms-internal}, checked by the decoder) whose {@code azp} is one of them. An
 * authorization rule, so another service is 403 FORBIDDEN (counted as a denial) and no token stays 401. The identity
 * provider sets {@code azp} to the client the token was issued to.
 */
final class InternalClientRule implements AuthorizationManager<RequestAuthorizationContext> {

    private final Set<String> clients;

    /** @param path the entry, for the message when its list is wrong */
    InternalClientRule(String path, List<String> clients) {
        if (clients == null || clients.isEmpty() || clients.stream().anyMatch(c -> c == null || c.isBlank())) {
            throw new IllegalStateException("app.security.internal-access: '" + path
                    + "' must name at least one client and no blank one");
        }
        this.clients = Set.copyOf(clients);
    }

    @Override
    public AuthorizationDecision check(Supplier<Authentication> authentication, RequestAuthorizationContext context) {
        if (authentication.get() instanceof JwtAuthenticationToken jwt && jwt.isAuthenticated()) {
            String client = jwt.getToken().getClaimAsString("azp");
            return new AuthorizationDecision(client != null && clients.contains(client));
        }
        return new AuthorizationDecision(false);
    }
}
