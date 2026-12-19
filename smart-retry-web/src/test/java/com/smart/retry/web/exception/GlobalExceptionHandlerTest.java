package com.smart.retry.web.exception;

import com.smart.retry.web.dto.Result;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import java.util.Set;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void businessConflictUsesRealHttp409() {
        ResponseEntity<Result<Void>> response = handler.handleBusinessException(
                new BusinessException(409, "活动任务已存在"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(409, response.getBody().getCode());
        assertEquals("活动任务已存在", response.getBody().getMessage());
    }

    @Test
    void nonClientBusinessCodeKeepsServerErrorSemantics() {
        ResponseEntity<Result<Void>> response = handler.handleBusinessException(
                new BusinessException(600, "内部业务错误"));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertEquals(500, response.getBody().getCode());
        assertEquals("内部业务错误", response.getBody().getMessage());
    }

    @Test
    void methodArgumentValidationJoinsFieldMessages() throws Exception {
        Method sampleMethod = SampleController.class.getDeclaredMethod("sample");
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "request");
        bindingResult.addError(new FieldError(
                "request", "name", null, false, null, null, "名称不能为空"));
        bindingResult.addError(new FieldError(
                "request", "url", null, false, null, null, "地址不能为空"));
        MethodArgumentNotValidException exception = new MethodArgumentNotValidException(
                new MethodParameter(sampleMethod, -1), bindingResult);

        Result<Void> response = handler.handleValidationException(exception);

        assertEquals(400, response.getCode());
        assertEquals("名称不能为空; 地址不能为空", response.getMessage());
    }

    @Test
    void bindExceptionJoinsFieldMessages() {
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "request");
        bindingResult.addError(new FieldError(
                "request", "name", null, false, null, null, "名称不能为空"));

        Result<Void> response = handler.handleBindException(new BindException(bindingResult));

        assertEquals(400, response.getCode());
        assertEquals("名称不能为空", response.getMessage());
    }

    @Test
    void constraintViolationJoinsMessages() {
        @SuppressWarnings("unchecked")
        ConstraintViolation<Object> first = mock(ConstraintViolation.class);
        @SuppressWarnings("unchecked")
        ConstraintViolation<Object> second = mock(ConstraintViolation.class);
        when(first.getMessage()).thenReturn("数量必须大于零");
        when(second.getMessage()).thenReturn("编号不能为空");

        Set<ConstraintViolation<Object>> violations = Set.of(first, second);
        Result<Void> response = handler.handleConstraintViolationException(
                new ConstraintViolationException(violations));

        assertEquals(400, response.getCode());
        assertEquals(Set.of("数量必须大于零", "编号不能为空"), Set.of(response.getMessage().split("; ")));
    }

    private static class SampleController {

        @SuppressWarnings("unused")
        public void sample() {
        }
    }
}
