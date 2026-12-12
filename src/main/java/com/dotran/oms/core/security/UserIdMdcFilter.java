package com.dotran.oms.core.security;

import com.dotran.oms.core.logging.MdcKeys;
import com.dotran.oms.core.logging.MdcProperties;
import com.dotran.oms.core.logging.MdcScope;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Puts the validated token's {@code sub} into the MDC as {@code userId} for the rest of the request, when it matches
 * {@link MdcProperties#acceptsUserId(String)}. Added to the chains after the bearer-token filter; not a bean.
 */
final class UserIdMdcFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String subject = authentication instanceof JwtAuthenticationToken token ? token.getToken().getSubject() : null;
        if (!MdcProperties.acceptsUserId(subject)) {
            chain.doFilter(request, response);
            return;
        }
        try (MdcScope mdc = MdcScope.open()) {
            mdc.put(MdcKeys.USER_ID, subject);
            chain.doFilter(request, response);
        }
    }
}
