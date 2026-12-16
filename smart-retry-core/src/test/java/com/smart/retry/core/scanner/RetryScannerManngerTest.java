package com.smart.retry.core.scanner;
import com.smart.retry.common.SmartRetryRunFlag;
import com.smart.retry.common.scanner.RetryScanner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetryScannerManngerTest {

    private RetryScannerMannger manager;

    @BeforeEach
    void setUp() {
        manager = new RetryScannerMannger();
        manager.setApplicationContext(new StaticApplicationContext());
        SmartRetryRunFlag.setFlag(false);
    }

    @AfterEach
    void cleanUp() {
        SmartRetryRunFlag.setFlag(false);
    }

    @Test
    void onApplicationReadyRunsScanExactlyOnce() {
        CountingScanner scanner = new CountingScanner();
        RetryScannerMannger observed = scannerBind(scanner);

        observed.onApplicationReady();
        observed.onApplicationReady();
        observed.onApplicationReady();

        assertEquals(1, scanner.calls());
        assertTrue(SmartRetryRunFlag.getFlag());
    }

    @Test
    void concurrentReadyEventsStillScanOnce() throws Exception {
        CountingScanner scanner = new CountingScanner();
        RetryScannerMannger observed = scannerBind(scanner);

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int i = 0; i < threads; i++) {
            pool.execute(() -> {
                try {
                    start.await();
                    observed.onApplicationReady();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdownNow();

        // synchronized 加 flag 的组合必须保证并发下也只扫描一次
        assertEquals(1, scanner.calls());
    }

    @Test
    void flagStaysFalseBeforeReadyEvent() {
        assertFalse(SmartRetryRunFlag.getFlag());
    }

    /**
     * onApplicationReady 内部会调 scan(context)，而 scan 是 public，子类可直接覆写为计数器。
     */
    private RetryScannerMannger scannerBind(CountingScanner scanner) {
        RetryScannerMannger observed = new RetryScannerMannger() {
            @Override
            public void scan(ApplicationContext context) {
                scanner.scan(context);
            }
        };
        observed.setApplicationContext(new StaticApplicationContext());
        return observed;
    }

    private static final class CountingScanner implements RetryScanner {

        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public void scan(ApplicationContext applicationContext) {
            calls.incrementAndGet();
        }

        int calls() {
            return calls.get();
        }
    }
}

