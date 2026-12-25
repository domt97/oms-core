package com.dotran.oms.core.security;

import com.dotran.oms.core.domain.id.CustomerId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CustomerIds.parse")
class CustomerIdsTest {

    private static final String ID = "3f2b8c1e-5d4a-4b6f-9e7c-0a1b2c3d4e5f";

    @Test
    @DisplayName("a full UUID, in any letter case")
    void uuid() {
        assertThat(CustomerIds.parse(ID)).contains(CustomerId.of(UUID.fromString(ID)));
        assertThat(CustomerIds.parse(ID.toUpperCase())).contains(CustomerId.of(UUID.fromString(ID)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "1-1-1-1-1", "user-42", " 3f2b8c1e-5d4a-4b6f-9e7c-0a1b2c3d4e5f",
            "3f2b8c1e-5d4a-4b6f-9e7c-0a1b2c3d4e5f\n", "3f2b8c1e5d4a4b6f9e7c0a1b2c3d4e5f"})
    @DisplayName("anything else is empty")
    void other(String text) {
        assertThat(CustomerIds.parse(text)).isEmpty();
    }
}
