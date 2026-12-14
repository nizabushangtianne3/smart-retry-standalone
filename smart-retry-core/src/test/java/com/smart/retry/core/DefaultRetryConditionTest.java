package com.smart.retry.core;

import com.smart.retry.common.constant.RetryOccurType;
import com.smart.retry.common.model.MethodChain;
import com.smart.retry.common.model.RetryAttemptContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultRetryConditionTest {

    @Test
    void excludeTakesPriorityWhenIncludeMatches() throws Exception {
        RetryAttemptContext context = context(new Class[]{RuntimeException.class},
                new Class[]{RuntimeException.class});

        assertFalse(new DefaultRetryCondition(context).needRetry());
    }

    @Test
    void includeStillMatchesWhenExcludeDoesNotMatch() throws Exception {
        RetryAttemptContext context = context(new Class[]{RuntimeException.class},
                new Class[]{IllegalArgumentException.class});
        RetrySnapshot.setInterceptorChain(context.getCurrentMethodChain());

        try {
            assertTrue(new DefaultRetryCondition(context).needRetry());
        } finally {
            RetrySnapshot.removeInterceptorChain(context.getMethod());
        }
    }

    @Test
    void excludeWorksWithoutInclude() throws Exception {
        RetryAttemptContext context = context(new Class[0], new Class[]{RuntimeException.class});

        assertFalse(new DefaultRetryCondition(context).needRetry());
    }

    private RetryAttemptContext context(Class<? extends Throwable>[] includes,
                                        Class<? extends Throwable>[] excludes) throws Exception {
        Method method = TestService.class.getDeclaredMethod("execute");
        MethodChain methodChain = new MethodChain();
        methodChain.setMethod(method);
        methodChain.setTail(true);

        RetryAttemptContext context = new RetryAttemptContext();
        context.setRetryOccurType(RetryOccurType.EXCEPTION);
        context.setThrowable(new RuntimeException("failure"));
        context.setIncludes(includes);
        context.setExcludes(excludes);
        context.setMethod(method);
        context.setCurrentMethodChain(methodChain);
        return context;
    }

    private static class TestService {
        public void execute() {
        }
    }
}
