package com.fleetpilot.api;

/**
 * 统一响应包装：{ code, message, data }。
 * code = 0 表示成功，非 0 为业务错误码。
 */
public record ApiResponse(int code, String message, Object data) {

    public static ApiResponse ok(Object data) {
        return new ApiResponse(0, "ok", data);
    }

    public static ApiResponse error(int code, String message) {
        return new ApiResponse(code, message, null);
    }
}
