package com.fleetpilot.api;

import java.util.Map;

/**
 * 创建任务的请求体。
 *
 * @param action          动作白名单：APP_RESTART / VERSION_SET / APP_STOP
 * @param params          动作参数，VERSION_SET 需要 {"version": "1.2.0"}
 * @param targetSelector  目标选择器，如 "group=area AND role=app"
 * @param concurrency     并发度，默认 5，上限 50
 * @param failurePolicy   ABORT_ON_FAILURE / BEST_EFFORT / RETRY，默认 BEST_EFFORT
 */
public record TaskRequest(
        String name,
        String action,
        Map<String, String> params,
        String targetSelector,
        Integer concurrency,
        Long timeoutMs,
        String failurePolicy,
        String createdBy
) {

    public int concurrencyOrDefault() {
        int value = concurrency == null ? 5 : concurrency;
        return Math.max(1, Math.min(value, 50));
    }

    public long timeoutOrDefault() {
        long value = timeoutMs == null ? 20000L : timeoutMs;
        return Math.max(3000L, Math.min(value, 300000L));
    }
}
