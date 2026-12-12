package com.dotran.oms.core.exception;

/**
 * The request needs a signed-in user and has none (401, code {@code UNAUTHENTICATED}), e.g. a {@code @CurrentUser}
 * parameter on a path that lets anonymous requests through. Not a {@link BusinessException}: no business rule was broken.
 */
public class UnauthenticatedException extends RuntimeException {

    public static final String CODE = "UNAUTHENTICATED";

    public UnauthenticatedException() {
        this("Authentication required");
    }

    public UnauthenticatedException(String message) {
        super(message);
    }

    public String getCode() {
        return CODE;
    }
}
