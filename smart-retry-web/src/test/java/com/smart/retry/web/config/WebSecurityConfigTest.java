package com.smart.retry.web.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSecurityConfigTest {

    @Test
    void defaultsEnableAuthenticationAndUseExactLocalCorsOrigins() {
        WebSecurityProperties properties = new WebSecurityProperties();

        assertTrue(properties.getSecurity().isEnabled());
        assertEquals(List.of("http://localhost:3000", "http://127.0.0.1:3000"),
                properties.getCors().getAllowedOrigins());
    }

    @Test
    void localDevelopmentMayExplicitlyDisableAuthentication() {
        WebSecurityProperties properties = properties(false, "");

        assertDoesNotThrow(() -> configuration(properties, "127.0.0.1"));
        assertDoesNotThrow(() -> configuration(properties, "::1"));
    }

    @Test
    void nonLoopbackDeploymentRequiresAuthenticationAndStrongPassword() {
        assertThrows(IllegalStateException.class,
                () -> configuration(properties(false, ""), "0.0.0.0"));
        assertThrows(IllegalStateException.class,
                () -> configuration(properties(true, ""), "0.0.0.0"));
        assertThrows(IllegalStateException.class,
                () -> configuration(properties(true, "admin123"), "0.0.0.0"));
        assertThrows(IllegalStateException.class,
                () -> configuration(properties(true, "all-lowercase-long-password"), "0.0.0.0"));
        assertThrows(IllegalStateException.class,
                () -> configuration(properties(true, "admin"), "192.0.2.10"));
    }

    @Test
    void nonLoopbackDeploymentAcceptsStrongConfiguredPassword() {
        assertDoesNotThrow(() -> configuration(
                properties(true, "Synthetic-Test-Password-42"), "0.0.0.0"));
    }

    @Test
    void loopbackDeploymentStillRequiresExplicitPasswordWhenEnabled() {
        assertThrows(IllegalStateException.class,
                () -> configuration(properties(true, ""), "127.0.0.1"));
    }

    @Test
    void corsRejectsWildcardCredentialsAndNonOriginValues() {
        WebSecurityProperties properties = properties(true, "local-test-only");
        properties.getCors().setAllowedOrigins(List.of("*"));
        assertThrows(IllegalStateException.class, () -> configuration(properties, "127.0.0.1"));

        properties.getCors().setAllowedOrigins(List.of("https://user:secret@example.com"));
        assertThrows(IllegalStateException.class, () -> configuration(properties, "127.0.0.1"));

        properties.getCors().setAllowedOrigins(List.of("null"));
        assertThrows(IllegalStateException.class, () -> configuration(properties, "127.0.0.1"));
    }

    private static WebSecurityConfig configuration(WebSecurityProperties properties, String serverAddress) {
        MockEnvironment environment = new MockEnvironment().withProperty("server.address", serverAddress);
        return new WebSecurityConfig(properties, environment);
    }

    private static WebSecurityProperties properties(boolean enabled, String password) {
        WebSecurityProperties properties = new WebSecurityProperties();
        properties.getSecurity().setEnabled(enabled);
        properties.getSecurity().setPassword(password);
        return properties;
    }
}
