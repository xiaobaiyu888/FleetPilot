package com.fleetpilot.collector;

import com.fleetpilot.config.FleetProperties;
import com.fleetpilot.domain.Node;
import com.fleetpilot.domain.NodeSnapshot;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真实容器节点采集通道：走 SSH 执行只读脚本。
 *
 * 安全设计（对应需求 FP-A-04 的「只读白名单」）：
 * 1. 远端脚本是本类里的**常量**，不接受任何外部拼接，节点参数只影响 appPort 一个数字；
 * 2. 脚本内容全部是读取类命令（cat/head/df/ps/ss/curl/tail），无写入、无 kill、无 rm；
 * 3. 登录账户为只读账户 fleet，不是 root。
 *
 * 性能设计：所有指标在**一次 exec** 里采集完成（而不是 7 次 exec），
 * 否则单节点 7 次握手，50 节点一轮采集必然超时。
 */
@Component
public class SshCollectorAdapter implements CollectorAdapter {

    private static final Logger log = LoggerFactory.getLogger(SshCollectorAdapter.class);

    private static final Pattern PID_IN_SS = Pattern.compile("pid=(\\d+)");
    private static final Pattern KB_VALUE = Pattern.compile("(\\d+)\\s*kB");

    private final FleetProperties props;

    public SshCollectorAdapter(FleetProperties props) {
        this.props = props;
    }

    @Override
    public boolean supports(Node node) {
        return node.kind() == Node.Kind.CONTAINER;
    }

