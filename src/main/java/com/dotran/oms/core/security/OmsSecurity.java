package com.dotran.oms.core.security;

import com.dotran.oms.core.security.OmsSecurityProperties.InternalMode;
import com.dotran.oms.core.security.OmsSecurityProperties.RolePath;
import com.dotran.oms.core.security.OmsSecurityProperties.V1Mode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Token checks of a service (ADR 0008): one immutable instance per service, declared as a bean, whose methods build the
 * service's three security chains. All chains share the same settings, signing keys and denial listener.
 *
 * <pre>
 * &#64;Bean &#64;ConfigurationProperties("oms.security")
 * OmsSecurityProperties omsSecurityProperties() { return new OmsSecurityProperties(); }
 *
 * &#64;Bean OmsSecurity omsSecurity(OmsSecurityProperties props) { return OmsSecurity.builder(props).build(); }
 *
 * &#64;Bean &#64;ConfigurationProperties("app.security")
 * InternalAccess internalAccess() { return new InternalAccess(); }
 *
 * &#64;Bean &#64;Order(1) SecurityFilterChain internal(HttpSecurity http, OmsSecurity s, InternalAccess a) throws Exception {
 *     return s.internalChain(http, a);
 * }
 * &#64;Bean &#64;Order(2) SecurityFilterChain v1(HttpSecurity http, OmsSecurity s) throws Exception { return s.v1Chain(http); }
 * &#64;Bean &#64;Order(3) SecurityFilterChain other(HttpSecurity http, OmsSecurity s) throws Exception {
 *     return s.otherChain(http, rules -&gt; { });
 * }
 * </pre>
 * Not a Spring component: services scan {@code com.dotran.oms}, and Spring Security is optional for oms-core users.
 */
@Slf4j
public final class OmsSecurity {

    private static final List<String> DOCS_PATHS = List.of("/api-docs/**", "/swagger-ui/**", "/swagger-ui.html");

    private final OmsTokenKeys keys;
    private final SecurityDenialListener listener;
    private final String issuerUri;
    private final V1Mode v1Mode;
    private final InternalMode internalMode;
    private final List<MethodPattern> anonymousPaths;
    private final List<MethodPattern> authenticatedPaths;
    private final List<RoleRule> rolePaths;
    private final String rolesClaim;
    private final boolean publicDocs;
    private final List<String> otherPermitPaths;
    private final String userAudience;
    private final String serviceAudience;

    private record RoleRule(String method, String pattern, String role, String client) { }

    private OmsSecurity(OmsSecurityProperties props, SecurityDenialListener listener, OmsTokenKeys keys) {
        this.keys = keys;
        this.listener = listener;
        this.issuerUri = props.getIssuerUri();
        this.v1Mode = props.getV1Mode();
        this.internalMode = props.getInternalMode();
        this.anonymousPaths = props.getAnonymousPaths().stream().map(MethodPattern::parse).toList();
        this.authenticatedPaths = props.getAuthenticatedPaths().stream().map(MethodPattern::parse).toList();
        this.rolePaths = props.getRolePaths().stream().map(OmsSecurity::roleRule).toList();
        this.rolesClaim = props.getRolesClaim();
        this.publicDocs = props.isPublicDocs();
        this.otherPermitPaths = List.copyOf(props.getOtherPermitPaths());
        this.userAudience = props.getUserAudience();
        this.serviceAudience = props.getServiceAudience();
    }

    public static Builder builder(OmsSecurityProperties props) {
        return new Builder(props);
    }

    public static final class Builder {

        private final OmsSecurityProperties props;
        private SecurityDenialListener listener = SecurityDenialListener.NONE;

        private Builder(OmsSecurityProperties props) {
            this.props = Objects.requireNonNull(props, "props");
        }

        /** Told about every denied request (optional). */
        public Builder denialListener(SecurityDenialListener listener) {
            this.listener = listener == null ? SecurityDenialListener.NONE : listener;
            return this;
        }

        /** Validates the settings (a wrong value fails startup) and creates the key source; nothing is fetched yet. */
        public OmsSecurity build() {
            props.validate();
            return new OmsSecurity(props, listener, OmsTokenKeys.create(props));
        }
    }

