package com.fleetpilot.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录失败限流的边界测试。
 *
 * 这条线是公网 demo 的生命线：没有它，密码强度就是唯一防线。
 */
class LoginAttemptServiceTest {

    @Test
    @DisplayName("连续失败 5 次才锁定；成功一次立即清零")
    void locksAtThresholdAndResetsOnSuccess() {
        LoginAttemptService service = new LoginAttemptService();

        for (int i = 1; i <= 4; i++) {
            service.loginFailed("1.2.3.4");
            assertFalse(service.isBlocked("1.2.3.4"), "第 " + i + " 次失败不应锁定");
        }

        service.loginFailed("1.2.3.4");
        assertTrue(service.isBlocked("1.2.3.4"), "第 5 次失败必须锁定");
        assertEquals(5, service.failureCount("1.2.3.4"));

        service.loginSucceeded("1.2.3.4");
        assertFalse(service.isBlocked("1.2.3.4"));
        assertEquals(0, service.failureCount("1.2.3.4"));
    }

    @Test
    @DisplayName("按 IP 隔离：一个 IP 被锁不影响其他 IP")
    void isolatesByIp() {
        LoginAttemptService service = new LoginAttemptService();

        for (int i = 0; i < 5; i++) {
            service.loginFailed("10.0.0.1");
        }

        assertTrue(service.isBlocked("10.0.0.1"));
        assertFalse(service.isBlocked("10.0.0.2"), "不同 IP 不能互相牵连");
        assertEquals(0, service.failureCount("10.0.0.2"));
    }
}
