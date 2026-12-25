package com.dotran.oms.core.security;

import lombok.Getter;
import lombok.Setter;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which services may call which {@code /internal} path (ADR 0011), for
 * {@link OmsSecurity#internalChain(org.springframework.security.config.annotation.web.builders.HttpSecurity, InternalAccess)}.
 * Not a Spring component: the service binds it, always at {@code app.security} (the messages name that setting):
 *
 * <pre>
 * &#64;Bean &#64;ConfigurationProperties("app.security")
 * InternalAccess internalAccess() { return new InternalAccess(); }
 *
 * app.security.internal-access:
 *   - path: POST /internal/v1/order/customers/&#42;/checkouts/by-key/expire
 *     clients: [cart-service]
 * </pre>
 * The <b>first</b> entry that matches a request decides, so an entry with {@code *} goes after the ones it would cover. A
 * path in no entry is refused for everybody. The entries are checked when the chain is built: a wrong one stops the start.
 * With the emergency switch ({@code oms.security.internal-mode=OPEN}) they are not applied and a wrong one is only a WARN;
 * for that reason these are no {@code @Validated} constraints. A list that cannot be bound stops every start.
 */
@Getter
@Setter
public class InternalAccess {

    private static final String PROPERTY = "app.security.internal-access";
    /** By name: {@code HttpMethod.valueOf} accepts any text, so a typo would silently refuse everybody. */
    private static final Map<String, HttpMethod> METHODS = Map.of("GET", HttpMethod.GET, "POST", HttpMethod.POST,
            "PUT", HttpMethod.PUT, "PATCH", HttpMethod.PATCH, "DELETE", HttpMethod.DELETE);

    private List<Entry> internalAccess = List.of();

    @Getter
    @Setter
    public static class Entry {
        /** Method and path, e.g. {@code POST /internal/v1/store/cart-items}; {@code *} stands for one path segment. */
        private String path;
        private List<String> clients = List.of();
    }

    /** One checked entry. */
    record Rule(AntPathRequestMatcher matcher, InternalClientRule clients) {
    }

    /** Checks the entries (for a test of the committed list); an {@link IllegalStateException} names what is wrong. */
    public void validate() {
        rules();
    }

    /** The checked entries in their order; an {@link IllegalStateException} names what is wrong. */
    List<Rule> rules() {
        if (internalAccess == null || internalAccess.isEmpty()) {
            throw new IllegalStateException(PROPERTY + " must have at least one entry");
        }
        List<Rule> rules = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Entry entry : internalAccess) {
            String path = entry == null || entry.getPath() == null ? "" : entry.getPath();
            String[] parts = path.split(" ", -1);
            HttpMethod method = METHODS.get(parts[0]);
            if (parts.length != 2 || method == null || !parts[1].startsWith("/internal/") || parts[1].contains("**")) {
                throw new IllegalStateException(PROPERTY + ": '" + path
                        + "' must be '<GET|POST|PUT|PATCH|DELETE> /internal/...' without **");
            }
            if (!seen.add(path)) {
                throw new IllegalStateException(PROPERTY + ": '" + path + "' is there twice");
            }
            rules.add(new Rule(AntPathRequestMatcher.antMatcher(method, parts[1]),
                    new InternalClientRule(path, entry.getClients())));
        }
        return rules;
    }
}
