package com.dotran.oms.core.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dotran.oms.core.domain.id.CustomerId;
import com.dotran.oms.core.rest.logging.RequestIdFilter;
import com.dotran.oms.core.security.SecurityDenialListener.DenialReason;
import com.dotran.oms.core.security.TestKeyServer.Mode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import io.swagger.v3.oas.annotations.Parameter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@DisplayName("OmsSecurity chains")
class OmsSecurityWebTest {

    private static RSAKey key;
    private static RSAKey otherKey;

    private TestKeyServer keyServer;
    private final List<AnnotationConfigWebApplicationContext> contexts = new ArrayList<>();
    private final List<DenialReason> denials = new CopyOnWriteArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private final Logger securityLog = (Logger) LoggerFactory.getLogger(SecurityErrorHandler.class);
    private final Logger rootLog = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> allLogs = new ListAppender<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeAll
    static void keys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        otherKey = new RSAKeyGenerator(2048).keyID("k1").generate(); // same kid, different key
    }

    @BeforeEach
    void setUp() throws Exception {
        keyServer = new TestKeyServer(key);
        logs.start();
        securityLog.addAppender(logs);
        allLogs.start();
        rootLog.addAppender(allLogs);
    }

    @AfterEach
    void tearDown() {
        securityLog.detachAppender(logs);
        rootLog.detachAppender(allLogs);
        contexts.forEach(AnnotationConfigWebApplicationContext::close);
        keyServer.close();
    }

    // ---- wiring --------------------------------------------------------------------------------------------------

    private MockMvc mvc(Consumer<OmsSecurityProperties> settings) {
        return mvc(settings, (reason, method, path) -> denials.add(reason), TestApp.AllChains.class);
    }

    private MockMvc mvc(Consumer<OmsSecurityProperties> settings, SecurityDenialListener listener, Class<?> chains) {
        OmsSecurityProperties props = new OmsSecurityProperties();
        props.setIssuerUri(TestKeyServer.ISSUER);
        props.setJwkSetUri(keyServer.jwkSetUri());
        props.setAnonymousPaths(List.of("GET /v1/open/**"));
        props.setAuthenticatedPaths(List.of("/v1/auth/**"));
        OmsSecurityProperties.RolePath admin = new OmsSecurityProperties.RolePath();
        admin.setPattern("/v1/admin/**");
        admin.setRole("platform-admin");
        admin.setClient("oms-admin");
        OmsSecurityProperties.RolePath manage = new OmsSecurityProperties.RolePath();
        manage.setMethod("GET");
        manage.setPattern("/v1/manage/**");
        manage.setRole("platform-admin");
        props.setRolePaths(List.of(admin, manage));
        props.setOtherPermitPaths(List.of("/health"));
        settings.accept(props);
        AnnotationConfigWebApplicationContext context = TestApp.start(props, listener, chains);
        contexts.add(context);
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(new RequestIdFilter())
                .apply(springSecurity())
                .build();
    }

    private MockMvc enforce() {
        return mvc(p -> { });
    }

    private static String user(Consumer<JWTClaimsSet.Builder> change) {
        JWTClaimsSet.Builder claims = TestKeyServer.userClaims();
        change.accept(claims);
        return TestKeyServer.sign(key, claims.build());
    }

    private static String user() {
        return user(c -> { });
    }

    private static String service() {
        return TestKeyServer.sign(key, TestKeyServer.serviceClaims().build());
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String token) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private static MockHttpServletResponse call(MockMvc mvc, RequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private static int status(MockMvc mvc, RequestBuilder request) throws Exception {
        return call(mvc, request).getStatus();
    }

    private JsonNode body(MockHttpServletResponse response) throws Exception {
        return json.readTree(response.getContentAsString());
    }

    // ---- /v1, ENFORCE --------------------------------------------------------------------------------------------

    @Nested
    @DisplayName("/v1 in ENFORCE")
    class V1Enforce {

        @Test
        @DisplayName("valid user token → 200 and the controller gets @CurrentUser; userId in the MDC")
        void valid() throws Exception {
            MockMvc mvc = enforce();
            String token = user(c -> c.subject("user-42"));

            assertThat(call(mvc, bearer(get("/v1/me"), token)).getContentAsString()).isEqualTo("user-42");
            assertThat(call(mvc, bearer(get("/v1/mdc"), token)).getContentAsString()).isEqualTo("user-42");
            assertThat(call(mvc, bearer(get("/v1/mdc"), user(c -> c.subject("someone@example.com"))))
                    .getContentAsString()).as("an email-like sub is never logged").isEqualTo("none");
            assertThat(call(mvc, get("/v1/open/x")).getContentAsString()).isEqualTo("ok");
        }

        @Test
        @DisplayName("no token → 401 MISSING_TOKEN, WWW-Authenticate: Bearer, ErrorResponse JSON")
        void missing() throws Exception {
            MockHttpServletResponse response = call(enforce(), get("/v1/me").accept(MediaType.TEXT_HTML));

            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
            assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
            assertThat(response.getHeader(RequestIdFilter.HEADER)).isNotBlank();
            JsonNode body = body(response);
            assertThat(body.get("status").asInt()).isEqualTo(401);
            assertThat(body.get("code").asText()).isEqualTo("UNAUTHENTICATED");
            assertThat(body.get("path").asText()).isEqualTo("/v1/me");
            assertThat(body.get("timestamp").isTextual()).as("ISO timestamp, as MVC writes it").isTrue();
            assertThat(denials).containsExactly(DenialReason.MISSING_TOKEN);
        }

        @Test
        @DisplayName("every invalid token → 401 INVALID_TOKEN with the fixed WWW-Authenticate value")
        void invalidTokens() throws Exception {
            MockMvc mvc = enforce();
            Date past = Date.from(java.time.Instant.now().minusSeconds(600));
            Date future = Date.from(java.time.Instant.now().plusSeconds(600));
            Map<String, String> tokens = new java.util.LinkedHashMap<>();
            tokens.put("expired", user(c -> c.expirationTime(past)));
            tokens.put("nbf in the future", user(c -> c.notBeforeTime(future)));
            tokens.put("no exp", user(c -> c.expirationTime(null)));
            tokens.put("wrong iss", user(c -> c.issuer("http://evil/realms/oms")));
            tokens.put("service audience", user(c -> c.audience("oms-internal")));
            tokens.put("no sub", user(c -> c.subject(null)));
            tokens.put("sub 256 chars", user(c -> c.subject("x".repeat(256))));
            tokens.put("sub with control char", user(c -> c.subject("a\nb")));
            tokens.put("bad signature", TestKeyServer.sign(otherKey, TestKeyServer.userClaims().build()));
            tokens.put("alg none", new PlainJWT(TestKeyServer.userClaims().build()).serialize());
            tokens.put("HS256", hs256());
            tokens.put("garbage", "###");

            for (Map.Entry<String, String> token : tokens.entrySet()) {
                MockHttpServletResponse response = call(mvc, bearer(get("/v1/me"), token.getValue()));
                assertThat(response.getStatus()).as(token.getKey()).isEqualTo(401);
                assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).as(token.getKey())
                        .isEqualTo("Bearer error=\"invalid_token\"");
                assertThat(response.getContentAsString()).as(token.getKey())
                        .doesNotContain(token.getValue().length() > 3 ? token.getValue() : "\u0000")
                        .doesNotContainIgnoringCase("jwt").doesNotContainIgnoringCase("signature");
            }
            assertThat(denials).hasSize(tokens.size()).containsOnly(DenialReason.INVALID_TOKEN);
            // Nowhere in the log (any logger, WARN and above): no token, no decoder message.
            for (ILoggingEvent event : allLogs.list) {
                if (!event.getLevel().isGreaterOrEqual(Level.WARN)) {
                    continue;
                }
                String line = event.getFormattedMessage()
                        + (event.getThrowableProxy() == null ? "" : event.getThrowableProxy().getMessage());
                for (String token : tokens.values()) {
                    if (token.length() > 3) {
                        assertThat(line).doesNotContain(token);
                    }
                }
                assertThat(line).doesNotContainIgnoringCase("expired").doesNotContainIgnoringCase("signature");
            }
        }

        @Test
        @DisplayName("sub of exactly 255 characters is accepted")
        void longestSubject() throws Exception {
            assertThat(status(enforce(), bearer(get("/v1/me"), user(c -> c.subject("x".repeat(255)))))).isEqualTo(200);
        }

        @Test
        @DisplayName("a token only in ?access_token= is ignored → 401 MISSING_TOKEN")
        void queryToken() throws Exception {
            assertThat(status(enforce(), get("/v1/me").param("access_token", user()))).isEqualTo(401);
            assertThat(denials).containsExactly(DenialReason.MISSING_TOKEN);
        }

        @Test
        @DisplayName("anonymousPaths: GET open; POST on the same path and an invalid token → 401")
        void anonymousPaths() throws Exception {
            MockMvc mvc = enforce();
            assertThat(status(mvc, get("/v1/open/x"))).isEqualTo(200);
            assertThat(status(mvc, post("/v1/open/x"))).isEqualTo(401);
            assertThat(status(mvc, bearer(get("/v1/open/x"), "###"))).isEqualTo(401);
            assertThat(status(mvc, get("/v1/other"))).isEqualTo(401);
        }

        @Test
        @DisplayName("role paths: 403 without the role or realm_access, wrong azp; 200 with both; anonymous 401")
        void roles() throws Exception {
            MockMvc mvc = enforce();
            String admin = user(c -> c.claim("azp", "oms-admin")
                    .claim("realm_access", Map.of("roles", List.of("platform-admin"))));
            String adminViaGateway = user(c -> c.claim("realm_access", Map.of("roles", List.of("platform-admin"))));
            String noRealmAccess = user(c -> c.claim("realm_access", null).claim("azp", "oms-admin"));
            String wrongShape = user(c -> c.claim("realm_access", "platform-admin").claim("azp", "oms-admin"));

            assertThat(status(mvc, bearer(get("/v1/admin/x"), admin))).isEqualTo(200);
            assertThat(status(mvc, bearer(get("/v1/admin/x"), user()))).isEqualTo(403);
            assertThat(status(mvc, bearer(get("/v1/admin/x"), noRealmAccess))).isEqualTo(403);
            assertThat(status(mvc, bearer(get("/v1/admin/x"), wrongShape))).isEqualTo(403);
            assertThat(status(mvc, bearer(get("/v1/admin/x"), adminViaGateway))).isEqualTo(403);
            assertThat(status(mvc, bearer(get("/v1/manage/x"), adminViaGateway))).isEqualTo(200);
            assertThat(status(mvc, get("/v1/admin/x"))).isEqualTo(401);

            denials.clear();
            MockHttpServletResponse forbidden = call(mvc, bearer(get("/v1/admin/x"), user()));
            assertThat(body(forbidden).get("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(denials).containsExactly(DenialReason.FORBIDDEN);
            assertThat(forbidden.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isNull();
        }

        @Test
        @DisplayName("ForbiddenException from a controller → 403 FORBIDDEN through GlobalExceptionHandler")
        void forbiddenException() throws Exception {
            MockHttpServletResponse response = call(enforce(), bearer(get("/v1/forbidden"), user()));

            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(body(response).get("code").asText()).isEqualTo("FORBIDDEN");
        }
    }

    // ---- /v1, OPTIONAL -------------------------------------------------------------------------------------------

    @Nested
    @DisplayName("/v1 in OPTIONAL")
    class V1Optional {

        private MockMvc optional() {
            return mvc(p -> p.setV1Mode(OmsSecurityProperties.V1Mode.OPTIONAL));
        }

        @Test
        @DisplayName("no token → anonymous 200; a query token stays anonymous; invalid → 401; valid → the user")
        void modes() throws Exception {
            MockMvc mvc = optional();
            assertThat(call(mvc, get("/v1/maybe")).getContentAsString()).isEqualTo("anonymous");
            assertThat(call(mvc, get("/v1/maybe").param("access_token", user())).getContentAsString())
                    .isEqualTo("anonymous");
            assertThat(status(mvc, bearer(get("/v1/maybe"), "###"))).isEqualTo(401);
            assertThat(call(mvc, bearer(get("/v1/maybe"), user(c -> c.subject("u1")))).getContentAsString())
                    .isEqualTo("u1");
        }

        @Test
        @DisplayName("authenticatedPaths need a token also in OPTIONAL; a required @CurrentUser without one → 401")
        void authenticatedPaths() throws Exception {
            MockMvc mvc = optional();
            assertThat(status(mvc, get("/v1/auth/x"))).isEqualTo(401);
            assertThat(status(mvc, bearer(get("/v1/auth/x"), user()))).isEqualTo(200);

            MockHttpServletResponse me = call(mvc, get("/v1/me"));
            assertThat(me.getStatus()).isEqualTo(401);
            assertThat(body(me).get("code").asText()).isEqualTo("UNAUTHENTICATED");
            assertThat(me.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        }
    }

    // ---- /internal -----------------------------------------------------------------------------------------------

    @Nested
    @DisplayName("/internal")
    class Internal {

        @Test
        @DisplayName("ENFORCE: 401 without a token or with a user token; 200 with a service token")
        void enforce() throws Exception {
            MockMvc mvc = OmsSecurityWebTest.this.enforce();
            assertThat(status(mvc, get("/internal/x"))).isEqualTo(401);
            assertThat(status(mvc, bearer(get("/internal/x"), user()))).isEqualTo(401);
            assertThat(status(mvc, bearer(get("/internal/x"), service()))).isEqualTo(200);
        }

        @Test
        @DisplayName("OPEN: 200 without a token; an invalid token → 401")
        void open() throws Exception {
            MockMvc mvc = mvc(p -> p.setInternalMode(OmsSecurityProperties.InternalMode.OPEN));
            assertThat(status(mvc, get("/internal/x"))).isEqualTo(200);
            assertThat(status(mvc, bearer(get("/internal/x"), "###"))).isEqualTo(401);
        }

        @Test
        @DisplayName("@CurrentUser with a service token → 401 UNAUTHENTICATED (a service is never a user)")
        void serviceIsNoUser() throws Exception {
            MockHttpServletResponse response = call(OmsSecurityWebTest.this.enforce(),
                    bearer(get("/internal/me"), service()));

            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(body(response).get("code").asText()).isEqualTo("UNAUTHENTICATED");
            // The same timestamp format as a security-chain body (both written with the application's ObjectMapper).
            MockHttpServletResponse chain = call(OmsSecurityWebTest.this.enforce(), get("/v1/me"));
            assertThat(shape(body(response).get("timestamp").asText()))
                    .isEqualTo(shape(body(chain).get("timestamp").asText()));
        }

        private String shape(String timestamp) {
            return timestamp.replaceAll("[0-9]", "9").replaceAll("\\.9+", ".9");
        }
    }

    // ---- the signed-in customer ------------------------------------------------------------------------------------

    @Nested
    @DisplayName("@CurrentCustomer")
    class Customer {

        private static final String ID = "3f2b8c1e-5d4a-4b6f-9e7c-0a1b2c3d4e5f";

        @Test
        @DisplayName("a UUID sub → the customer; another sub → 403, before the body is read")
        void customer() throws Exception {
            MockMvc mvc = OmsSecurityWebTest.this.enforce();
            assertThat(call(mvc, bearer(get("/v1/customer"), user(c -> c.subject(ID)))).getContentAsString()).isEqualTo(ID);

            MockHttpServletResponse other = call(mvc, bearer(get("/v1/customer"), user(c -> c.subject("user-42"))));
            assertThat(other.getStatus()).isEqualTo(403);
            assertThat(body(other).get("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(status(mvc, bearer(post("/v1/customer").contentType(MediaType.APPLICATION_JSON).content("{"),
                    user(c -> c.subject("user-42"))))).isEqualTo(403);
        }

        @Test
        @DisplayName("no token past the chain, and a service token on /internal even with a UUID sub → 401")
        void nobody() throws Exception {
            MockHttpServletResponse none = call(mvc(p -> p.setV1Mode(OmsSecurityProperties.V1Mode.OPTIONAL)),
                    get("/v1/customer").param("customer", ID));
            assertThat(none.getStatus()).isEqualTo(401);
            assertThat(body(none).get("code").asText()).isEqualTo("UNAUTHENTICATED");

            String service = TestKeyServer.sign(key, TestKeyServer.serviceClaims().subject(ID).build());
            assertThat(status(OmsSecurityWebTest.this.enforce(), bearer(get("/internal/customer"), service))).isEqualTo(401);
        }

        @Test
        @DisplayName("only for a CustomerId parameter; hidden in the API docs")
        void parameter() throws Exception {
            CurrentCustomerArgumentResolver resolver = new CurrentCustomerArgumentResolver(
                    new CurrentUserArgumentResolver("oms-api"));
            java.lang.reflect.Method handler = getClass().getDeclaredMethod("handler", CustomerId.class, String.class,
                    CustomerId.class);
            assertThat(resolver.supportsParameter(new MethodParameter(handler, 0))).isTrue();
            assertThat(resolver.supportsParameter(new MethodParameter(handler, 1))).isFalse();
            assertThat(resolver.supportsParameter(new MethodParameter(handler, 2))).isFalse();
            assertThat(CurrentCustomer.class.getAnnotation(Parameter.class).hidden()).isTrue();
        }

        @SuppressWarnings("unused")
        void handler(@CurrentCustomer CustomerId customer, @CurrentCustomer String text, CustomerId plain) {
        }
    }

    // ---- other paths ---------------------------------------------------------------------------------------------

    @Nested
    @DisplayName("other paths")
    class Other {

        @Test
        @DisplayName("denied by default; docs only with publicDocs; otherPermitPaths and the extra rules open")
        void denyByDefault() throws Exception {
            MockMvc mvc = OmsSecurityWebTest.this.enforce();
            assertThat(status(mvc, get("/other/x"))).isEqualTo(401);
            assertThat(status(mvc, get("/api-docs/x"))).isEqualTo(401);
            assertThat(status(mvc, get("/health"))).isEqualTo(200);
            assertThat(status(mvc, get("/extra/x"))).isEqualTo(200);
            assertThat(status(mvc, bearer(get("/other/x"), service()))).isEqualTo(403);

            assertThat(status(mvc(p -> p.setPublicDocs(true)), get("/api-docs/x"))).isEqualTo(200);
        }

        @Test
        @DisplayName("a service with only the other chain: /v1 and /internal are denied, never open")
        void forgottenChains() throws Exception {
            MockMvc mvc = mvc(p -> { }, SecurityDenialListener.NONE, TestApp.OnlyOtherChain.class);
            assertThat(status(mvc, get("/v1/open/x"))).isEqualTo(401);
            assertThat(status(mvc, get("/internal/x"))).isEqualTo(401);
        }
    }

    // ---- signing keys --------------------------------------------------------------------------------------------

    @Nested
    @DisplayName("signing keys")
    class Keys {

        @Test
        @DisplayName("identity provider down after the keys were loaded → valid tokens still 200")
        void warmOutage() throws Exception {
            MockMvc mvc = OmsSecurityWebTest.this.enforce();
            assertThat(status(mvc, bearer(get("/v1/me"), user()))).isEqualTo(200);
            keyServer.mode(Mode.DOWN);
            assertThat(status(mvc, bearer(get("/v1/me"), user()))).isEqualTo(200);
        }

        @Test
        @DisplayName("down with nothing loaded → every request 503 AUTH_UNAVAILABLE (in sequence and concurrently), none 401")
        void coldOutage() throws Exception {
            keyServer.mode(Mode.DOWN);
            MockMvc mvc = OmsSecurityWebTest.this.enforce();
            String token = user();
            for (int i = 0; i < 10; i++) {
                MockHttpServletResponse response = call(mvc, bearer(get("/v1/me"), token));
                assertThat(response.getStatus()).isEqualTo(503);
                assertThat(body(response).get("code").asText()).isEqualTo("AUTH_UNAVAILABLE");
                assertThat(Integer.parseInt(response.getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1, 30);
            }
            ExecutorService pool = Executors.newFixedThreadPool(10);
            try {
                List<Future<Integer>> results = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    results.add(pool.submit(() -> status(mvc, bearer(get("/v1/me"), token))));
                }
                for (Future<Integer> result : results) {
                    assertThat(result.get()).isEqualTo(503);
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(keyServer.requests()).isEqualTo(1);
            assertThat(denials).containsOnly(DenialReason.KEYS_UNAVAILABLE);
        }

        @Test
        @DisplayName("unknown kids with keys loaded → every one 401 (never 503), at most one fetch per interval")
        void unknownKids() throws Exception {
            MockMvc mvc = OmsSecurityWebTest.this.enforce();
            assertThat(status(mvc, bearer(get("/v1/me"), user()))).isEqualTo(200);
            for (int i = 0; i < 20; i++) {
                RSAKey forged = new RSAKeyGenerator(2048).keyID("forged-" + i).generate();
                assertThat(status(mvc, bearer(get("/v1/me"), TestKeyServer.sign(forged,
                        TestKeyServer.userClaims().build())))).isEqualTo(401);
            }
            assertThat(keyServer.requests()).isEqualTo(1);
        }

        @Test
        @DisplayName("keys loaded, then a fetch for an unknown kid fails (server down) → 401, never 503")
        void unknownKidWhileDown() throws Exception {
            MockMvc mvc = mvc(p -> p.setJwksRefreshMinInterval(Duration.ofMillis(200)));
            assertThat(status(mvc, bearer(get("/v1/me"), user()))).isEqualTo(200);
            keyServer.mode(Mode.DOWN);
            Thread.sleep(300);
            RSAKey forged = new RSAKeyGenerator(2048).keyID("forged").generate();
            String token = TestKeyServer.sign(forged, TestKeyServer.userClaims().build());

            assertThat(status(mvc, bearer(get("/v1/me"), token))).isEqualTo(401);
            Thread.sleep(300);
            assertThat(status(mvc, bearer(get("/v1/me"), token))).isEqualTo(401);
            assertThat(keyServer.requests()).isGreaterThanOrEqualTo(2);
            assertThat(status(mvc, bearer(get("/v1/me"), user()))).isEqualTo(200);
        }

        @Test
        @DisplayName("a stalling key server: cold requests end within ~3 s with 503; stale keys answer without waiting")
        void stall() throws Exception {
            keyServer.mode(Mode.STALL);
            MockMvc cold = OmsSecurityWebTest.this.enforce();
            ExecutorService pool = Executors.newFixedThreadPool(10);
            try {
                long start = System.nanoTime();
                List<Future<Integer>> results = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    results.add(pool.submit(() -> status(cold, bearer(get("/v1/me"), user()))));
                }
                for (Future<Integer> result : results) {
                    assertThat(result.get()).isEqualTo(503);
                }
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(4000));
            } finally {
                pool.shutdownNow();
            }

            keyServer.mode(Mode.UP);
            MockMvc warm = mvc(p -> p.setJwksCacheTtl(Duration.ofMillis(300)));
            assertThat(status(warm, bearer(get("/v1/me"), user()))).isEqualTo(200);
            Thread.sleep(400);
            keyServer.mode(Mode.STALL);
            long start = System.nanoTime();
            for (int i = 0; i < 5; i++) {
                assertThat(status(warm, bearer(get("/v1/me"), user()))).isEqualTo(200);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1000));
        }
    }

    // ---- logging and the listener ----------------------------------------------------------------------------------

    @Nested
    @DisplayName("logging and the denial listener")
    class Listener {

        @Test
        @DisplayName("one WARN per denial, without the token or a decoder message")
        void oneWarn() throws Exception {
            MockMvc mvc = OmsSecurityWebTest.this.enforce();
            String expired = user(c -> c.expirationTime(Date.from(java.time.Instant.now().minusSeconds(600))));
            call(mvc, bearer(get("/v1/me"), expired));

            List<ILoggingEvent> warns = logs.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
            assertThat(warns).hasSize(1);
            assertThat(warns.get(0).getFormattedMessage()).contains("INVALID_TOKEN").contains("/v1/me")
                    .doesNotContain(expired).doesNotContainIgnoringCase("expired");
        }

        @Test
        @DisplayName("a listener that throws never changes the response: 401, 403 and 503")
        void throwingListener() throws Exception {
            SecurityDenialListener broken = (reason, method, path) -> {
                throw new IllegalStateException("metrics down");
            };
            MockMvc mvc = mvc(p -> { }, broken, TestApp.AllChains.class);
            MockHttpServletResponse missing = call(mvc, get("/v1/me"));
            assertThat(missing.getStatus()).isEqualTo(401);
            assertThat(missing.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
            assertThat(body(missing).get("code").asText()).isEqualTo("UNAUTHENTICATED");
            MockHttpServletResponse forbidden = call(mvc, bearer(get("/v1/admin/x"), user()));
            assertThat(forbidden.getStatus()).isEqualTo(403);
            assertThat(body(forbidden).get("code").asText()).isEqualTo("FORBIDDEN");

            keyServer.mode(Mode.DOWN);
            MockMvc cold = mvc(p -> { }, broken, TestApp.AllChains.class);
            MockHttpServletResponse unavailable = call(cold, bearer(get("/v1/me"), user()));
            assertThat(unavailable.getStatus()).isEqualTo(503);
            assertThat(unavailable.getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
            assertThat(body(unavailable).get("code").asText()).isEqualTo("AUTH_UNAVAILABLE");
        }
    }

    private static String hs256() {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("k1").build(),
                    TestKeyServer.userClaims().build());
            jwt.sign(new MACSigner("0123456789abcdef0123456789abcdef".getBytes()));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
