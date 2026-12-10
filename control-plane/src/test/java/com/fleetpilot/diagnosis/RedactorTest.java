package com.fleetpilot.diagnosis;

// SIM-SAMPLE-FILE: 本文件刻意包含伪造的脱敏测试样本（RFC 5737 文档地址、
// 示例域名、假凭据、假私钥）。合规自检会跳过凭据 / 私钥字面量检查，
// 但仍严格检查 IP 与本地黑名单 —— 真实地址一律不得出现在这里。

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 脱敏器的验收测试。
 *
 * 这是 M3 里最重要的一组测试：只要它红了，就不允许有任何数据出网。
 * 样本刻意使用「看起来像真实环境」的形态（地址、域名、连接串、token），
 * 而不是 NODE_07 这种本来就安全的逻辑 ID —— 后者测不出问题。
 *
 * 合规说明：所有地址取自 RFC 5737 文档专用网段
 * （192.0.2.0/24、198.51.100.0/24、203.0.113.0/24），按标准这些地址
 * 绝不会被分配给任何真实主机；域名使用 example.com 等保留示例域。
 * 不使用任何真实主机地址或用户环境的内网地址。
 */
class RedactorTest {

    private static final List<String> SECRETS = List.of(
            "192.0.2.40",
            "198.51.100.220",
            "db.example.internal",
            "api.example.com",
            "jdbc:mysql://192.0.2.40:3306/erp",
            "password=NotARealPwd123",
            "token: abcdef1234567890",
            "ops@example.com",
            "/root/.ssh/id_rsa"
    );

    @Test
    @DisplayName("真实形态的地址、连接串、凭据必须全部被替换")
    void redactsSensitiveSamples() {
        String input = """
                [192.0.2.40] connect failed to db.example.internal:3306
                peer 198.51.100.220 unreachable
                jdbc:mysql://192.0.2.40:3306/erp?useSSL=false connection timeout
                login attempt: password=NotARealPwd123 user=ops@example.com
                Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9payload
                api_key: abcdef1234567890 token: abcdef1234567890
                read config from /root/.ssh/id_rsa failed
                call https://api.example.com/v1/orders returned 502
                """;

        Redactor.Redacted redacted = Redactor.redact(input);

        for (String secret : SECRETS) {
            assertFalse(redacted.text().contains(secret),
                    "输出中仍包含敏感内容: " + secret + "\n---\n" + redacted.text());
        }
        assertFalse(redacted.text().contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9payload"),
                "Bearer token 未脱敏");
        assertTrue(redacted.totalHits() >= 8, "命中数偏少，可能规则没生效: " + redacted.summary());
    }

    @Test
    @DisplayName("私钥整块替换，不残留任何片段")
    void redactsPrivateKey() {
        String input = """
                -----BEGIN RSA PRIVATE KEY-----
                MIIEowIBAAKCAQEA1234567890abcdef
                -----END RSA PRIVATE KEY-----
                """;
        Redactor.Redacted redacted = Redactor.redact(input);
        assertFalse(redacted.text().contains("MIIEowIBAAKCAQEA"));
        assertTrue(redacted.text().contains("<REDACTED_PRIVATE_KEY>"));
    }

    @Test
    @DisplayName("回环地址保留：它不含信息量，但对诊断有意义")
    void keepsLoopback() {
        String input = "curl http://127.0.0.1:8081/actuator/health failed; listen 0.0.0.0:8081";
        Redactor.Redacted redacted = Redactor.redact(input);
        assertTrue(redacted.text().contains("127.0.0.1"));
        assertTrue(redacted.text().contains("0.0.0.0"));
        assertEquals(0, redacted.totalHits());
    }

    @Test
    @DisplayName("干净文本不应被误伤")
    void doesNotTouchCleanText() {
        String input = "2026-12-10T10:00:00+08:00 ERROR [node-01] Connection reset by peer";
        Redactor.Redacted redacted = Redactor.redact(input);
        assertEquals(0, redacted.totalHits(), "干净文本被误改: " + redacted.text());
        assertTrue(redacted.text().contains("Connection reset by peer"));
    }

    @Test
    @DisplayName("与压缩器串联后仍不泄露")
    void staysSafeAfterCompression() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            lines.add("2026-12-10T10:0" + (i % 10) + ":00+08:00 ERROR [node-01] " +
                    "connect to 203.0.113.4" + (i % 10) + ":3306 failed, cost " + (100 + i) + " ms");
        }
        CompressedLog compressed = LogCompressor.compress(lines, 10);
        Redactor.Redacted redacted = Redactor.redact(compressed.text());

        assertFalse(redacted.text().contains("203.0.113.4"));
        assertTrue(compressed.reductionRatio() > 5, "压缩比过低: " + compressed.summary());
    }
}
