package com.dotran.oms.core.rest.logging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RequestLoggingPropertiesTest {

    @Test
    @DisplayName("default sensitive headers include the token and both CSRF header spellings")
    void defaults() {
        assertThat(new RequestLoggingProperties().getSensitiveHeaders())
                .contains("authorization", "cookie", "x-csrf-token", "x-xsrf-token");
    }
}