    @Override
    public NodeSnapshot collect(Node node, long timeoutMs) {
        String collectedAt = OffsetDateTime.now().toString();
        long begin = System.currentTimeMillis();
        try {
            String raw = exec(node, buildScript(node), timeoutMs);
            NodeSnapshot snapshot = parse(node.id(), raw, collectedAt);
            // 采集耗时由本层测量，比远端自报更可信
            return new NodeSnapshot(snapshot.nodeId(), snapshot.collectedAt(), snapshot.reachable(),
                    (int) (System.currentTimeMillis() - begin), snapshot.error(),
                    snapshot.os(), snapshot.cpu(), snapshot.mem(), snapshot.disk(),
                    snapshot.processes(), snapshot.ports(), snapshot.app(),
                    snapshot.logTail(), snapshot.logStats());
        } catch (Exception e) {
            log.debug("SSH 采集失败 node={} reason={}", node.id(), e.toString());
            return NodeSnapshot.unreachable(node.id(), collectedAt,
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 远端只读脚本。appPort 是本脚本唯一的外部输入。 */
    private String buildScript(Node node) {
        int appPort = node.appPort() == null ? 8081 : node.appPort();
        return """
                echo '###OS'; cat /proc/uptime 2>/dev/null
                echo '###CPU'; awk 'NR==1{print}' /proc/stat 2>/dev/null; sleep 0.2; awk 'NR==1{print}' /proc/stat 2>/dev/null
                echo '###CORES'; grep -c '^cpu[0-9]' /proc/stat 2>/dev/null
                echo '###LOAD'; cat /proc/loadavg 2>/dev/null
                echo '###MEM'; head -5 /proc/meminfo 2>/dev/null
                echo '###DISK'; df -P / 2>/dev/null
                echo '###PS'; ps -eo pid,comm,pcpu,pmem,stat --no-headers 2>/dev/null | head -20
                echo '###PORT'; (ss -lntp 2>/dev/null || netstat -lntp 2>/dev/null)
                echo '###HEALTH'; curl -s -m 2 -w '\\n%%{http_code} %%{time_total}' http://127.0.0.1:%d/actuator/health 2>/dev/null
                echo ''
                echo '###LOG'; tail -n 100 /var/log/tomcat/catalina.out 2>/dev/null
                """.formatted(appPort);
    }

    private String exec(Node node, String script, long timeoutMs) throws Exception {
        JSch jsch = new JSch(); // JSch 实例非线程安全，按次创建（开销可忽略）
        Session session = null;
        ChannelExec channel = null;
        try {
            session = jsch.getSession(props.ssh().user(), node.host(), node.sshPort());
            session.setPassword(props.ssh().password());
            session.setConfig("StrictHostKeyChecking", "no"); // SIM-ONLY
            session.setTimeout((int) timeoutMs);
            session.connect(props.ssh().connectTimeoutMs());

            channel = (ChannelExec) session.openChannel("exec");
            // 用 base64 传输脚本，规避引号/换行在多级 shell 中被吞掉
            String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));
            channel.setCommand("echo " + encoded + " | base64 -d | sh");
            channel.setErrStream(OutputStreamSink.INSTANCE);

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

    /** 丢弃 stderr，避免把告警噪声混进指标解析。 */
    private static final class OutputStreamSink extends java.io.OutputStream {
        static final OutputStreamSink INSTANCE = new OutputStreamSink();

        @Override
        public void write(int b) {
            // discard
        }
    }

    // ---------------------------------------------------------------- 解析（纯函数，供契约测试直接调用）

    public static NodeSnapshot parse(String nodeId, String raw, String collectedAt) {
        Map<String, List<String>> sections = splitSections(raw);

        NodeSnapshot.OsInfo os = new NodeSnapshot.OsInfo(parseUptime(first(sections, "OS")));
        NodeSnapshot.CpuInfo cpu = parseCpu(sections.get("CPU"), first(sections, "CORES"), first(sections, "LOAD"));
        NodeSnapshot.MemInfo mem = parseMem(sections.get("MEM"));
        List<NodeSnapshot.DiskInfo> disk = parseDisk(sections.get("DISK"));
        List<NodeSnapshot.ProcessInfo> processes = parsePs(sections.get("PS"));
        List<NodeSnapshot.PortInfo> ports = parsePorts(sections.get("PORT"));
        NodeSnapshot.AppInfo app = parseHealth(sections.get("HEALTH"));
        List<NodeSnapshot.LogEntry> logTail = parseLogs(sections.get("LOG"));

        return new NodeSnapshot(nodeId, collectedAt, true, null, null,
                os, cpu, mem, disk, processes, ports, app, logTail, logStats(logTail));
    }

    private static Map<String, List<String>> splitSections(String raw) {
        Map<String, List<String>> sections = new LinkedHashMap<>();
        String current = null;
        for (String line : raw.split("\r?\n")) {
            if (line.startsWith("###")) {
                current = line.substring(3).trim();
                sections.put(current, new ArrayList<>());
            } else if (current != null && !line.isBlank()) {
                sections.get(current).add(line);
            }
        }
        return sections;
    }

    private static String first(Map<String, List<String>> sections, String key) {
        List<String> lines = sections.get(key);
        return lines == null || lines.isEmpty() ? null : lines.get(0);
    }

    private static Integer parseUptime(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        String[] parts = line.trim().split("\\s+");
        Double seconds = toDouble(parts[0]);
        return seconds == null ? null : seconds.intValue();
    }

    private static NodeSnapshot.CpuInfo parseCpu(List<String> cpuLines, String coresLine, String loadLine) {
        Double usage = null;
        if (cpuLines != null && cpuLines.size() >= 2) {
            double[] before = cpuCounters(cpuLines.get(0));
            double[] after = cpuCounters(cpuLines.get(1));
            if (before != null && after != null) {
                double deltaTotal = after[0] - before[0];
                double deltaIdle = after[1] - before[1];
                if (deltaTotal > 0) {
                    double value = 100.0 * (1.0 - deltaIdle / deltaTotal);
                    usage = round1(Math.max(0.0, Math.min(100.0, value)));
                }
            }
        }

        Integer cores = null;
        if (coresLine != null) {
            Double parsed = toDouble(coresLine.trim());
            cores = parsed == null ? null : Math.max(1, parsed.intValue());
        }

        Double load1 = null;
        if (loadLine != null && !loadLine.isBlank()) {
            String[] parts = loadLine.trim().split("\\s+");
            if (parts.length >= 1) {
                load1 = toDouble(parts[0]);
            }
        }
        // 兜底：差分采样不可用时（例如 busybox sleep 不支持小数），用 load1 近似。
        // 宁可给一个可解释的近似值，也不要给 null 让上层到处做空判断。
        if (usage == null && load1 != null && cores != null && cores > 0) {
            usage = round1(Math.min(100.0, load1 / cores * 100.0));
        }
        return new NodeSnapshot.CpuInfo(usage, load1, cores);
    }

    /** /proc/stat 首行：cpu user nice system idle iowait irq softirq steal ... */
    private static double[] cpuCounters(String line) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 5) {
            return null;
        }
        double total = 0.0;
        double idle = 0.0;
        for (int i = 1; i < parts.length; i++) {
            Double value = toDouble(parts[i]);
            if (value == null) {
                continue;
            }
            total += value;
            if (i == 4 || i == 5) { // idle + iowait
                idle += value;
            }
        }
        return total > 0 ? new double[]{total, idle} : null;
    }

    private static NodeSnapshot.MemInfo parseMem(List<String> lines) {
        if (lines == null) {
            return new NodeSnapshot.MemInfo(null, null, null);
        }
        Integer totalMb = null;
        Integer freeMb = null;
        for (String line : lines) {
            Matcher matcher = KB_VALUE.matcher(line);
            if (!matcher.find()) {
                continue;
            }
            int kb = Integer.parseInt(matcher.group(1));
            if (line.startsWith("MemTotal:")) {
                totalMb = kb / 1024;
            } else if (line.startsWith("MemAvailable:")) {
                freeMb = kb / 1024;
            }
        }
        Integer usedMb = (totalMb != null && freeMb != null) ? totalMb - freeMb : null;
        return new NodeSnapshot.MemInfo(totalMb, usedMb, freeMb);
    }

    private static List<NodeSnapshot.DiskInfo> parseDisk(List<String> lines) {
        List<NodeSnapshot.DiskInfo> result = new ArrayList<>();
        if (lines == null) {
            return result;
        }
        for (String line : lines) {
            if (line.startsWith("Filesystem")) {
                continue;
            }
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 5) {
                continue;
            }
            Double totalKb = toDouble(parts[1]);
            Double usedKb = toDouble(parts[2]);
            if (totalKb == null || usedKb == null) {
                continue;
            }
            String mount = parts.length >= 6 ? parts[5] : "/";
            Double usedPct = toDouble(parts[4].replace("%", ""));
            result.add(new NodeSnapshot.DiskInfo(mount,
                    round1(totalKb / 1024.0 / 1024.0), round1(usedKb / 1024.0 / 1024.0), usedPct));
            break; // 只取根分区，避免 overlay/tmpfs 噪声
        }
        return result;
    }

