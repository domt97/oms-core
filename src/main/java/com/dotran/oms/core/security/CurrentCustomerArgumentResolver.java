package com.dotran.oms.core.security;

import com.dotran.oms.core.domain.id.CustomerId;
import com.dotran.oms.core.domain.id.UserId;
import com.dotran.oms.core.exception.ForbiddenException;
import com.dotran.oms.core.exception.UnauthenticatedException;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * {@link CurrentCustomer}: the user of the token ({@link CurrentUserArgumentResolver}, audience checked); no user → 401, a
 * {@code sub} that is not a UUID → 403. Not a bean: build it with {@link OmsSecurity#currentCustomerResolver()}.
 */
public final class CurrentCustomerArgumentResolver implements HandlerMethodArgumentResolver {

    private final CurrentUserArgumentResolver currentUser;

    CurrentCustomerArgumentResolver(CurrentUserArgumentResolver currentUser) {
        this.currentUser = currentUser;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(CurrentCustomer.class)
                && CustomerId.class.equals(parameter.getParameterType());
    }

    @Override
    public CustomerId resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                      NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        UserId user = currentUser.resolveArgument(parameter, mavContainer, webRequest, binderFactory);
        if (user == null) {
            throw new UnauthenticatedException();
        }
        return CustomerIds.parse(user.getValue()).orElseThrow(ForbiddenException::new);
    }
}
