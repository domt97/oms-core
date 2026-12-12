package com.dotran.oms.core.security;

import com.dotran.oms.core.domain.id.UserId;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/** A user token must have a {@code sub} that is a valid {@link UserId}. */
final class SubjectValidator implements OAuth2TokenValidator<Jwt> {

    private static final OAuth2Error BAD_SUBJECT =
            new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "The token has no valid subject", null);

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        return UserId.isValid(jwt.getSubject())
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(BAD_SUBJECT);
    }
}
