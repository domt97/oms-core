package com.dotran.oms.core.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dotran.oms.core.security.OmsSecurityProperties.InternalMode;
import com.dotran.oms.core.security.SecurityDenialListener.DenialReason;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@DisplayName("/internal with named callers (InternalAccess)")
class InternalAccessWebTest {

    private static RSAKey key;

    private TestKeyServer keyServer;
    private final List<AnnotationConfigWebApplicationContext> contexts = new ArrayList<>();
    private final List<DenialReason> denials = new CopyOnWriteArrayList<>();
    private final Logger log = (Logger) LoggerFactory.getLogger(OmsSecurity.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeAll
    static void keys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
    }

    @BeforeEach
    void setUp() throws Exception {
        keyServer = new TestKeyServer(key);
        logs.start();
        log.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        log.detachAppender(logs);
        contexts.forEach(AnnotationConfigWebApplicationContext::close);
        keyServer.close();
    }

    private MockMvc mvc(InternalMode mode, InternalAccess access) {
        OmsSecurityProperties props = new OmsSecurityProperties();
        props.setIssuerUri(TestKeyServer.ISSUER);
        props.setJwkSetUri(keyServer.jwkSetUri());
        props.setInternalMode(mode);
        AnnotationConfigWebApplicationContext context = TestApp.start(props, (reason, method, path) -> denials.add(reason),
                TestApp.NamedCallers.class, access);
        contexts.add(context);
        return MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    static InternalAccess.Entry entry(String path, String... clients) {
        InternalAccess.Entry entry = new InternalAccess.Entry();
        entry.setPath(path);
        entry.setClients(clients == null ? null : Arrays.asList(clients));
        return entry;
    }

    static InternalAccess access(InternalAccess.Entry... entries) {
        InternalAccess access = new InternalAccess();
        access.setInternalAccess(Arrays.asList(entries));
        return access;
    }

    private static InternalAccess list() {
        return access(entry("POST /internal/v1/list", "cart-service", "ops"),
                entry("GET /internal/v1/things/special", "ops"),
                entry("GET /internal/v1/things/*", "order-service"));
    }

    private static String service(Object azp) {
        return TestKeyServer.sign(key, TestKeyServer.serviceClaims().claim("azp", azp).build());
    }

    private static int status(MockMvc mvc, MockHttpServletRequestBuilder request, String token) throws Exception {
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }

    private List<String> warnings() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("ENFORCE: a named client passes; another one, none, an empty one or another letter case is 403 and counted")
    void clients() throws Exception {
        MockMvc mvc = mvc(InternalMode.ENFORCE, list());

        assertThat(status(mvc, post("/internal/v1/list"), service("cart-service"))).isEqualTo(200);
        assertThat(status(mvc, post("/internal/v1/list"), service("ops"))).isEqualTo(200);
        assertThat(denials).isEmpty();
        for (Object azp : new Object[]{"order-service", null, "", "Cart-Service", "cart-service "}) {
            assertThat(status(mvc, post("/internal/v1/list"), service(azp))).as("azp '%s'", azp).isEqualTo(403);
        }
        assertThat(denials).hasSize(5).containsOnly(DenialReason.FORBIDDEN);
    }

    @Test
    @DisplayName("ENFORCE: no token, a user's token or garbage is 401, on a path with an entry and on one without")
    void noServiceToken() throws Exception {
        MockMvc mvc = mvc(InternalMode.ENFORCE, list());
        String user = TestKeyServer.sign(key, TestKeyServer.userClaims().claim("azp", "cart-service").build());

        for (String path : List.of("/internal/v1/list", "/internal/v1/unlisted")) {
            assertThat(status(mvc, post(path), null)).as(path).isEqualTo(401);
            assertThat(status(mvc, post(path), user)).as(path).isEqualTo(401);
            assertThat(status(mvc, post(path), "###")).as(path).isEqualTo(401);
        }
    }

    @Test
    @DisplayName("ENFORCE: a path without an entry, another method and a longer path are 403 for every client")
    void unlisted() throws Exception {
        MockMvc mvc = mvc(InternalMode.ENFORCE, list());

        for (String client : List.of("cart-service", "ops", "order-service")) {
            assertThat(status(mvc, post("/internal/v1/unlisted"), service(client))).isEqualTo(403);
            assertThat(status(mvc, get("/internal/v1/list"), service(client))).isEqualTo(403);
            assertThat(status(mvc, get("/internal/v1/things/1/parts"), service(client))).as("* is one segment").isEqualTo(403);
        }
        assertThat(status(mvc, get("/internal/v1/things/1"), service("order-service"))).isEqualTo(200);
    }

    @Test
    @DisplayName("the first matching entry decides")
    void firstMatch() throws Exception {
        MockMvc mvc = mvc(InternalMode.ENFORCE, list());
        assertThat(status(mvc, get("/internal/v1/things/special"), service("ops"))).isEqualTo(200);
        assertThat(status(mvc, get("/internal/v1/things/special"), service("order-service"))).isEqualTo(403);

        MockMvc covered = mvc(InternalMode.ENFORCE, access(entry("GET /internal/v1/things/*", "order-service"),
                entry("GET /internal/v1/things/special", "ops")));
        assertThat(status(covered, get("/internal/v1/things/special"), service("ops"))).isEqualTo(403);
    }

    @Test
    @DisplayName("OPEN: everybody passes, listed or not; a token that is sent is still checked; one WARN")
    void open() throws Exception {
        MockMvc mvc = mvc(InternalMode.OPEN, list());

        assertThat(status(mvc, post("/internal/v1/list"), null)).isEqualTo(200);
        assertThat(status(mvc, post("/internal/v1/list"), service("order-service"))).isEqualTo(200);
        assertThat(status(mvc, post("/internal/v1/unlisted"), null)).isEqualTo(200);
        assertThat(status(mvc, post("/internal/v1/list"), "###")).isEqualTo(401);
        assertThat(warnings()).singleElement().asString().contains("without a token are let through");
    }

    static Stream<Arguments> wrongLists() {
        InternalAccess none = new InternalAccess();
        none.setInternalAccess(null);
        return Stream.of(
                Arguments.of(none, "at least one entry"),
                Arguments.of(new InternalAccess(), "at least one entry"),
                Arguments.of(access((InternalAccess.Entry) null), "'' must be"),
                Arguments.of(access(entry(null, "a")), "'' must be"),
                Arguments.of(access(entry("/internal/v1/x", "a")), "'/internal/v1/x' must be"),
                Arguments.of(access(entry("post /internal/v1/x", "a")), "'post /internal/v1/x' must be"),
                Arguments.of(access(entry("POTS /internal/v1/x", "a")), "'POTS /internal/v1/x' must be"),
                Arguments.of(access(entry("POST  /internal/v1/x", "a")), "'POST  /internal/v1/x' must be"),
                Arguments.of(access(entry("POST /v1/x", "a")), "'POST /v1/x' must be"),
                Arguments.of(access(entry("POST /internal/**", "a")), "'POST /internal/**' must be"),
                Arguments.of(access(entry("POST /internal/v1/x", "a"), entry("POST /internal/v1/x", "b")), "is there twice"),
                Arguments.of(access(entry("POST /internal/v1/x")), "'POST /internal/v1/x' must name at least one client"),
                Arguments.of(access(entry("POST /internal/v1/x", (String[]) null)), "must name at least one client"),
                Arguments.of(access(entry("POST /internal/v1/x", "a", " ")), "no blank one"));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("wrongLists")
    @DisplayName("a wrong list stops a start with ENFORCE and is named; with OPEN it starts and the WARN names it")
    void wrongList(InternalAccess access, String message) {
        assertThatThrownBy(() -> mvc(InternalMode.ENFORCE, access)).rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.security.internal-access").hasMessageContaining(message);
        assertThatThrownBy(access::validate).isInstanceOf(IllegalStateException.class).hasMessageContaining(message);

        logs.list.clear();
        assertThatCode(() -> mvc(InternalMode.OPEN, access)).doesNotThrowAnyException();
        assertThat(warnings()).anySatisfy(w -> assertThat(w).contains("ENFORCE would fail").contains(message));
    }
}
