package com.dotran.oms.core.security;

import io.swagger.v3.oas.annotations.Parameter;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The signed-in customer, a {@code CustomerId} from the token's {@code sub}. Always the <b>first</b> parameter of a
 * handler: arguments are resolved in order, so a token whose {@code sub} is not a UUID is 403 before the body is read.
 * No user token, or a service token on {@code /internal}: 401. The parameter's type must be {@code CustomerId}: with any
 * other type the annotation is not applied and Spring would read the value from the request.
 * Registered by {@link OmsSecurity#currentCustomerResolver()}.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Parameter(hidden = true)
public @interface CurrentCustomer {
}