    /** {@code /v1/**}: user tokens (audience {@code oms-api}, a valid {@code sub}). */
    public SecurityFilterChain v1Chain(HttpSecurity http) throws Exception {
        if (v1Mode == V1Mode.OPTIONAL) {
            log.warn("oms.security.v1-mode=OPTIONAL: /v1 requests without a token are let through as anonymous");
        }
        common(http, jwtDecoder(userAudience, true));
        http.securityMatcher(AntPathRequestMatcher.antMatcher("/v1/**"))
                .authorizeHttpRequests(rules -> {
                    rolePaths.forEach(rule -> rules.requestMatchers(matcher(rule.method(), rule.pattern()))
                            .access(roleAccess(rule)));
                    authenticatedPaths.forEach(p -> rules.requestMatchers(matcher(p)).authenticated());
                    anonymousPaths.forEach(p -> rules.requestMatchers(matcher(p)).permitAll());
                    if (v1Mode == V1Mode.ENFORCE) {
                        rules.anyRequest().authenticated();
                    } else {
                        rules.anyRequest().permitAll();
                    }
                });
        return http.build();
    }

    /**
     * {@code /internal/**}: service tokens (audience {@code oms-internal}) of <b>any</b> service. A service with internal
     * endpoints names their callers: {@link #internalChain(HttpSecurity, InternalAccess)}.
     */
    public SecurityFilterChain internalChain(HttpSecurity http) throws Exception {
        return internalChain(http, rules -> rules.anyRequest().authenticated());
    }

    /**
     * {@code /internal/**}: service tokens (audience {@code oms-internal}) of the clients {@code access} names for the
     * path; another service, and a path without an entry, is 403. With {@code internal-mode=ENFORCE} a wrong list stops
     * the start; with {@code OPEN} it is not applied, and a WARN says what would stop a start with ENFORCE.
     */
    public SecurityFilterChain internalChain(HttpSecurity http, InternalAccess access) throws Exception {
        Objects.requireNonNull(access, "access");
        List<InternalAccess.Rule> entries = internalMode == InternalMode.ENFORCE ? access.rules() : List.of();
        if (internalMode == InternalMode.OPEN) {
            warnOfBrokenAccess(access);
        }
        return internalChain(http, rules -> {
            entries.forEach(e -> rules.requestMatchers(e.matcher()).access(e.clients()));
            rules.anyRequest().denyAll();
        });
    }

    private static void warnOfBrokenAccess(InternalAccess access) {
        try {
            access.rules();
        } catch (RuntimeException e) {
            log.warn("oms.security.internal-mode=OPEN: a start with ENFORCE would fail: {}", e.getMessage());
        }
    }

    /** @param enforced the rules with ENFORCE, {@code anyRequest()} included; OPEN lets every request through */
    private SecurityFilterChain internalChain(HttpSecurity http,
            Customizer<AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry> enforced)
            throws Exception {
        if (internalMode == InternalMode.OPEN) {
            log.warn("oms.security.internal-mode=OPEN: /internal requests without a token are let through");
        }
        common(http, jwtDecoder(serviceAudience, false));
        http.securityMatcher(AntPathRequestMatcher.antMatcher("/internal/**"))
                .authorizeHttpRequests(rules -> {
                    if (internalMode == InternalMode.ENFORCE) {
                        enforced.customize(rules);
                    } else {
                        rules.anyRequest().permitAll();
                    }
                });
        return http.build();
    }

    /**
     * Every other path, declared last: <b>denied by default</b>, so a path no chain covers is never open. Permits
     * {@code /error}, the API docs when {@code publicDocs}, and {@code otherPermitPaths}; a token sent here is checked
     * as a service token (audience {@code oms-internal}).
     *
     * @param extra the service's own rules (e.g. actuator), applied before the final deny; it must not call
     *              {@code anyRequest()} (that fails at startup).
     */
    public SecurityFilterChain otherChain(HttpSecurity http,
            Customizer<AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry> extra)
            throws Exception {
        common(http, jwtDecoder(serviceAudience, false));
        http.authorizeHttpRequests(rules -> {
            rules.requestMatchers(AntPathRequestMatcher.antMatcher("/error")).permitAll();
            if (publicDocs) {
                DOCS_PATHS.forEach(p -> rules.requestMatchers(AntPathRequestMatcher.antMatcher(p)).permitAll());
            }
            otherPermitPaths.forEach(p -> rules.requestMatchers(AntPathRequestMatcher.antMatcher(p)).permitAll());
            if (extra != null) {
                extra.customize(rules);
            }
            rules.anyRequest().denyAll();
        });
        return http.build();
    }

