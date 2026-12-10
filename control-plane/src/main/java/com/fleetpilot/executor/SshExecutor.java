package com.fleetpilot.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.config.FleetProperties;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真实容器节点的执行通道：SSH 执行白名单动作脚本。
 *
 * 安全设计：
 * 1. 每个动作的远端脚本都是本类内的常量模板，参数只允许 version 一个值，
 *    且经正则白名单校验（字母数字 . _ - ，长度 ≤ 32），不拼接任意用户输入。
 * 2. 不做自由 shell：ExecutorAdapter 只会传入 Task.Action 枚举，没有其他入口。
 * 3. 登录账户为只读账户 fleet —— 它能改写 /app 下的文件，但动不了系统。
 */
@Component
public class SshExecutor implements ExecutorAdapter {

    private static final Logger log = LoggerFactory.getLogger(SshExecutor.class);

    /** 版本号白名单：防止把任意内容写进配置文件，也防止 shell 注入。 */
    private static final Pattern VERSION_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");

    private final FleetProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    public SshExecutor(FleetProperties props) {
        this.props = props;
    }

    @Override
    public boolean supports(Node node) {
        return node.kind() == Node.Kind.CONTAINER;
    }

    @Override
    public NodeProbe probe(Node node, long timeoutMs) {
        int appPort = node.appPort() == null ? 8081 : node.appPort();
        // 注意：这里用 replace 而不是 String.format。
        // 脚本里含 %{http_code}，用 format 会把 %{ 当成格式符并抛 "Conversion = '{'"。
        String script = """
                echo '###VER'; cat /app/runtime.properties 2>/dev/null
                echo '###PORT'; (ss -lnt 2>/dev/null || netstat -lnt 2>/dev/null)
                echo '###HEALTH'; curl -s -m 2 -w '\\n%{http_code}' http://127.0.0.1:__PORT__/actuator/health 2>/dev/null
                """.replace("__PORT__", String.valueOf(appPort));
        try {
            String raw = SshRunner.run(props.ssh(), node.host(), node.sshPort(), script, timeoutMs);
            return parseProbe(raw, appPort);
        } catch (Exception e) {
            log.debug("probe 失败 node={} reason={}", node.id(), e.toString());
            return NodeProbe.unreachable(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 解析探针输出。抽成 static 便于单独测试。 */
    static NodeProbe parseProbe(String raw, int appPort) {
        String version = null;
        Boolean portListening = null;
        String health = null;
        String section = null;
        StringBuilder healthBody = new StringBuilder();

        for (String line : raw.split("\r?\n")) {
            if (line.startsWith("###")) {
                section = line.substring(3).trim();
                continue;
            }
            if (section == null) {
                continue;
            }
            switch (section) {
                case "VER" -> {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("version=")) {
                        version = trimmed.substring("version=".length()).trim();
                    }
                }
                case "PORT" -> {
                    String trimmed = line.trim();
                    if (trimmed.contains(":" + appPort + " ") || trimmed.endsWith(":" + appPort)) {
                        portListening = true;
                    }
                }
                case "HEALTH" -> healthBody.append(line).append('\n');
                default -> {
                }
            }
        }

        if (portListening == null) {
            portListening = false;
        }

        String body = healthBody.toString().trim();
        if (!body.isEmpty()) {
            int lastNewline = body.lastIndexOf('\n');
            String jsonPart = lastNewline >= 0 ? body.substring(0, lastNewline) : body;
            String codePart = lastNewline >= 0 ? body.substring(lastNewline + 1).trim() : "";
            if (jsonPart.contains("\"status\"")) {
                int idx = jsonPart.indexOf("\"status\"");
                String tail = jsonPart.substring(idx);
                Matcher matcher = Pattern.compile("\"status\"\\s*:\\s*\"([A-Za-z]+)\"").matcher(tail);
                if (matcher.find()) {
                    health = matcher.group(1).toUpperCase();
                }
            }
            if (health == null && !codePart.isEmpty()) {
                health = "200".equals(codePart) ? "UP" : "DOWN";
            }
        }
        return new NodeProbe(true, health, version, portListening, null);
    }

    @Override
    public ActionOutcome execute(Node node, Task.Action action, Map<String, String> params, long timeoutMs) {
        NodeProbe before = probe(node, Math.min(timeoutMs, 5000));
        String beforeJson = toJson(before);
        if (!before.reachable()) {
            return ActionOutcome.fail("变更前探针失败：" + before.error(), beforeJson);
        }

        String script;
        String expectVersion = null;
        switch (action) {
            case APP_RESTART -> script = """
                    rm -f /app/.hold
                    pkill -f 'python3 /app/app_stub.py'
                    exit 0
                    """;
            case APP_STOP -> script = """
                    : > /app/.hold
                    pkill -f 'python3 /app/app_stub.py'
                    exit 0
                    """;
            case VERSION_SET -> {
                String version = params == null ? null : params.get("version");
                if (version == null || !VERSION_PATTERN.matcher(version).matches()) {
                    return ActionOutcome.fail("版本号不合法（仅允许字母数字 . _ -，长度 ≤ 32）", beforeJson);
                }
                expectVersion = version;
                // 同样用 replace：脚本里的 shell printf 占位符不能被 Java Formatter 吃掉
                script = """
                        mkdir -p /app
                        printf 'version=__VERSION__\\n' > /app/runtime.properties
                        rm -f /app/.hold
                        pkill -f 'python3 /app/app_stub.py'
                        exit 0
                        """.replace("__VERSION__", version);
            }
            default -> {
                return ActionOutcome.fail("不支持的动作：" + action, beforeJson);
            }
        }

        try {
            SshRunner.run(props.ssh(), node.host(), node.sshPort(), script, timeoutMs);
        } catch (Exception e) {
            return ActionOutcome.fail("执行失败：" + e.getClass().getSimpleName() + " " + e.getMessage(), beforeJson);
        }

        // 执行完立刻验证：动作成功 ≠ 结果正确
        boolean wantDown = action == Task.Action.APP_STOP;
        long deadline = System.currentTimeMillis() + timeoutMs;
        NodeProbe after = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(700L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            after = probe(node, 3000);
            if (after.reachable()) {
                if (wantDown) {
                    if (!after.healthy() || Boolean.FALSE.equals(after.portListening())) {
                        break;
                    }
                } else if (after.healthy()) {
                    if (expectVersion == null || expectVersion.equals(after.version())) {
                        break;
                    }
                }
            }
        }

        String afterJson = toJson(after);
        if (after == null || !after.reachable()) {
            return ActionOutcome.fail("验证阶段节点不可达", beforeJson);
        }
        if (wantDown) {
            if (!after.healthy() || Boolean.FALSE.equals(after.portListening())) {
                return ActionOutcome.ok("应用已停止", beforeJson, afterJson, "APP_RESTART");
            }
            return ActionOutcome.fail("停止后应用仍在响应", beforeJson);
        }
        if (!after.healthy()) {
            return ActionOutcome.fail("重启后健康检查未通过（" + after.health() + "）", beforeJson);
        }
        if (expectVersion != null && !expectVersion.equals(after.version())) {
            return ActionOutcome.fail("版本未生效，期望 " + expectVersion + " 实际 " + after.version(), beforeJson);
        }
        String rollback = before.version() == null ? "APP_RESTART"
                : "VERSION_SET version=" + before.version();
        return ActionOutcome.ok("变更完成并验证通过", beforeJson, afterJson, rollback);
    }

    private String toJson(NodeProbe probe) {
        try {
            return probe == null ? null : mapper.writeValueAsString(probe);
        } catch (Exception e) {
            return null;
        }
    }
}
