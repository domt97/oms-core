package com.dotran.oms.core.domain.id;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("UserId")
class UserIdTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("1 to 255 characters without control characters are valid")
    void limits() {
        assertThat(UserId.isValid("a")).isTrue();
        assertThat(UserId.isValid("x".repeat(255))).isTrue();
        assertThat(UserId.isValid("4f9c2a1e-0d6b-4c7a-9b1f-2e3d4c5b6a70")).isTrue();
        assertThat(UserId.isValid(null)).isFalse();
        assertThat(UserId.isValid("")).isFalse();
        assertThat(UserId.isValid("x".repeat(256))).isFalse();
        assertThat(UserId.isValid("a\nb")).isFalse();
        assertThat(UserId.isValid("a\u0000b")).isFalse();
        assertThat(UserId.isValid("a\u0085b")).isFalse();
        assertThat(UserId.isValid("a\u2028b")).isFalse();
        assertThat(UserId.isValid("a\u2029b")).isFalse();
    }

    @Test
    @DisplayName("an invalid value cannot be built")
    void constructorRejects() {
        assertThatThrownBy(() -> UserId.of("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UserId.of(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UserId.of("x".repeat(256))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("JSON is a plain string, both ways; an invalid value fails to read")
    void json() throws Exception {
        UserId id = UserId.of("user-1");

        assertThat(mapper.writeValueAsString(id)).isEqualTo("\"user-1\"");
        assertThat(mapper.readValue("\"user-1\"", UserId.class)).isEqualTo(id);
        assertThatThrownBy(() -> mapper.readValue("\"\"", UserId.class)).isInstanceOf(Exception.class);
    }

    @Test
    @DisplayName("equal by value; toString is the value")
    void equality() {
        assertThat(UserId.of("u")).isEqualTo(UserId.of("u")).hasSameHashCodeAs(UserId.of("u"));
        assertThat(UserId.of("u").toString()).isEqualTo("u");
    }
}
