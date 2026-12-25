package com.dotran.oms.core.security;

import com.dotran.oms.core.domain.id.CustomerId;
import lombok.experimental.UtilityClass;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** A customer id as text, from a token's {@code sub} or a request header. */
@UtilityClass
public class CustomerIds {

    /** {@code UUID.fromString} alone also takes shortened texts such as {@code 1-1-1-1-1}. */
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** Empty when {@code text} is null or not a full UUID. */
    public static Optional<CustomerId> parse(String text) {
        return text != null && UUID_TEXT.matcher(text).matches()
                ? Optional.of(CustomerId.of(UUID.fromString(text))) : Optional.empty();
    }
}
