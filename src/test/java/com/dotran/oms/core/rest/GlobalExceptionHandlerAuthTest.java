package com.dotran.oms.core.rest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dotran.oms.core.exception.ForbiddenException;
import com.dotran.oms.core.exception.UnauthenticatedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GlobalExceptionHandler: 401 and 403")
class GlobalExceptionHandlerAuthTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/x");
    private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    @Test
    @DisplayName("ForbiddenException → 403 with code FORBIDDEN, one WARN without stack trace")
    void forbidden() {
        ErrorResponse body = handler.forbiddenException(new ForbiddenException("Not a member\nfake line"), request);

        assertThat(body.getStatus()).isEqualTo(403);
        assertThat(body.getCode()).isEqualTo("FORBIDDEN");
        assertThat(body.getPath()).isEqualTo("/v1/x");
        assertOneWarnWithoutStackTrace();
        assertThat(appender.list.get(0).getFormattedMessage()).doesNotContain("\n");
    }

    @Test
    @DisplayName("UnauthenticatedException → 401 with code UNAUTHENTICATED and WWW-Authenticate: Bearer")
    void unauthenticated() {
        ResponseEntity<ErrorResponse> response = handler.unauthenticatedException(new UnauthenticatedException(), request);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getCode()).isEqualTo("UNAUTHENTICATED");
        assertThat(response.getBody().getStatus()).isEqualTo(401);
        assertOneWarnWithoutStackTrace();
    }

    private void assertOneWarnWithoutStackTrace() {
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.WARN);
        assertThat(appender.list.get(0).getThrowableProxy()).isNull();
    }
}
