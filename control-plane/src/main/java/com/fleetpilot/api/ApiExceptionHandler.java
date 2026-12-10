package com.fleetpilot.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 统一异常映射。
 *
 * 关键设计：**状态机冲突返回 409 而不是 400**。
 * 「未批准就执行」属于与当前资源状态冲突，不是请求格式错误 ——
 * 这个区分让调用方（和审计）一眼能看出是"想绕过流程"还是"参数写错了"。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse> badRequest(IllegalArgumentException e) {
        log.warn("请求被拒绝：{}", e.getMessage(), e);
        return ResponseEntity.badRequest().body(ApiResponse.error(400, e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse> conflict(IllegalStateException e) {
        log.info("状态冲突：{}", e.getMessage());
        return ResponseEntity.status(409).body(ApiResponse.error(409, e.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse> unexpected(Exception e) {
        log.error("未处理异常", e);
        return ResponseEntity.status(500)
                .body(ApiResponse.error(500, e.getClass().getSimpleName() + ": " + e.getMessage()));
    }
}
