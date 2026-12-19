package com.smart.retry.web.config;

import jakarta.servlet.ServletContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.resource.CachingResourceResolver;
import org.springframework.web.servlet.resource.PathResourceResolver;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.web.servlet.resource.ResourceResolver;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

class WebConfigResourceResolverTest {

    private PathResourceResolver resolver;
    private ResourceHttpRequestHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        WebConfig webConfig = new WebConfig();
        RecordingRegistry registry = new RecordingRegistry(
                mock(ApplicationContext.class), mock(ServletContext.class));
        webConfig.addResourceHandlers(registry);
        ResourceHandlerRegistration registration =
                registry.lastRegistration;
        handler = reflectRequestHandler(registration);
        List<ResourceResolver> resolvers = handler.getResourceResolvers();
        assertEquals(2, resolvers.size());
        assertSame(CachingResourceResolver.class, resolvers.get(0).getClass());
        assertTrue(resolvers.get(1) instanceof PathResourceResolver);
        resolver = (PathResourceResolver) resolvers.get(1);
        assertRegistrationLocations(registration);
    }

    @Test
    void existingStaticResourceIsReturnedUnchanged() throws Exception {
        Resource expected = resolve("index.html");

        assertNotNull(expected);
        assertSame(ClassPathResource.class, expected.getClass());
        assertEqualsPath(expected, "static/index.html");
    }

    @Test
    void frontendRouteFallsBackToIndexHtml() throws Exception {
        Resource expected = resolve("dashboard");

        assertNotNull(expected);
        assertEqualsPath(expected, "static/index.html");
    }

    @Test
    void apiPathIsNotServedByStaticResolver() throws Exception {
        assertNull(resolve("api/dashboard/data"));
    }

    @Test
    void scriptStylesAndFontsAreNotServedByFallback() throws Exception {
        assertNull(resolve("missing.js"));
        assertNull(resolve("missing.css"));
        assertNull(resolve("fonts/missing.woff2"));
        assertNull(resolve("images/missing.png"));
    }

    private Resource resolve(String resourcePath) throws Exception {
        Method method = PathResourceResolver.class.getDeclaredMethod("getResource",
                String.class, Resource.class);
        method.setAccessible(true);
        return (Resource) method.invoke(resolver, resourcePath,
                new ClassPathResource("/static/"));
    }

    private void assertEqualsPath(Resource actual, String expectedPath) throws Exception {
        assertEquals(expectedPath, ((ClassPathResource) actual).getPath());
    }

    private ResourceHttpRequestHandler reflectRequestHandler(
            ResourceHandlerRegistration registration) throws Exception {
        Method method = ResourceHandlerRegistration.class.getDeclaredMethod("getRequestHandler");
        method.setAccessible(true);
        return (ResourceHttpRequestHandler) method.invoke(registration);
    }

    private void assertRegistrationLocations(
            ResourceHandlerRegistration registration) throws Exception {
        Field field = ResourceHandlerRegistration.class.getDeclaredField("locationValues");
        field.setAccessible(true);
        List<String> locations = (List<String>) field.get(registration);
        assertEquals(1, locations.size());
        assertEquals("classpath:/static/", locations.get(0));
    }

    private static final class RecordingRegistry extends ResourceHandlerRegistry {
        private ResourceHandlerRegistration lastRegistration;

        private RecordingRegistry(ApplicationContext applicationContext, ServletContext servletContext) {
            super(applicationContext, servletContext);
        }

        @Override
        public ResourceHandlerRegistration addResourceHandler(String... patterns) {
            lastRegistration = super.addResourceHandler(patterns);
            return lastRegistration;
        }
    }
}
