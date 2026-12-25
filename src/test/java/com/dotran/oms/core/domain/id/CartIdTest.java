package com.dotran.oms.core.domain.id;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@DisplayName("CartId")
class CartIdTest {

    @Test
    @DisplayName("equal by value, new ids differ, null is refused")
    void value() {
        UUID value = UUID.randomUUID();
        assertThat(CartId.of(value)).isEqualTo(new CartId(value)).hasSameHashCodeAs(new CartId(value));
        assertThat(CartId.of(value).getValue()).isEqualTo(value);
        assertThat(CartId.newCartId()).isNotEqualTo(CartId.newCartId());
        assertThatIllegalArgumentException().isThrownBy(() -> CartId.of(null));
    }
}
