package com.smart.retry.web.exception;

import com.smart.retry.web.dto.Result;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