    /**
     * The only decoder factory: RS256 signatures with this service's keys; {@code exp} required, {@code nbf}/{@code exp}
     * with 60 s skew, {@code iss} exact, {@code aud} contains {@code audience}; with {@code requireSubject}, {@code sub}
     * must be a valid user id.
     */
    JwtDecoder jwtDecoder(String audience, boolean requireSubject) {
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
        processor.setJWTClaimsSetVerifier((claims, context) -> { }); // Spring's validators below are the only claim checks
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(JwtValidators.createDefaultWithIssuer(issuerUri));
        validators.add(new JwtClaimValidator<Instant>(JwtClaimNames.EXP, Objects::nonNull));
        validators.add(new AudienceValidator(audience));
        if (requireSubject) {
            validators.add(new SubjectValidator());
        }
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(processor);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
        return decoder;
    }

    /** Register in a {@code WebMvcConfigurer#addArgumentResolvers} to use {@link CurrentUser}. */
    public CurrentUserArgumentResolver currentUserResolver() {
        return new CurrentUserArgumentResolver(userAudience);
    }

    /** Register in a {@code WebMvcConfigurer#addArgumentResolvers} to use {@link CurrentCustomer}. */
    public CurrentCustomerArgumentResolver currentCustomerResolver() {
        return new CurrentCustomerArgumentResolver(currentUserResolver());
    }

    /**
     * Time since the signing keys were last fetched; empty before the first fetch. Information only (a gauge): keys are
     * fetched on demand, so it also grows on an idle instance. Alert on {@link #keyFetchFailures()} instead.
     */
    public Optional<Duration> keysAge() {
        return keys.keysAge();
    }

    /**
     * Failed signing-key fetches since the last successful one (0 after a success). Above 0 means the identity provider
     * did not answer this instance; an alert on it also covers an instance that never loaded any key.
     */
    public int keyFetchFailures() {
        return keys.consecutiveFetchFailures();
    }

    private void common(HttpSecurity http, JwtDecoder decoder) throws Exception {
        SecurityErrorHandler errors = new SecurityErrorHandler(objectMapper(http), listener, keys);
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(new RealmRolesConverter(rolesClaim));
        converter.setPrincipalClaimName(JwtClaimNames.SUB);
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(e -> e.authenticationEntryPoint(errors).accessDeniedHandler(errors))
                .oauth2ResourceServer(o -> o
                        .authenticationEntryPoint(errors)
                        .accessDeniedHandler(errors)
                        .jwt(j -> j.decoder(decoder).jwtAuthenticationConverter(converter))
                        .withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                            @Override
                            public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                                filter.setAuthenticationFailureHandler(errors);
                                return filter;
                            }
                        }))
                .addFilterAfter(new UserIdMdcFilter(), BearerTokenAuthenticationFilter.class);
    }

    private static ObjectMapper objectMapper(HttpSecurity http) {
        ApplicationContext context = http.getSharedObject(ApplicationContext.class);
        if (context != null) {
            ObjectMapper mapper = context.getBeanProvider(ObjectMapper.class).getIfUnique();
            if (mapper != null) {
                return mapper;
            }
        }
        return Jackson2ObjectMapperBuilder.json().build();
    }

    private static RequestMatcher matcher(MethodPattern pattern) {
        return matcher(pattern.method(), pattern.pattern());
    }

    private static RequestMatcher matcher(String method, String pattern) {
        return method == null
                ? AntPathRequestMatcher.antMatcher(pattern)
                : AntPathRequestMatcher.antMatcher(HttpMethod.valueOf(method), pattern);
    }

    private static RoleRule roleRule(RolePath path) {
        String method = path.getMethod() == null || path.getMethod().isBlank() ? null : MethodPattern.method(path.getMethod());
        String client = path.getClient() == null || path.getClient().isBlank() ? null : path.getClient();
        return new RoleRule(method, path.getPattern(), path.getRole(), client);
    }

    private static AuthorizationManager<RequestAuthorizationContext> roleAccess(RoleRule rule) {
        String authority = "ROLE_" + rule.role();
        return (Supplier<Authentication> authentication, RequestAuthorizationContext context) -> {
            Authentication auth = authentication.get();
            boolean granted = auth instanceof JwtAuthenticationToken token && auth.isAuthenticated()
                    && auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(authority::equals)
                    && (rule.client() == null || rule.client().equals(token.getToken().getClaimAsString("azp")));
            return new AuthorizationDecision(granted);
        };
    }
}
