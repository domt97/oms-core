package com.dotran.oms.core.security;

import com.dotran.oms.core.domain.id.CustomerId;
import com.dotran.oms.core.domain.id.UserId;
import com.dotran.oms.core.exception.ForbiddenException;
import com.dotran.oms.core.rest.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The wiring a service writes (README, Security), for the web tests. */
final class TestApp {

    private TestApp() {
    }

    static AnnotationConfigWebApplicationContext start(OmsSecurityProperties props, SecurityDenialListener listener,
                                                       Class<?> chains) {
        return start(props, listener, chains, new InternalAccess());
    }

    static AnnotationConfigWebApplicationContext start(OmsSecurityProperties props, SecurityDenialListener listener,
                                                       Class<?> chains, InternalAccess access) {
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(Web.class, chains);
        context.addBeanFactoryPostProcessor(beanFactory -> {
            beanFactory.registerSingleton("omsSecurityProperties", props);
            beanFactory.registerSingleton("denialListener", listener);
            beanFactory.registerSingleton("internalAccess", access);
        });
        context.refresh();
        return context;
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({Controllers.class, GlobalExceptionHandler.class})
    static class Web implements WebMvcConfigurer {

        private final OmsSecurity security;
        private final ObjectMapper objectMapper;

        Web(OmsSecurity security, ObjectMapper objectMapper) {
            this.security = security;
            this.objectMapper = objectMapper;
        }

        @Bean
        static ObjectMapper objectMapper() {
            // As Spring Boot configures it: ISO-8601 dates.
            return Jackson2ObjectMapperBuilder.json()
                    .featuresToDisable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
        }

        @Bean
        static OmsSecurity omsSecurity(OmsSecurityProperties props, SecurityDenialListener listener) {
            return OmsSecurity.builder(props).denialListener(listener).build();
        }

        @Override
        public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
            resolvers.add(security.currentUserResolver());
            resolvers.add(security.currentCustomerResolver());
        }

        @Override
        public void configureMessageConverters(List<HttpMessageConverter<?>> converters) {
            converters.add(new org.springframework.http.converter.StringHttpMessageConverter());
            converters.add(new MappingJackson2HttpMessageConverter(objectMapper));
        }
    }

    /** The three chains of a service. */
    @Configuration
    static class AllChains {

        @Bean
        @Order(1)
        SecurityFilterChain internal(HttpSecurity http, OmsSecurity security) throws Exception {
            return security.internalChain(http);
        }

        @Bean
        @Order(2)
        SecurityFilterChain v1(HttpSecurity http, OmsSecurity security) throws Exception {
            return security.v1Chain(http);
        }

        @Bean
        @Order(3)
        SecurityFilterChain other(HttpSecurity http, OmsSecurity security) throws Exception {
            return security.otherChain(http,
                    rules -> rules.requestMatchers(AntPathRequestMatcher.antMatcher("/extra/**")).permitAll());
        }
    }

    /** A service that names the callers of its internal endpoints. */
    @Configuration
    static class NamedCallers {

        @Bean
        @Order(1)
        SecurityFilterChain internal(HttpSecurity http, OmsSecurity security, InternalAccess access) throws Exception {
            return security.internalChain(http, access);
        }

        @Bean
        @Order(2)
        SecurityFilterChain v1(HttpSecurity http, OmsSecurity security) throws Exception {
            return security.v1Chain(http);
        }
    }

    /** A service that forgot the /v1 and /internal chains. */
    @Configuration
    static class OnlyOtherChain {

        @Bean
        SecurityFilterChain other(HttpSecurity http, OmsSecurity security) throws Exception {
            return security.otherChain(http, rules -> { });
        }
    }

    @RestController
    static class Controllers {

        @GetMapping("/v1/me")
        String me(@CurrentUser UserId user) {
            return user.getValue();
        }

        @GetMapping("/v1/maybe")
        String maybe(@CurrentUser(required = false) UserId user) {
            return user == null ? "anonymous" : user.getValue();
        }

        @GetMapping("/v1/mdc")
        String mdc() {
            return Objects.toString(MDC.get("userId"), "none");
        }

        @GetMapping({"/v1/open/x", "/v1/auth/x", "/v1/admin/x", "/v1/manage/x", "/v1/other", "/internal/x",
                "/api-docs/x", "/health", "/extra/x", "/other/x"})
        String ok() {
            return "ok";
        }

        @PostMapping("/v1/open/x")
        String post() {
            return "posted";
        }

        @GetMapping("/v1/forbidden")
        String forbidden() {
            throw new ForbiddenException("Not a member");
        }

        @GetMapping("/v1/customer")
        String customer(@CurrentCustomer CustomerId customer) {
            return customer.getValue().toString();
        }

        @PostMapping("/v1/customer")
        String customerWithBody(@CurrentCustomer CustomerId customer, @RequestBody Map<String, Object> body) {
            return customer.getValue().toString();
        }

        @GetMapping("/internal/customer")
        String internalCustomer(@CurrentCustomer CustomerId customer) {
            return customer.getValue().toString();
        }

        @RequestMapping(path = {"/internal/v1/list", "/internal/v1/things/{id}", "/internal/v1/things/{id}/parts",
                "/internal/v1/unlisted"}, method = {RequestMethod.GET, RequestMethod.POST})
        String internalOk() {
            return "ok";
        }

        @GetMapping("/internal/me")
        String internalMe(@CurrentUser UserId user) {
            return user.getValue();
        }
    }
}
