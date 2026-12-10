package com.fleetpilot.executor;

import com.fleetpilot.config.FleetProperties;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * SSH 执行工具。
 *
 * 与 M1 的 SshCollectorAdapter 用的是同一套连接方式（JSch + base64 传脚本），
 * 但刻意抽成独立工具：采集是只读巡检，执行是变更动作，两者的超时与重试策略不同，
 * 强行合并会让两边都变难改。M3 再考虑统一。
 *
 * TODO(M3)：与 SshCollectorAdapter 的 exec 逻辑合并为单一 SshClient。
 */
public final class SshRunner {

    private SshRunner() {
    }

    private static final OutputStream DISCARD = new OutputStream() {
        @Override
        public void write(int b) {
            // 丢弃 stderr，避免告警噪声混进结果解析
        }
    };

    public static String run(FleetProperties.Ssh cfg, String host, Integer port,
                             String script, long timeoutMs) throws Exception {
        if (host == null || port == null) {
            throw new IllegalArgumentException("节点缺少 SSH 地址或端口");
        }
        JSch jsch = new JSch(); // 非线程安全，按次创建
        Session session = null;
        ChannelExec channel = null;
        try {
            session = jsch.getSession(cfg.user(), host, port);
            session.setPassword(cfg.password());
            session.setConfig("StrictHostKeyChecking", "no"); // SIM-ONLY
            session.setTimeout((int) timeoutMs);
            session.connect(cfg.connectTimeoutMs());

            channel = (ChannelExec) session.openChannel("exec");
            String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));
            channel.setCommand("echo " + encoded + " | base64 -d | sh");
            channel.setErrStream(DISCARD);

            InputStream in = channel.getInputStream();
            channel.connect((int) timeoutMs);

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                if (in.available() > 0) {
                    int read = in.read(chunk);
                    if (read < 0) {
                        break;
                    }
                    buffer.write(chunk, 0, read);
                } else if (channel.isClosed()) {
                    break;
                } else if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("sshd 响应超时");
                } else {
                    Thread.sleep(20L);
                }
            }
            return buffer.toString(StandardCharsets.UTF_8);
        } finally {
            if (channel != null) {
                channel.disconnect();
            }
            if (session != null) {
                session.disconnect();
            }
        }
    }
}
