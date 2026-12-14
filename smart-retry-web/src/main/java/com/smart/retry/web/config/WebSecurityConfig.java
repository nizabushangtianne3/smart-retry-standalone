package com.smart.retry.web.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Configuration
@EnableConfigurationProperties(WebSecurityProperties.class)
public class WebSecurityConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSecurityConfig.class);
    private static final Set<String> DEFAULT_WEAK_PASSWORDS = Set.of(
            "admin", "admin123", "changeme", "password", "password123",
            "root", "smart-retry", "smartretry", "123456", "12345678", "123456789");

    public WebSecurityConfig(WebSecurityProperties properties, Environment environment) {
        String serverAddress = environment.getProperty("server.address", "127.0.0.1");
        boolean loopback = isLoopback(serverAddress);
        WebSecurityProperties.Security security = properties.getSecurity();
        if (!security.isEnabled()) {
            if (!loopback) {
                throw new IllegalStateException(
                        "smart.retry.web.security.enabled=false is only allowed on a loopback server.address");
            }
            LOGGER.warn("Smart Retry Web authentication is DISABLED for local development on {}. "
                    + "Do not use this configuration on a shared or remotely reachable host.", serverAddress);
        } else {
            validateCredentials(security, loopback);
        }
        validateAllowedOrigins(properties.getCors().getAllowedOrigins());
    }

    @Bean
    @ConditionalOnProperty(prefix = "smart.retry.web.security", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    SecurityFilterChain protectedApiSecurityFilterChain(HttpSecurity http,
                                                         AuthenticationProvider authenticationProvider,
                                                         CorsConfigurationSource corsConfigurationSource) throws Exception {
        http.securityMatcher(new AntPathRequestMatcher("/api/**"))
                .authenticationProvider(authenticationProvider)
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
                .httpBasic(Customizer.withDefaults());
        return http.build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "smart.retry.web.security", name = "enabled", havingValue = "false")
    SecurityFilterChain localDevelopmentSecurityFilterChain(HttpSecurity http,
                                                             CorsConfigurationSource corsConfigurationSource) throws Exception {
        http.securityMatcher(new AntPathRequestMatcher("/api/**"))
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());
        return http.build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "smart.retry.web.security", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    UserDetailsService webUserDetailsService(WebSecurityProperties properties,
                                              PasswordEncoder passwordEncoder) {
        WebSecurityProperties.Security security = properties.getSecurity();
        return new InMemoryUserDetailsManager(User.withUsername(security.getUsername())
                .password(passwordEncoder.encode(security.getPassword()))
                .roles("ADMIN")
                .build());
    }

    @Bean
    @ConditionalOnProperty(prefix = "smart.retry.web.security", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    AuthenticationProvider webAuthenticationProvider(UserDetailsService webUserDetailsService,
                                                      PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(webUserDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return provider;
    }

    @Bean
    PasswordEncoder webPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    CorsConfigurationSource webCorsConfigurationSource(WebSecurityProperties properties) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(properties.getCors().getAllowedOrigins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }

    private static void validateCredentials(WebSecurityProperties.Security security, boolean loopback) {
        if (security.getUsername() == null || security.getUsername().isBlank()) {
            throw new IllegalStateException("smart.retry.web.security.username must not be blank");
        }
        String password = security.getPassword();
        if (password == null || password.isBlank()) {
            throw new IllegalStateException(
                    "SMART_RETRY_WEB_SECURITY_PASSWORD must be configured; no default password is provided");
        }
        if (loopback) {
            return;
        }
        String normalized = password.trim().toLowerCase(Locale.ROOT);
        if (DEFAULT_WEAK_PASSWORDS.contains(normalized)
                || password.equals(security.getUsername())
                || password.length() < 16
                || characterCategoryCount(password) < 3) {
            throw new IllegalStateException("Non-loopback deployment requires a password of at least 16 characters "
                    + "containing at least three character categories and no default weak password");
        }
    }

    private static int characterCategoryCount(String password) {
        int categories = 0;
        if (password.chars().anyMatch(Character::isLowerCase)) {
            categories++;
        }
        if (password.chars().anyMatch(Character::isUpperCase)) {
            categories++;
        }
        if (password.chars().anyMatch(Character::isDigit)) {
            categories++;
        }
        if (password.chars().anyMatch(character -> !Character.isLetterOrDigit(character))) {
            categories++;
        }
        return categories;
    }

    private static boolean isLoopback(String serverAddress) {
        if (serverAddress == null || serverAddress.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(serverAddress.trim()).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            throw new IllegalStateException("Unable to resolve server.address: " + serverAddress, exception);
        }
    }

    private static void validateAllowedOrigins(List<String> allowedOrigins) {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            return;
        }
        for (String origin : allowedOrigins) {
            if (origin == null || origin.isBlank() || origin.contains("*") || "null".equalsIgnoreCase(origin)) {
                throw new IllegalStateException("CORS allowed origins must be explicit HTTP(S) origins");
            }
            try {
                URI uri = URI.create(origin);
                boolean http = "http".equalsIgnoreCase(uri.getScheme())
                        || "https".equalsIgnoreCase(uri.getScheme());
                if (!http || uri.getHost() == null || uri.getUserInfo() != null
                        || (uri.getPath() != null && !uri.getPath().isEmpty())
                        || uri.getQuery() != null || uri.getFragment() != null) {
                    throw new IllegalStateException("Invalid CORS allowed origin: " + origin);
                }
            } catch (IllegalArgumentException exception) {
                throw new IllegalStateException("Invalid CORS allowed origin: " + origin, exception);
            }
        }
    }
}
