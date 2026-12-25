package com.dotran.oms.core.security;

import com.dotran.oms.core.config.CoreConfiguration;
import com.dotran.oms.core.rest.client.ServiceTokenClient;
import com.dotran.oms.core.rest.client.ServiceTokenProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Security is compileOnly: a service without it scans all of
 * {@code com.dotran.oms.core}, so nothing there may need a Spring Security or Nimbus class to start.
 */
@DisplayName("oms-core without Spring Security on the classpath")
class NoSpringSecurityContextTest {

    @Configuration
    @ComponentScan(basePackages = "com.dotran.oms.core",
            excludeFilters = {
                    @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = CoreConfiguration.class),
                    // test sources share the package: only main classes count
                    @ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*(Test|TestApp)(\\$.*)?")})
    static class ScanAll {
    }

    @Test
    @DisplayName("a context scanning all of com.dotran.oms.core starts, with no security and no service-token bean")
    void starts() {
        new WebApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("org.springframework.security", "com.nimbusds"))
                .withUserConfiguration(ScanAll.class)
                .withPropertyValues("aws.region=eu-west-1", "aws.endpoint=http://localhost:4566",
                        "aws.access-key=test", "aws.secret-key=test")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeanNamesForType(OmsSecurity.class)).isEmpty();
                    assertThat(context.getBeanNamesForType(OmsSecurityProperties.class)).isEmpty();
                    // A service declares its own bean of this name.
                    assertThat(context.getBeanNamesForType(InternalAccess.class)).isEmpty();
                    // Its settings are required, so as a bean it would stop every service without them.
                    assertThat(context.getBeanNamesForType(ServiceTokenClient.class)).isEmpty();
                    assertThat(context.getBeanNamesForType(ServiceTokenProperties.class)).isEmpty();
                });
    }
}
