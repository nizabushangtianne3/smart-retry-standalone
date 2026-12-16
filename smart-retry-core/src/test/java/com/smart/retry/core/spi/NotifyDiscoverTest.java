package com.smart.retry.core.spi;

import com.smart.retry.common.notify.NotifyContext;
import com.smart.retry.common.notify.RetryTaskNotify;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotifyDiscoverTest {

    private NotifyDiscover discover;

    @BeforeEach
    void setUp() {
        NotifyDiscover.getNotifyList().clear();
        discover = new NotifyDiscover();
    }

    @AfterEach
    void cleanUp() {
        NotifyDiscover.getNotifyList().clear();
    }

    @Test
    void afterPropertiesSetCollectsEveryNotifyBean() {
        discover.setApplicationContext(contextWith(new StubNotify(), new OtherStubNotify()));
        initialize(discover);

        assertEquals(2, NotifyDiscover.getNotifyList().size());
    }

    @Test
    void collectedListKeepsContainerOrder() {
        StubNotify first = new StubNotify();
        discover.setApplicationContext(contextWith(first, new OtherStubNotify()));
        initialize(discover);

        assertSame(first, NotifyDiscover.getNotifyList().get(0));
    }

    @Test
    void emptyContainerLeavesListEmpty() {
        discover.setApplicationContext(new StaticApplicationContext());
        initialize(discover);

        assertTrue(NotifyDiscover.getNotifyList().isEmpty());
    }

    @Test
    void repeatedInitializationKeepsAppendingEntries() {
        StaticApplicationContext context = contextWith(new StubNotify());
        discover.setApplicationContext(context);
        initialize(discover);
        initialize(discover);

        // 去重能力缺失：同一个通知 bean 会被重复登记
        assertEquals(2, NotifyDiscover.getNotifyList().size());
    }

    @Test
    void exposedListIsMutableSoCallerCanCorruptIt() {
        discover.setApplicationContext(contextWith(new StubNotify()));
        initialize(discover);
        List<RetryTaskNotify> exposed = NotifyDiscover.getNotifyList();
        assertNotNull(exposed);
        assertTrue(exposed instanceof ArrayList);
    }

    private static void initialize(NotifyDiscover discover) {
        try {
            discover.afterPropertiesSet();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static StaticApplicationContext contextWith(RetryTaskNotify... notifies) {
        StaticApplicationContext context = new StaticApplicationContext();
        for (int i = 0; i < notifies.length; i++) {
            context.getDefaultListableBeanFactory().registerSingleton("notify" + i, notifies[i]);
        }
        return context;
    }

    static class StubNotify implements RetryTaskNotify {

        @Override
        public void oneTimeNotify(NotifyContext context) {
        }

        @Override
        public void allRetryTaskFinishNotify(NotifyContext context) {
        }
    }

    static class OtherStubNotify implements RetryTaskNotify {

        @Override
        public void oneTimeNotify(NotifyContext context) {
        }

        @Override
        public void allRetryTaskFinishNotify(NotifyContext context) {
        }
    }
}