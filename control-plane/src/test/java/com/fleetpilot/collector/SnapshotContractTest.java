package com.fleetpilot.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fleetpilot.domain.NodeSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 契约测试 —— M1 最重要的一条测试。
 *
 * 混合仿真的前提是「两条采集通道产出同一份快照」。这里同时校验两件事：
 *  1. 结构一致：序列化后的字段名集合完全相同（防止未来有人给某一条通道单独加 DTO 字段）；
 *  2. 字段填满：对健康节点，两边的关键字段都必须有值（防止解析漏字段，
 *     比如 SSH 解析忘了 cores、模拟器少返回 respMs，这类问题结构比对发现不了）。
 */
class SnapshotContractTest {

    private static final String COLLECTED_AT = "2026-12-10T10:00:00+08:00";

    /** 远端只读脚本的真实输出形态（含 ### 分段标记）。 */
    private static final String SSH_RAW = """
            ###OS
            86400.55 123456.78
            ###CPU
            cpu  1000 50 300 20000 100 0 10 0 0 0
            cpu  1100 55 330 21000 110 0 12 0 0 0
            ###CORES
            2
            ###LOAD
            0.52 0.41 0.30 1/234 5678
            ###MEM
            MemTotal:        1755000 kB
            MemFree:          812000 kB
            MemAvailable:     943000 kB
            ###DISK
            Filesystem     1024-blocks    Used Available Capacity Mounted on
            overlay         39313536 8100000  29100000      22% /
            ###PS
              128 java            18.6 12.3 S
            ###PORT
            LISTEN 0 128 0.0.0.0:8081 0.0.0.0:* users:(("java",pid=128,fd=6))
            ###HEALTH
            {"status": "UP", "node": "node-01", "version": "1.0.0"}
            200 0.042
            ###LOG
            2026-12-10T09:59:58+08:00 ERROR [node-01] Connection reset by peer
            2026-12-10T09:59:59+08:00 INFO  [node-01] Health probe passed
            """;

    /** node-sim /node/{id}/metrics 的真实返回形态。 */
    private static final String SIM_JSON = """
            {
              "nodeId": "NODE_07",
              "collectedAt": "2026-12-10T10:00:00+08:00",
              "reachable": true,
              "collectMs": 35,
              "os": { "uptimeSec": 86400 },
              "cpu": { "usagePct": 23.2, "load1": 0.7, "cores": 2 },
              "mem": { "totalMb": 1755, "usedMb": 554, "freeMb": 1201 },
              "disk": [ { "mount": "/", "totalGb": 39.3, "usedGb": 7.8, "usedPct": 19.8 } ],
              "processes": [ { "pid": 128, "name": "java", "cpuPct": 18.6, "memMb": 280, "state": "S" } ],
              "ports": [ { "port": 22, "proto": "tcp", "state": "LISTEN", "pid": 96 },
                         { "port": 8081, "proto": "tcp", "state": "LISTEN", "pid": 128 } ],
              "app": { "tomcatState": "RUNNING", "healthStatus": "UP", "httpCode": 200, "respMs": 61,
                       "jvmHeapUsedMb": 232, "version": "1.0.0" },
              "logTail": [ { "ts": "2026-12-10T09:58:18+08:00", "level": "INFO",
                             "thread": "http-nio-8081-exec-13", "logger": "c.x.SyncTask",
                             "message": "Health probe passed, response 271 ms" } ],
              "logStats": { "errorCount5m": 0, "warnCount5m": 0, "totalLines5m": 3 }
            }
            """;

    @Test
    @DisplayName("两条通道产出的快照字段集合必须完全一致")
    void snapshotStructuresAreIdentical() throws Exception {
        NodeSnapshot fromSsh = SshCollectorAdapter.parse("NODE_01", SSH_RAW, COLLECTED_AT);
        NodeSnapshot fromSim = SimulatedCollectorAdapter.toSnapshot(
                "NODE_07", new ObjectMapper().readTree(SIM_JSON), COLLECTED_AT);

        Set<String> sshFields = fieldNames(fromSsh);
        Set<String> simFields = fieldNames(fromSim);

        assertEquals(simFields, sshFields, "两条通道的快照字段集合出现差异");
        assertTrue(sshFields.contains("app"), "缺少 app 节点");
        assertTrue(sshFields.contains("logStats"), "缺少 logStats 节点");
    }

