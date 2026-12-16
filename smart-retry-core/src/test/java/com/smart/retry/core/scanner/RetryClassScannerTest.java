package com.smart.retry.core.scanner;

import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.annotation.RetryOnClass;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.constant.RetryTaskTypeEnum;
import com.smart.retry.common.exception.RetryException;
import com.smart.retry.core.cache.RetryCache;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryClassScannerTest {

    private RetryClassScanner scanner;

    @BeforeEach
    void setUp() {
        scanner = new RetryClassScanner();
        RetryCache.getAll().clear();
    }

    @AfterEach
    void cleanUp() {
        RetryCache.getAll().clear();
    }

    @Test
    void scanRegistersTaskForAnnotatedListener() {
        StaticApplicationContext context = contextWith("sampleBean", new ListeningSample());

        scanner.scan(context);

        assertNotNull(RetryCache.get("sample-code"));
        assertEquals(RetryTaskTypeEnum.CLASS, RetryCache.get("sample-code").getRetryType());
        assertEquals(ListeningSample.class.getName(),
                RetryCache.get("sample-code").getTargetObj().getClass().getName());
    }

    @Test
    void registeredTaskCarriesConsumeMethod() throws Exception {
        StaticApplicationContext context = contextWith("sampleBean", new ListeningSample());

        scanner.scan(context);

        Method registered = RetryCache.get("sample-code").getMethod();
        assertNotNull(registered);
        assertEquals("consume", registered.getName());
    }

    @Test
    void scanSkipsBeanThatDoesNotImplementListener() {
        StaticApplicationContext context = contextWith("notAListener", new PlainSample());

        scanner.scan(context);

        assertNull(RetryCache.get("plain-code"));
    }

    @Test
    void scanSkipsListenerWithoutAnnotationOnItsOwnClass() {
        StaticApplicationContext context = contextWith("inherited", new UnannotatedChild());

        scanner.scan(context);

        assertNull(RetryCache.get("child-code"));
    }

    @Test
    void scanLeavesCacheEmptyWhenNoAnnotatedBeanExists() {
        StaticApplicationContext context = contextWith("bare", new Object());

        scanner.scan(context);

        assertTrue(RetryCache.getAll().isEmpty());
    }

    @Test
    void secondRegistrationOfSameTaskCodeIsRejected() {
        StaticApplicationContext context = contextWith("sampleBean", new ListeningSample());

        scanner.scan(context);
        assertThrows(RetryException.class, () -> scanner.scan(context));
    }

    private static StaticApplicationContext contextWith(String beanName, Object bean) {
        StaticApplicationContext context = new StaticApplicationContext();
        context.getDefaultListableBeanFactory().registerSingleton(beanName, bean);
        return context;
    }

    @RetryOnClass(taskCode = "sample-code")
    static class ListeningSample implements RetryLinstener<String> {

        @Override
        public ExecuteResultStatus consume(String param) {
            return ExecuteResultStatus.SUCCESS;
        }
    }

    @RetryOnClass(taskCode = "plain-code")
    static class PlainSample {
    }

    static class UnannotatedChild implements RetryLinstener<String> {

        @Override
        public ExecuteResultStatus consume(String param) {
            return ExecuteResultStatus.SUCCESS;
        }
    }
}