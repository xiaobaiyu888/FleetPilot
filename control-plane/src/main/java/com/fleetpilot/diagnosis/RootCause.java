package com.fleetpilot.diagnosis;

import com.fleetpilot.domain.Task;

/**
 * 根因枚举 —— 评测比对用的稳定标识。
 *
 * 为什么不用自由文本：文本相似度可以靠套话刷分，枚举不能。
 * 评测脚本按这个枚举比对「是否命中标准答案」，报告里写得多漂亮都不影响判定。
 *
 * @param label    给人看的名字
 * @param action   该根因对应的推荐动作（null 表示不适合自动处理）
 */
public enum RootCause {

    APP_DOWN("应用未存活", Task.Action.APP_RESTART),
    LOG_STORM("异常刷屏（连接池/依赖异常）", null),
    SLOW_APP("应用响应变慢", null),
    HIGH_CPU("CPU 饱和", null),
    DISK_FULL("磁盘空间不足", null),
    CHANGE_INDUCED("变更引入的故障", Task.Action.APP_RESTART),
    VERSION_DRIFT("版本不一致", Task.Action.VERSION_SET),
    RESTART_LOOP("重启循环（启动即崩）", null),
    NONE("未发现异常", null),
    UNKNOWN("无法判定", null);

    private final String label;
    private final Task.Action action;

    RootCause(String label, Task.Action action) {
        this.label = label;
        this.action = action;
    }

    public String label() {
        return label;
    }

    public Task.Action action() {
        return action;
    }

    public boolean hasAutoAction() {
        return action != null;
    }
}