    private static List<NodeSnapshot.ProcessInfo> parsePs(List<String> lines) {
        List<NodeSnapshot.ProcessInfo> result = new ArrayList<>();
        if (lines == null) {
            return result;
        }
        for (String line : lines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 5) {
                continue;
            }
            Double pid = toDouble(parts[0]);
            if (pid == null) {
                continue;
            }
            result.add(new NodeSnapshot.ProcessInfo(pid.intValue(), parts[1],
                    toDouble(parts[2]), toDouble(parts[3]), parts[4]));
        }
        return result;
    }

    private static List<NodeSnapshot.PortInfo> parsePorts(List<String> lines) {
        List<NodeSnapshot.PortInfo> result = new ArrayList<>();
        if (lines == null) {
            return result;
        }
        // 同一个端口会同时出现在 IPv4 与 IPv6 监听里（0.0.0.0:22 和 [::]:22），去重
        List<Integer> seen = new ArrayList<>();
        for (String line : lines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 4) {
                continue;
            }
            String local = parts[3];
            int colon = local.lastIndexOf(':');
            if (colon < 0) {
                continue;
            }
            Double port = toDouble(local.substring(colon + 1));
            if (port == null || seen.contains(port.intValue())) {
                continue;
            }
            seen.add(port.intValue());
            // 非 root 账户执行 ss 拿不到进程归属，pid 可能为 null，属正常现象
            Matcher matcher = PID_IN_SS.matcher(line);
            Integer pid = matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
            result.add(new NodeSnapshot.PortInfo(port.intValue(), "tcp", parts[0], pid));
        }
        return result;
    }

    /**
     * 解析健康检查结果。远端脚本输出「JSON 响应体 + 换行 + HTTP码 耗时」，
     * 这样一次调用既能拿到状态码，也能拿到应用自报的 version（M3 需要它做版本漂移判断）。
     */
    private static NodeSnapshot.AppInfo parseHealth(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return new NodeSnapshot.AppInfo(null, null, null, null, null, null);
        }
        String joined = String.join("\n", lines);
        int lastNewline = joined.lastIndexOf('\n');
        String body = lastNewline >= 0 ? joined.substring(0, lastNewline) : "";
        String tail = lastNewline >= 0 ? joined.substring(lastNewline + 1).trim() : joined.trim();

        Integer code = null;
        Integer respMs = null;
        String[] parts = tail.split("\\s+");
        if (parts.length >= 1 && toDouble(parts[0]) != null) {
            code = (int) Double.parseDouble(parts[0]);
        }
        if (parts.length >= 2 && toDouble(parts[1]) != null) {
            respMs = (int) Math.round(Double.parseDouble(parts[1]) * 1000);
        }

        String health = null;
        Matcher healthMatcher = Pattern.compile("\"status\"\\s*:\\s*\"([A-Za-z]+)\"").matcher(body);
        if (healthMatcher.find()) {
            health = healthMatcher.group(1).toUpperCase();
        } else if (code != null) {
            health = code == 200 ? "UP" : (code == 0 ? "DOWN" : "DOWN");
        }

        String version = null;
        Matcher versionMatcher = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
        if (versionMatcher.find()) {
            version = versionMatcher.group(1);
        }

        String tomcatState = code == null ? null : (code == 0 ? "DEAD" : "RUNNING");
        return new NodeSnapshot.AppInfo(tomcatState, health, code, respMs, null, version);
    }

    /**
     * 日志行格式（由 node/app_stub.py 产出）：
     * 2026-12-10T10:00:00+08:00 INFO  [node-01] message
     */
    private static List<NodeSnapshot.LogEntry> parseLogs(List<String> lines) {
        List<NodeSnapshot.LogEntry> result = new ArrayList<>();
        if (lines == null) {
            return result;
        }
        for (String line : lines) {
            String[] parts = line.trim().split("\\s+", 3);
            if (parts.length < 2) {
                continue;
            }
            String thread = null;
            String message = parts.length >= 3 ? parts[2] : null;
            if (message != null && message.startsWith("[")) {
                int close = message.indexOf(']');
                if (close > 0) {
                    thread = message.substring(1, close);
                    message = message.substring(close + 1).trim();
                }
            }
            result.add(new NodeSnapshot.LogEntry(parts[0], parts[1], thread, null, message));
        }
        return result;
    }

    private static NodeSnapshot.LogStats logStats(List<NodeSnapshot.LogEntry> entries) {
        int error = 0;
        int warn = 0;
        for (NodeSnapshot.LogEntry entry : entries) {
            if (entry.level() == null) {
                continue;
            }
            if ("ERROR".equalsIgnoreCase(entry.level())) {
                error++;
            } else if ("WARN".equalsIgnoreCase(entry.level())) {
                warn++;
            }
        }
        return new NodeSnapshot.LogStats(error, warn, entries.size());
    }

    private static Double toDouble(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
