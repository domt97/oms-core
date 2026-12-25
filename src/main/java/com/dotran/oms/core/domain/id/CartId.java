package com.dotran.oms.core.domain.id;

import java.util.UUID;

/** A customer's cart, owned by cart-service; with its version, the key of a checkout (ADR 0007, ADR 0011). */
public class CartId extends BaseId<UUID> {

    public CartId(UUID value) {
        super(requireValue(value));
    }

    public static CartId of(UUID value) {
        return new CartId(value);
    }

    public static CartId newCartId() {
        return new CartId(UUID.randomUUID());
    }

    private static UUID requireValue(UUID value) {
        if (value == null) {
            throw new IllegalArgumentException("CartId must not be null");
        }
        return value;
    }
}
