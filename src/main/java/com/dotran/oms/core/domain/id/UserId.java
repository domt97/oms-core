package com.dotran.oms.core.domain.id;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * A platform user: the {@code sub} of an access token issued by the identity provider (ADR 0008). Opaque, never parsed.
 * JSON is a plain string (unlike {@link SKU}), as in the {@code MerchantMemberChanged} contract and the REST APIs.
 */
public class UserId extends BaseId<String> {

    /** The longest id accepted; Keycloak ids are 36-character UUIDs. */
    public static final int MAX_LENGTH = 255;

    public static UserId of(String value) {
        return new UserId(value);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public UserId(String value) {
        super(requireValid(value));
    }

    @Override
    @JsonValue
    public String getValue() {
        return super.getValue();
    }

    /**
     * True for 1 to {@value #MAX_LENGTH} characters with no ISO control character and no line or paragraph separator
     * (U+2028, U+2029). Never throws.
     */
    public static boolean isValid(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return getValue();
    }

    private static String requireValid(String value) {
        if (!isValid(value)) {
            throw new IllegalArgumentException("A user id has 1 to " + MAX_LENGTH
                    + " characters and no control characters");
        }
        return value;
    }
}
