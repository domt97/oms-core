package com.dotran.oms.core.security;

import com.dotran.oms.core.logging.LogSanitizer;
import com.dotran.oms.core.rest.ErrorResponse;
import com.dotran.oms.core.security.SecurityDenialListener.DenialReason;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Writes every security denial as an {@link ErrorResponse} (401, 403 or 503) with the application's
 * {@link ObjectMapper}, logs one WARN line (path, reason, exception class; never the token or a decoder message) and
 * tells the {@link SecurityDenialListener}. Used as entry point, access-denied handler and bearer-token failure handler.
 */
@Slf4j
final class SecurityErrorHandler implements AuthenticationEntryPoint, AccessDeniedHandler, AuthenticationFailureHandler {

    static final String CODE_UNAUTHENTICATED = "UNAUTHENTICATED";
    static final String CODE_FORBIDDEN = "FORBIDDEN";
    static final String CODE_AUTH_UNAVAILABLE = "AUTH_UNAVAILABLE";

    private final ObjectMapper objectMapper;
    private final SecurityDenialListener listener;
    private final OmsTokenKeys keys;

    SecurityErrorHandler(ObjectMapper objectMapper, SecurityDenialListener listener, OmsTokenKeys keys) {
        this.objectMapper = objectMapper;
        this.listener = listener;
        this.keys = keys;
    }

    /** 401: no token, or (through {@link #onAuthenticationFailure}) an invalid one. */
    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
            throws IOException {
        boolean invalid = exception instanceof OAuth2AuthenticationException
                || exception instanceof AuthenticationServiceException;
        DenialReason reason = invalid ? DenialReason.INVALID_TOKEN : DenialReason.MISSING_TOKEN;
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, invalid ? "Bearer error=\"invalid_token\"" : "Bearer");
        write(request, response, HttpStatus.UNAUTHORIZED, CODE_UNAUTHENTICATED,
                invalid ? "Invalid token" : "Authentication required", reason, exception);
    }

    /** 403: a valid token without the role or client the path needs. */
    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException exception)
            throws IOException {
        write(request, response, HttpStatus.FORBIDDEN, CODE_FORBIDDEN, "Access denied", DenialReason.FORBIDDEN,
                exception);
    }

    /** The bearer-token filter failed: 503 only when no signing key is usable, 401 for everything else. */
    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
                                        AuthenticationException exception) throws IOException {
        if (exception instanceof AuthenticationServiceException && causedByMissingKeys(exception)) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(keys.retryAfterSeconds()));
            write(request, response, HttpStatus.SERVICE_UNAVAILABLE, CODE_AUTH_UNAVAILABLE,
                    "Authentication is unavailable, try again later", DenialReason.KEYS_UNAVAILABLE, exception);
            return;
        }
        commence(request, response, exception);
    }

    private static boolean causedByMissingKeys(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof KeysUnavailableException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    private void write(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String code,
                       String message, DenialReason reason, Exception exception) throws IOException {
        log.warn("Request denied: {} {} reason={} status={} exception={}", request.getMethod(),
                LogSanitizer.escape(request.getRequestURI()), reason, status.value(),
                exception.getClass().getSimpleName());
        try {
            listener.denied(reason, request.getMethod(), request.getRequestURI());
        } catch (RuntimeException e) {
            log.warn("Security denial listener failed: {}", e.getClass().getSimpleName());
        }
        ErrorResponse body = ErrorResponse.builder()
                .timestamp(Instant.now())
                .status(status.value())
                .error(message)
                .code(code)
                .path(request.getRequestURI())
                .build();
        response.setStatus(status.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), body);
    }
}
