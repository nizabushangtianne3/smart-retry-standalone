package com.smart.retry.web.config;

import com.smart.retry.web.controller.DashboardController;
import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.service.DashboardService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WebSecurityMockMvcTest {

    private static final String USERNAME = "test-admin";
    private static final String PASSWORD = "Synthetic-Local-Test-Password-42";

    private AnnotationConfigApplicationContext context;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("server.address", "127.0.0.1")
                .withProperty("smart.retry.web.security.username", USERNAME)
                .withProperty("smart.retry.web.security.password", PASSWORD);
        context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        context.register(TestConfiguration.class);
        context.refresh();
        mockMvc = MockMvcBuilders.standaloneSetup(context.getBean(DashboardController.class))
                .addFilters(context.getBean("springSecurityFilterChain", FilterChainProxy.class))
                .build();
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void apiWithoutCredentialsReturns401() throws Exception {
        mockMvc.perform(get("/api/dashboard/data"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"Realm\""));
    }

    @Test
    void apiWithCorrectBasicCredentialsIsAccessible() throws Exception {
        mockMvc.perform(get("/api/dashboard/data").header(HttpHeaders.AUTHORIZATION, basic(PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void apiWithIncorrectBasicCredentialsReturns401() throws Exception {
        mockMvc.perform(get("/api/dashboard/data").header(HttpHeaders.AUTHORIZATION, basic("wrong-password")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void arbitraryOriginDoesNotReceiveCorsPermission() throws Exception {
        mockMvc.perform(get("/api/dashboard/data")
                        .header(HttpHeaders.ORIGIN, "https://untrusted.example")
                        .header(HttpHeaders.AUTHORIZATION, basic(PASSWORD)))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    @Test
    void allowedOriginPreflightReturnsExactOriginAndCredentials() throws Exception {
        mockMvc.perform(options("/api/dashboard/data")
                        .header(HttpHeaders.ORIGIN, "http://localhost:3000")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:3000"))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"));
    }

    @Test
    void staticPageIsNotProtectedByApiAuthentication() throws Exception {
        mockMvc.perform(get("/index.html"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
    }

    private static String basic(String password) {
        String credentials = USERNAME + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    @Configuration
    @EnableWebSecurity
    @Import({WebSecurityConfig.class, DashboardController.class})
    static class TestConfiguration {

        @Bean
        RetryTaskDao retryTaskDao() {
            RetryTaskDao dao = mock(RetryTaskDao.class);
            when(dao.countTaskStatusDistribution()).thenReturn(Collections.emptyList());
            when(dao.countTaskBacklogByType()).thenReturn(Collections.emptyList());
            when(dao.getDeadLetterTrend(24)).thenReturn(Collections.emptyList());
            return dao;
        }

        @Bean
        RetryShardingDao retryShardingDao() {
            RetryShardingDao dao = mock(RetryShardingDao.class);
            when(dao.getShardingDistribution()).thenReturn(Collections.emptyList());
            when(dao.getInstanceHeartbeats()).thenReturn(Collections.emptyList());
            return dao;
        }

        @Bean
        DashboardService dashboardService(RetryShardingDao shardingDao, RetryTaskDao taskDao) {
            return new DashboardService(shardingDao, taskDao);
        }
    }
}
