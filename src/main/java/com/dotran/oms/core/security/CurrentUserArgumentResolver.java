package com.dotran.oms.core.security;

import com.dotran.oms.core.domain.id.UserId;
import com.dotran.oms.core.exception.UnauthenticatedException;
import org.springframework.core.MethodParameter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.List;

/** Resolves {@link CurrentUser} {@link UserId} parameters. Not a bean: build it with {@link OmsSecurity#currentUserResolver()}. */
public final class CurrentUserArgumentResolver implements HandlerMethodArgumentResolver {

    private final String userAudience;

    CurrentUserArgumentResolver(String userAudience) {
        this.userAudience = userAudience;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(CurrentUser.class) && UserId.class.equals(parameter.getParameterType());
    }

    @Override
    public UserId resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        UserId user = currentUser();
        CurrentUser annotation = parameter.getParameterAnnotation(CurrentUser.class);
        if (user == null && annotation != null && annotation.required()) {
            throw new UnauthenticatedException();
        }
        return user;
    }

    private UserId currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken token) || !authentication.isAuthenticated()) {
            return null;
        }
        List<String> audiences = token.getToken().getAudience();
        String subject = token.getToken().getSubject();
        if (audiences == null || !audiences.contains(userAudience) || !UserId.isValid(subject)) {
            return null;
        }
        return UserId.of(subject);
    }
}
