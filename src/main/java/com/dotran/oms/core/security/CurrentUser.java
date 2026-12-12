package com.dotran.oms.core.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Injects the signed-in user as a {@link com.dotran.oms.core.domain.id.UserId} controller parameter: the {@code sub} of
 * a user token (audience {@code oms-api}). A service token on {@code /internal} is never a user. Without a user, a
 * required parameter answers 401 {@code UNAUTHENTICATED}; an optional one is {@code null}.
 * Registered by {@link OmsSecurity#currentUserResolver()}.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface CurrentUser {

    boolean required() default true;
}
