package com.dotran.oms.core.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("InternalAccess binds at app.security as the services' own class did")
class InternalAccessBindingTest {

    @Test
    void binds() {
        InternalAccess access = new InternalAccess();
        new Binder(new MapConfigurationPropertySource(Map.of(
                "app.security.internal-access[0].path", "POST /internal/v1/store/cart-items",
                "app.security.internal-access[0].clients[0]", "cart-service",
                "app.security.internal-access[1].path", "GET /internal/v1/store/x/*",
                "app.security.internal-access[1].clients[0]", "order-service",
                "app.security.internal-access[1].clients[1]", "ops")))
                .bind("app.security", Bindable.ofInstance(access));

        assertThat(access.getInternalAccess()).extracting(InternalAccess.Entry::getPath)
                .containsExactly("POST /internal/v1/store/cart-items", "GET /internal/v1/store/x/*");
        assertThat(access.getInternalAccess().get(1).getClients()).isEqualTo(List.of("order-service", "ops"));
        assertThatCode(access::validate).doesNotThrowAnyException();
    }

    @Test
    void aListWithAGapCannotBeBound() {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "app.security.internal-access[1].path", "POST /internal/v1/store/cart-items")));
        assertThatThrownBy(() -> binder.bind("app.security", Bindable.ofInstance(new InternalAccess())))
                .isInstanceOf(BindException.class);
    }
}
