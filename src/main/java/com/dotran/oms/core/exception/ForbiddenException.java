package com.dotran.oms.core.exception;

/**
 * The caller is signed in but may not do this (403, code {@code FORBIDDEN}), e.g. not a member of the merchant or the
 * wrong merchant role (ADR 0008). Use 404 instead when the caller must not learn that the resource exists.
 */
public class ForbiddenException extends BusinessException {

    public static final String CODE = "FORBIDDEN";

    public ForbiddenException() {
        this("Forbidden");
    }

    public ForbiddenException(String message) {
        super(message, CODE);
    }
}
