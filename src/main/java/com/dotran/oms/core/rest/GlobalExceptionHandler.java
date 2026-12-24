package com.dotran.oms.core.rest;

import com.dotran.oms.core.logging.LogSanitizer;
import com.dotran.oms.core.exception.BusinessException;
import com.dotran.oms.core.exception.ForbiddenException;
import com.dotran.oms.core.exception.UnauthenticatedException;
import com.dotran.oms.core.exception.NotFoundException;
import com.dotran.oms.core.exception.ValidationException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.NonNull;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final int MAX_LOGGED_FAILURES = 20;

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ErrorResponse handleUnexpected(Exception ex, HttpServletRequest request) {
        this.logError(ex);

        return ErrorResponse.builder()
                .error("Internal Server Error")
                .timestamp(Instant.now())
                .status(HttpStatus.INTERNAL_SERVER_ERROR.value())
                .path(request.getRequestURI())
                .build();
    }

    @ExceptionHandler(value = {NotFoundException.class})
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ErrorResponse notFoundException(NotFoundException ex, HttpServletRequest request) {
        this.logError(ex);

        return ErrorResponse.builder()
                .error(ex.getMessage())
                .timestamp(Instant.now())
                .status(HttpStatus.NOT_FOUND.value())
                .path(request.getRequestURI())
                .build();
    }

    @ExceptionHandler(value = {ValidationException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ErrorResponse validationException(ValidationException ex, HttpServletRequest request) {
        this.logError(ex);

        return ErrorResponse.builder()
                .error(ex.getMessage())
                .timestamp(Instant.now())
                .status(HttpStatus.BAD_REQUEST.value())
                .path(request.getRequestURI())
                .build();
    }

    @ExceptionHandler(value = {BusinessException.class})
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public ErrorResponse businessException(BusinessException ex, HttpServletRequest request) {
        this.logError(ex);

        return errorResponse(HttpStatus.UNPROCESSABLE_ENTITY, ex, request);
    }

    @ExceptionHandler(value = {ForbiddenException.class})
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public ErrorResponse forbiddenException(ForbiddenException ex, HttpServletRequest request) {
        this.logDenied(ex);

        return errorResponse(HttpStatus.FORBIDDEN, ex, request);
    }

    @ExceptionHandler(value = {UnauthenticatedException.class})
    public ResponseEntity<ErrorResponse> unauthenticatedException(UnauthenticatedException ex,
                                                                  HttpServletRequest request) {
        this.logDenied(ex);

        ErrorResponse body = ErrorResponse.builder()
                .error(ex.getMessage())
                .code(ex.getCode())
                .timestamp(Instant.now())
                .status(HttpStatus.UNAUTHORIZED.value())
                .path(request.getRequestURI())
                .build();
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer").body(body);
    }

    /**
     * The error body for {@code ex} with this status: its message, and its {@link BusinessException#getCode() code} when
     * it has one. For service handlers that answer a coded business error with another status (e.g. 409).
     */
    protected ErrorResponse errorResponse(HttpStatus status, Exception ex, HttpServletRequest request) {
        return ErrorResponse.builder()
                .error(ex.getMessage())
                .code(ex instanceof BusinessException business ? business.getCode() : null)
                .timestamp(Instant.now())
                .status(status.value())
                .path(request.getRequestURI())
                .build();
    }

    @Override
    @NonNull
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, @NonNull HttpHeaders headers,
            @NonNull HttpStatusCode status, @NonNull WebRequest request) {
        this.logInvalid(ex.getBindingResult().getAllErrors());

        // 1. Extract just the error messages (not the full ObjectError.toString())
        List<String> errorMessages = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .toList();

        // 2. Correctly cast WebRequest to get HttpServletRequest
        HttpServletRequest httpServletRequest = ((ServletWebRequest) request).getRequest();

        ErrorResponse errorDTO = ErrorResponse.builder()
                .error("Validation failed")
                .errors(errorMessages)
                .timestamp(Instant.now())
                .status(HttpStatus.BAD_REQUEST.value())
                .path(httpServletRequest.getRequestURI())
                .build();

        return new ResponseEntity<>(errorDTO, HttpStatus.BAD_REQUEST);
    }

    /**
     * One WARN line with the field and the rule of each failure, no stack trace. Never the exception, a rejected value or a
     * failure's message: they repeat what the caller typed, which can be personal data.
     */
    private void logInvalid(List<ObjectError> failures) {
        String listed = failures.stream().limit(MAX_LOGGED_FAILURES).map(GlobalExceptionHandler::fieldAndRule)
                .collect(Collectors.joining(", "));
        int more = failures.size() - MAX_LOGGED_FAILURES;
        log.warn("Validation failed: {}{}", LogSanitizer.escape(listed), more > 0 ? ", +" + more + " more" : "");
    }

    private static String fieldAndRule(ObjectError failure) {
        String rule = "[" + (failure.getCode() == null ? "invalid" : failure.getCode()) + "]";
        return failure instanceof FieldError field ? withoutKeys(field.getField()) + " " + rule : rule;
    }

    /**
     * {@code items[0].tags[1].text} as {@code items[].text}: a map key is typed by the caller, looks like a list index when
     * it is a number, and may hold brackets itself. Only what is outside the first and the last bracket is surely ours.
     */
    private static String withoutKeys(String path) {
        int open = path.indexOf('[');
        if (open < 0) {
            return path;
        }
        int close = path.lastIndexOf(']');
        return path.substring(0, open) + "[]" + (close < open ? "" : path.substring(close + 1));
    }

    /** 401 and 403 are expected traffic: one WARN line with the escaped message, no stack trace. */
    protected void logDenied(Exception ex) {
        log.warn("Denied: {} {}", ex.getClass().getSimpleName(), LogSanitizer.escape(ex.getMessage()));
    }

    protected void logError(Exception ex) {
        // The message can echo user input: the message argument is escaped. The stack trace below still prints the raw
        // message (open question 47: 4xx without stack trace). Never used for a failed @Valid (logInvalid).
        log.error("Exception: {}", LogSanitizer.escape(ex.getMessage()), ex);
    }
}
