package com.fleetpilot.security;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录失败限流。
 *
 * 公网 demo 一定会被扫描器撞库。没有限流时，密码强度就是唯一防线；
 * 有了限流，攻击者还得先绕过 5 分钟锁定。
 *
 * 单实例内存实现足够：重启即清空、不引入 Redis，符合这个项目的体量。
 * 生产多实例时应换成集中存储（Redis），这一点写在 README 的已知限制里。
 */
@Component
public class LoginAttemptService {

    static final int MAX_ATTEMPTS = 5;
    static final Duration LOCK_DURATION = Duration.ofMinutes(5);

    private record Attempt(int count, Instant lockedUntil) {
    }

    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();

    public boolean isBlocked(String ip) {
        Attempt attempt = attempts.get(ip);
        if (attempt == null || attempt.lockedUntil() == null) {
            return false;
        }
        if (Instant.now().isAfter(attempt.lockedUntil())) {
            attempts.remove(ip);
            return false;
        }
        return true;
    }

    public void loginFailed(String ip) {
        attempts.compute(ip, (key, old) -> {
            int count = old == null ? 1 : old.count() + 1;
            Instant until = count >= MAX_ATTEMPTS ? Instant.now().plus(LOCK_DURATION) : null;
            return new Attempt(count, until);
        });
    }

    public void loginSucceeded(String ip) {
        attempts.remove(ip);
    }

    /** 测试与排查用：当前累计失败次数。 */
    public int failureCount(String ip) {
        Attempt attempt = attempts.get(ip);
        return attempt == null ? 0 : attempt.count();
    }
}