    @Test
    @DisplayName("健康节点：两边关键字段都必须被填满，不能有解析漏洞")
    void bothAdaptersPopulateKeyFields() throws Exception {
        NodeSnapshot fromSsh = SshCollectorAdapter.parse("NODE_01", SSH_RAW, COLLECTED_AT);
        NodeSnapshot fromSim = SimulatedCollectorAdapter.toSnapshot(
                "NODE_07", new ObjectMapper().readTree(SIM_JSON), COLLECTED_AT);

        for (NodeSnapshot snapshot : List.of(fromSsh, fromSim)) {
            String label = snapshot.nodeId();
            assertTrue(snapshot.reachable(), label + " 应为可达");
            assertNotNull(snapshot.os().uptimeSec(), label + " os.uptimeSec 为空");
            assertNotNull(snapshot.cpu().usagePct(), label + " cpu.usagePct 为空");
            assertNotNull(snapshot.cpu().cores(), label + " cpu.cores 为空");
            assertNotNull(snapshot.mem().totalMb(), label + " mem.totalMb 为空");
            assertNotNull(snapshot.mem().usedMb(), label + " mem.usedMb 为空");
            assertFalse(snapshot.disk().isEmpty(), label + " disk 为空");
            assertNotNull(snapshot.disk().get(0).usedPct(), label + " disk.usedPct 为空");
            assertFalse(snapshot.processes().isEmpty(), label + " processes 为空");
            assertNotNull(snapshot.processes().get(0).pid(), label + " processes[0].pid 为空");
            assertFalse(snapshot.ports().isEmpty(), label + " ports 为空");
            assertNotNull(snapshot.app().healthStatus(), label + " app.healthStatus 为空");
            assertNotNull(snapshot.app().httpCode(), label + " app.httpCode 为空");
            assertNotNull(snapshot.app().respMs(), label + " app.respMs 为空");
            assertNotNull(snapshot.app().version(), label + " app.version 为空（M3 版本漂移判断依赖它）");
            assertFalse(snapshot.logTail().isEmpty(), label + " logTail 为空");
            assertNotNull(snapshot.logStats().totalLines5m(), label + " logStats.totalLines5m 为空");
        }
    }

    @Test
    @DisplayName("SSH 解析：CPU 差分、内存换算、健康码映射都要算对")
    void sshParsingIsCorrect() {
        NodeSnapshot snapshot = SshCollectorAdapter.parse("NODE_01", SSH_RAW, COLLECTED_AT);

        assertEquals(86400, snapshot.os().uptimeSec());
        assertEquals(2, snapshot.cpu().cores());
        // (100*(1-1010/1147)) = 11.94 -> 11.9
        assertEquals(11.9, snapshot.cpu().usagePct(), 0.05);
        assertEquals(1713, snapshot.mem().totalMb());   // 1755000 kB / 1024
        assertEquals(920, snapshot.mem().freeMb());     // 943000 kB / 1024
        assertEquals(793, snapshot.mem().usedMb());
        assertEquals(22.0, snapshot.disk().get(0).usedPct(), 0.01);
        assertEquals(128, snapshot.processes().get(0).pid());
        assertEquals("java", snapshot.processes().get(0).name());
        assertEquals(8081, snapshot.ports().get(0).port());
        assertEquals("UP", snapshot.app().healthStatus());
        assertEquals(200, snapshot.app().httpCode());
        assertEquals(42, snapshot.app().respMs());
        assertEquals(1, snapshot.logStats().errorCount5m());
        assertEquals("ERROR", snapshot.logTail().get(0).level());
        assertEquals("node-01", snapshot.logTail().get(0).thread());
    }

    @Test
    @DisplayName("采集失败也必须返回结构化对象，不得抛异常")
    void unreachableSnapshotIsAggregatable() {
        NodeSnapshot snapshot = NodeSnapshot.unreachable("NODE_09", COLLECTED_AT, "timeout");
        assertFalse(snapshot.reachable());
        assertEquals("NODE_09", snapshot.nodeId());
        assertNotNull(snapshot.os());
        assertNotNull(snapshot.cpu());
        assertNotNull(snapshot.app());
        assertNotNull(snapshot.logStats());
    }

    // ---------------------------------------------------------------- 辅助

    private Set<String> fieldNames(Object value) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode node = mapper.readTree(mapper.writeValueAsString(value));
        Set<String> names = new TreeSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
