package com.smart.retry.core.innovation;

import com.smart.retry.common.RetryLinstener;
import com.smart.retry.common.constant.ExecuteResultStatus;
import com.smart.retry.common.utils.GsonTool;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RetryListenerTypeResolverTest {

    @Test
    void resolvesDirectlyImplementedInterface() {
        assertEquals(Payload.class, RetryListenerTypeResolver.resolve(DirectListener.class));
    }

    @Test
    void resolvesTypeVariableAcrossSuperclassAndInterfaceHierarchy() {
        assertEquals(Payload.class, RetryListenerTypeResolver.resolve(InheritedListener.class));
    }

    @Test
    void preservesNestedParameterizedTypeWhenDeserializing() {
        Type parameterType = RetryListenerTypeResolver.resolve(ListPayloadListener.class);

        List<Payload> payloads = GsonTool.fromJson("[{\"name\":\"first\"}]", parameterType);

        assertEquals(Payload.class, payloads.get(0).getClass());
        assertEquals("first", payloads.get(0).getName());
    }

    @Test
    void fallsBackToObjectForUnresolvedTypeVariable() {
        assertEquals(Object.class, RetryListenerTypeResolver.resolve(BaseListener.class));
    }

    private static final class DirectListener implements RetryLinstener<Payload> {
        @Override
        public ExecuteResultStatus consume(Payload param) {
            return ExecuteResultStatus.SUCCESS;
        }
    }

    private interface ListenerContract<Value> extends RetryLinstener<Value> {
    }

    private abstract static class BaseListener<Value> implements ListenerContract<Value> {
        @Override
        public ExecuteResultStatus consume(Value param) {
            return ExecuteResultStatus.SUCCESS;
        }
    }

    private abstract static class IntermediateListener<Value> extends BaseListener<Value> {
    }

    private static final class InheritedListener extends IntermediateListener<Payload> {
    }

    private static final class ListPayloadListener extends BaseListener<List<Payload>> {
    }

    private static final class Payload {
        private String name;

        String getName() {
            return name;
        }
    }
}
