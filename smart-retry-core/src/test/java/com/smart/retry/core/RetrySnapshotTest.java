package com.smart.retry.core;

import com.smart.retry.common.model.MethodChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetrySnapshotTest {

    @AfterEach
    void clearThreadState() {
        RetrySnapshot.removeInterceptorChain(null);
    }

    @Test
    void firstChainBecomesHeaderAndTail() throws Exception {
        MethodChain chain = chain("first");

        RetrySnapshot.setInterceptorChain(chain);

        assertSame(chain, RetrySnapshot.getChainByMethod(method("first")));
        assertTrue(chain.isHeader());
        assertTrue(chain.isTail());
    }

    @Test
    void nestedChainsAppendAndPreserveHeader() throws Exception {
        MethodChain first = chain("first");
        MethodChain second = chain("second");
        MethodChain third = chain("third");

        RetrySnapshot.setInterceptorChain(first);
        RetrySnapshot.setInterceptorChain(second);
        RetrySnapshot.setInterceptorChain(third);

        assertSame(first, RetrySnapshot.getChainByMethod(method("first")));
        assertSame(second, RetrySnapshot.getChainByMethod(method("second")));
        assertSame(third, RetrySnapshot.getChainByMethod(method("third")));
        assertTrue(first.isHeader());
        assertFalse(first.isTail());
        assertFalse(second.isHeader());
        assertFalse(second.isTail());
        assertFalse(third.isHeader());
        assertTrue(third.isTail());
    }

    @Test
    void removeTailUnlinksAndKeepsRemainingChainFindable() throws Exception {
        MethodChain first = chain("first");
        MethodChain second = chain("second");
        RetrySnapshot.setInterceptorChain(first);
        RetrySnapshot.setInterceptorChain(second);

        RetrySnapshot.removeInterceptorChain(method("second"));

        assertNull(first.getNext());
        assertSame(first, RetrySnapshot.getChainByMethod(method("first")));
        assertNull(RetrySnapshot.getChainByMethod(method("second")));
    }

    @Test
    void removeMiddleNodeBreaksLinkToTail() throws Exception {
        MethodChain first = chain("first");
        MethodChain second = chain("second");
        MethodChain third = chain("third");
        RetrySnapshot.setInterceptorChain(first);
        RetrySnapshot.setInterceptorChain(second);
        RetrySnapshot.setInterceptorChain(third);

        RetrySnapshot.removeInterceptorChain(method("second"));

        assertNull(first.getNext());
        assertSame(first, RetrySnapshot.getChainByMethod(method("first")));
        assertNull(RetrySnapshot.getChainByMethod(method("second")));
        assertNull(RetrySnapshot.getChainByMethod(method("third")));
    }

    @Test
    void removeHeaderClearsThreadState() throws Exception {
        MethodChain first = chain("first");
        MethodChain second = chain("second");
        RetrySnapshot.setInterceptorChain(first);
        RetrySnapshot.setInterceptorChain(second);

        RetrySnapshot.removeInterceptorChain(method("first"));

        assertNull(second.getNext());
        assertNull(RetrySnapshot.getChainByMethod(method("first")));
        assertNull(RetrySnapshot.getChainByMethod(method("second")));
        assertTrue(first.isHeader());
        assertFalse(second.isHeader());
    }

    @Test
    void nullMethodRemovesEntireThreadState() throws Exception {
        MethodChain first = chain("first");
        RetrySnapshot.setInterceptorChain(first);

        RetrySnapshot.removeInterceptorChain(null);

        assertNull(RetrySnapshot.getChainByMethod(method("first")));
    }

    @Test
    void getChainByMethodSkipsMissingMethod() throws Exception {
        MethodChain first = chain("first");
        MethodChain second = chain("second");
        first.setNext(second);
        RetrySnapshot.setInterceptorChain(second);

        assertSame(second, RetrySnapshot.getChainByMethod(method("second")));
        assertNull(RetrySnapshot.getChainByMethod(method("missing")));
    }

    @Test
    void chainsRemainIsolatedAcrossThreads() throws Exception {
        MethodChain mainChain = chain("main");
        RetrySnapshot.setInterceptorChain(mainChain);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                MethodChain workerChain = chain("worker");
                RetrySnapshot.setInterceptorChain(workerChain);

                assertNull(RetrySnapshot.getChainByMethod(method("main")));
                assertSame(workerChain, RetrySnapshot.getChainByMethod(method("worker")));
                assertTrue(workerChain.isHeader());
                assertTrue(workerChain.isTail());
            } catch (Throwable throwable) {
                failure.set(throwable);
            } finally {
                RetrySnapshot.removeInterceptorChain(null);
            }
        });

        worker.start();
        worker.join();

        assertNull(failure.get());
        assertSame(mainChain, RetrySnapshot.getChainByMethod(method("main")));
        RetrySnapshot.removeInterceptorChain(null);
    }

    private MethodChain chain(String name) throws Exception {
        MethodChain methodChain = new MethodChain();
        methodChain.setMethod(method(name));
        return methodChain;
    }

    private Method method(String name) throws Exception {
        return Sample.class.getDeclaredMethod(name);
    }

    private static class Sample {
        public void first() {
        }

        public void second() {
        }

        public void third() {
        }

        public void worker() {
        }

        public void main() {
        }

        public void missing() {
        }
    }
}
