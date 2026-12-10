package com.fleetpilot.domain;

import java.util.List;

/**
 * 采集请求参数。
 *
 * `persist` 刻意用包装类型 Boolean 而不是原始 boolean：
 * 原始类型在 JSON 缺省时会静默变成 false，导致「采集了但什么都没存」。
 * 这种默认值是陷阱 —— 调用方以为落了库，实际只是内存里过了一遍，
 * 重启后状态回到 UNKNOWN，界面上看起来像全部失联。
 *
 * 这里显式约定：**不传就落库**，只有调试时才显式传 false。
 *
 * @param selector 标签表达式，如 "group=area AND role=app"；与 nodeIds 二选一
 * @param nodeIds  显式指定节点列表
 * @param timeoutMs 单节点超时，0 表示用配置默认值
 * @param persist  是否落库；null 视为 true
 */
public record CollectOptions(String selector, List<String> nodeIds, long timeoutMs, Boolean persist) {

    public static CollectOptions defaults() {
        return new CollectOptions(null, null, 0L, true);
    }

    /** 落库策略：未显式指定时默认落库。 */
    public boolean shouldPersist() {
        return persist == null || persist;
    }
}
