# M1 仿真集群与接入 · PRD v0.1

| 项 | 内容 |
|---|---|
| 所属项目 | FleetPilot |
| 里程碑 | M1（周期 3 周） |
| 上游文档 | 需求池与优先级 v0.2（FP-A-01 ~ FP-A-07） |
| 状态 | 待评审 |
| 目标读者 | 后端开发（本人）、评审者 |

---

## 1. 背景与目标

### 1.1 背景

FleetPilot 的编排内核与 AI 诊断都依赖一份可信的、可复现的运行时环境。真实生产环境不可用于演示（合规要求），因此必须先构建一套**自包含的仿真集群**，它要同时满足两个看似矛盾的要求：

- **足够真实**：远程采集链路、并发、超时、部分失败等行为必须与生产一致，否则编排逻辑测不出来。
- **足够轻**：必须能在 2 核 / 1.75GB 的云主机上运行。

### 1.2 目标

1. 一条命令拉起 50 个节点的混合仿真集群（6 真容器 + 44 模拟节点）。
2. 50 个节点自动注册、被识别、被打标签。
3. 采集层能对两类节点走两条通道，产出**同一结构**的节点快照。
4. 能人为注入 5 类故障画像，为 M3 诊断提供素材。
5. 全栈内存占用控制在 1GB 以内。

### 1.3 非目标

- 不做编排执行（M2）
- 不做 AI 诊断（M3）
- 不做前端可视化（M4，M1 只提供 REST 接口与一个最简调试页）
- 不追求高可用、多实例部署

---

## 2. 范围

| 项 | 本期做 | 说明 |
|---|---|---|
| 仿真节点 | 6 容器 + 44 模拟 | 数量可配 |
| 节点注册 | 自动 | 启动即注册，无需手工录入 |
| 标签体系 | 是 | 环境/分组/角色/应用名 |
| 采集通道 | 双通道 | SSH / Simulated Agent |
| 快照结构 | 是 | 统一 NodeSnapshot |
| 故障注入 | 5 类画像 | 通过接口切换 |
| 采集调度 | 手动触发 + 定时轮询 | 轮询间隔可配 |
| 存储 | SQLite | V1 够用 |

---

## 3. 术语与数据模型

### 3.1 Node（节点）

| 字段 | 类型 | 说明 |
|---|---|---|
| id | string | `NODE_01` … `NODE_50` |
| name | string | 显示名，如 `app-sh-07` |
| kind | enum | `CONTAINER` / `SIMULATED` |
| groupName | string | 分组，如 `area` / `ops` |
| env | string | 环境，仿真环境统一 `sim` |
| role | string | `app` / `db` / `gateway` |
| host | string | 容器节点为容器名，模拟节点为模拟端点 |
| sshPort | int | 仅 CONTAINER |
| appPort | int | 应用端口 |
| status | enum | `UNKNOWN` / `UP` / `DOWN` / `DEGRADED` |
| tags | string[] | 自由标签 |

### 3.2 NodeSnapshot（节点快照）

统一结构，两条采集通道必须产出完全一致的字段集。

```json
{
  "nodeId": "NODE_07",
  "collectedAt": "2026-12-10T10:00:00+08:00",
  "reachable": true,
  "collectMs": 214,
  "os": { "uptimeSec": 86400 },
  "cpu": { "usagePct": 37.5, "load1": 1.2, "cores": 2 },
  "mem": { "totalMb": 1755, "usedMb": 812, "freeMb": 943 },
  "disk": [ { "mount": "/", "totalGb": 39.3, "usedGb": 7.8, "usedPct": 19.8 } ],
  "processes": [
    { "pid": 128, "name": "java", "cpuPct": 31.2, "memMb": 402, "state": "S" }
  ],
  "ports": [ { "port": 8081, "proto": "tcp", "state": "LISTEN", "pid": 128 } ],
  "app": {
    "tomcatState": "RUNNING",
    "healthStatus": "UP",
    "httpCode": 200,
    "respMs": 42,
    "jvmHeapUsedMb": 256
  },
  "logTail": [
    { "ts": "2026-12-10T09:59:58Z", "level": "ERROR", "thread": "http-nio-8081-exec-3", "logger": "c.x.OrderService", "message": "Connection reset by peer" }
  ],
  "logStats": { "errorCount5m": 12, "warnCount5m": 3, "totalLines5m": 1840 }
}
```

**约束**：
- `logTail` 最多 100 行，按时间倒序。
- 采集失败时仍返回快照对象，`reachable=false` 并带 `error` 字段，不抛异常到调度层。

---

## 4. 架构与部署拓扑

### 4.1 组成

| 服务 | 作用 | 内存上限 |
|---|---|---|
| `control-plane` | Spring Boot 控制面：注册、采集调度、REST | 350MB |
| `llm-sidecar` | Python 侧车：M1 仅占位，暴露健康检查 | 150MB |
| `node-01` … `node-06` | 真容器节点：sshd + Tomcat 风格应用桩 + 日志生成器 | 各 25MB |
| `node-sim` | 单进程模拟器，内部维护 44 个节点状态机 | 120MB |
| `db` | SQLite 文件（挂载卷），不独立进程 | — |
| `nginx` | M4 接入，M1 不部署 | — |

### 4.2 网络与端口

| 用途 | 端口 |
|---|---|
| 控制面 HTTP | 8080 |
| 模拟节点 Agent | 18080（单端口，路径区分节点：`/node/{id}/...`） |
| 真容器 SSH | 22001–22006 → 容器内 22 |
| 真容器应用 | 8081–8086 |
| Docker 网络 | `fleet-net`，子网 `172.28.0.0/16` |

### 4.3 采集通道（关键设计）

**两类节点，两条通道，同一个归一化出口。**

```java
public interface CollectorAdapter {
    boolean supports(Node node);
    NodeSnapshot collect(Node node, CollectOptions opts);
}
```

| 实现 | 适用节点 | 采集方式 |
|---|---|---|
| `SshCollector` | `CONTAINER` | SSH 执行只读命令，解析 stdout |
| `SimulatedCollector` | `SIMULATED` | HTTP 调用模拟器 Agent 接口，返回结构化指标 |

**为什么这样设计**：真容器保证远程执行链路的真实性（SSH 鉴权、超时、连接失败都会真实发生）；模拟器保证规模可达（44 个节点共用 120MB）。两者输出同一 `NodeSnapshot`，用**契约测试**保证不漂移。

### 4.4 采集命令映射（SshCollector）

| 指标 | 命令 |
|---|---|
| CPU | 两次读取 `/proc/stat`，间隔 200ms 差分 |
| 内存 | `/proc/meminfo` |
| 磁盘 | `df -P` |
| 进程 | `ps -eo pid,comm,pcpu,pmem,stat --no-headers \| head -50` |
| 端口 | `ss -lntp` |
| 应用健康 | `curl -s -o /dev/null -w '%{http_code} %{time_total}' 127.0.0.1:8081/actuator/health` |
| 日志 | `tail -n 200 <logPath>` |

**安全约束**：`SshCollector` 只允许执行上述白名单命令集合，命令字符串由代码常量提供，**不接受任何外部拼接**。SSH 用户为只读账户。

---

## 5. 功能需求

### FP-A-01 一键启动混合仿真集群

**The system shall** 提供 `docker compose up -d` 启动方式，默认生成 6 个容器节点与 44 个模拟节点，总数由环境变量 `FLEET_NODE_COUNT` 控制（支持 10 / 20 / 50 / 100）。

**验收标准**
- 首次启动（含镜像拉取）≤ 5 分钟；已构建镜像后启动 ≤ 90 秒。
- 将 `FLEET_NODE_COUNT` 设为 20 时，启动 4 容器 + 16 模拟节点，其余逻辑不变。
- 所有容器设置 `mem_limit` 与 `restart: unless-stopped`。

### FP-A-02 节点自动注册

**When** 仿真集群启动完成, **the system shall** 自动为每个节点生成注册记录，包含 id、name、kind、host、端口、标签，并将状态置为 `UNKNOWN` 后触发首轮采集。

**验收标准**
- 无任何手工录入步骤。
- 注册幂等：重复启动不产生重复节点。
- 注册失败（如模拟器未就绪）时支持重试，不阻塞控制面启动。

### FP-A-03 节点清单与标签

**The system shall** 维护节点标签，并支持标签表达式选择目标节点集合。

**标签维度**：`env` / `group` / `role` / `app`

**选择器语法**（V1 只支持简单组合）：
```
group=area AND role=app
env=sim
role=app,db          # 逗号表示 OR
```

**验收标准**
- 选择器解析结果可预览（返回匹配节点列表与数量）。
- 空选择器返回空集并给出提示，不做全量兜底。

### FP-A-04 只读采集

**The system shall** 采集进程、端口、应用健康、日志尾部、CPU/内存/磁盘六类信息。

**采集调度参数**

| 参数 | 默认 | 说明 |
|---|---|---|
| 单节点超时 | 3000ms | 超时即标记 unreachable |
| 并发槽位 | 8 | 可配 1–50 |
| 轮询间隔 | 30s | 可关闭，仅手动触发 |
| 单轮重试 | 0 次 | M1 不做重试，M2 引入 |

**验收标准**
- 50 节点全量采集一轮 < 8 秒（实测目标）。
- 单个节点超时不阻塞其他节点。
- 采集过程不写任何目标节点（只读验证：无 `> ` 重定向、无 `rm`、无 `kill`）。

### FP-A-05 快照归一化

**The system shall** 将两条通道的采集结果转换为同一 `NodeSnapshot` 结构并持久化。

**验收标准**
- 存在**契约测试**：同一份基准数据分别经 `SshCollector` 与 `SimulatedCollector` 处理后，字段集合与类型完全一致，仅数值不同。
- 字段缺失时以 `null` 保留键位，不省略字段（避免前端与诊断层做存在性分支）。

### FP-A-06 采集适配器

**The system shall** 通过 `CollectorAdapter` 接口按 `node.kind` 路由到对应实现，新增采集方式时只需新增实现类。

**验收标准**
- 路由逻辑集中在一处，无 if-else 散落。
- 未知 kind 时记录告警并返回 `reachable=false` 快照，不抛异常。

### FP-A-07 故障画像注入

**The system shall** 支持通过接口切换模拟节点的故障画像，用于制造诊断素材。

| 画像 | 表现 |
|---|---|
| `HEALTHY` | 一切正常，错误日志少量 |
| `SLOW_APP` | 健康检查响应 1200–3000ms，CPU 偏高 |
| `PORT_DEAD` | 应用端口不监听，健康检查失败 |
| `LOG_STORM` | 5 分钟内 2000+ 条 ERROR，日志尾部被同类异常占满 |
| `HIGH_CPU` | CPU 稳定 90%+，进程列表出现异常进程 |

**验收标准**
- 切换后下一轮采集即体现，无需重启。
- 画像可按节点批量设置。
- 画像状态可查询。

---

## 6. 接口设计（REST）

统一前缀 `/api/v1`，返回 `{ code, message, data }`。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/nodes` | 节点列表，支持 `group` / `role` / `status` / `kind` 过滤 |
| GET | `/nodes/{id}` | 节点详情（含标签） |
| GET | `/nodes/{id}/snapshot/latest` | 最新快照 |
| GET | `/nodes/{id}/snapshots?limit=20` | 历史快照 |
| POST | `/collect` | 触发采集，body：`{ "selector": "group=area", "timeoutMs": 3000, "persist": true }` |
| GET | `/collect/{taskId}` | 采集任务进度与二分汇总 |
| POST | `/sim/nodes/{id}/profile` | 设置故障画像，body：`{ "profile": "LOG_STORM" }` |
| GET | `/sim/nodes` | 模拟节点及其画像 |
| GET | `/health` | 控制面健康检查 |

**采集任务响应示例**

```json
{
  "taskId": "c-20261210-001",
  "status": "FINISHED",
  "total": 50,
  "ok": 48,
  "failed": 2,
  "elapsedMs": 6421,
  "failedNodes": ["NODE_13", "NODE_27"]
}
```

---

## 7. 数据模型（SQLite DDL）

```sql
CREATE TABLE node (
  id          TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  kind        TEXT NOT NULL CHECK (kind IN ('CONTAINER','SIMULATED')),
  group_name  TEXT,
  env         TEXT,
  role        TEXT,
  host        TEXT,
  ssh_port    INTEGER,
  app_port    INTEGER,
  status      TEXT NOT NULL DEFAULT 'UNKNOWN',
  created_at  TEXT NOT NULL
);

CREATE TABLE node_tag (
  node_id TEXT NOT NULL,
  tag     TEXT NOT NULL,
  PRIMARY KEY (node_id, tag)
);

CREATE TABLE snapshot (
  id             TEXT PRIMARY KEY,
  node_id        TEXT NOT NULL,
  collected_at   TEXT NOT NULL,
  reachable      INTEGER NOT NULL,
  cpu_pct        REAL,
  mem_used_mb    REAL,
  disk_used_pct  REAL,
  tomcat_state   TEXT,
  health_status  TEXT,
  http_code      INTEGER,
  resp_ms        INTEGER,
  error_count_5m INTEGER,
  warn_count_5m  INTEGER,
  collect_ms     INTEGER,
  raw_json       TEXT
);

CREATE INDEX idx_snapshot_node_time ON snapshot(node_id, collected_at DESC);

CREATE TABLE collect_task (
  id          TEXT PRIMARY KEY,
  selector    TEXT,
  status      TEXT,
  total       INTEGER,
  ok          INTEGER,
  failed      INTEGER,
  elapsed_ms  INTEGER,
  started_at  TEXT,
  finished_at TEXT
);
```

**TTL 策略**：快照保留 7 天，每日清理一次（M1 手动脚本，M2 转定时任务）。

---

## 8. 非功能需求

| 类别 | 要求 |
|---|---|
| 性能 | 50 节点全量采集 < 8s；单节点详情接口 P95 < 100ms |
| 内存 | 控制面 RSS < 400MB；全栈 < 1GB；必须启用 2–4GB swap |
| 启动 | 已构建镜像后 ≤ 90s 完成注册与首采 |
| 可观测 | 结构化 JSON 日志；采集任务有独立 taskId 贯穿 |
| 安全 | 采集命令白名单；SSH 只读账户；无任何真实地址/凭据入库；仓库提供 `scripts/check-no-secrets.sh` 自检 |
| 可移植 | `docker compose` 单文件描述，Linux/macOS 一致；Windows 需 WSL2（仅开发用） |

---

## 9. 验收清单（M1 DoD）

- [ ] `docker compose up -d` 后 90 秒内 50 节点全部注册
- [ ] 控制台调试页可列出 50 个节点及状态
- [ ] 两条采集通道产出的快照字段完全一致（契约测试通过）
- [ ] 手动触发一轮采集，返回 50/50 成功，耗时 < 8s
- [ ] 将某模拟节点设为 `PORT_DEAD`，该节点状态变为 `DOWN` 且其他节点不受影响
- [ ] 将 `FLEET_NODE_COUNT` 改为 20，系统正常工作
- [ ] 控制面 RSS < 400MB（`docker stats` 实测）
- [ ] 仓库扫描无任何真实 IP、主机名、凭据
- [ ] README 的快速开始能让陌生人独立跑通

---

## 10. 风险与开放问题

| 风险 | 影响 | 应对 |
|---|---|---|
| 2 核机构建镜像慢 | 启动体验差 | 多阶段构建 + 预构建镜像推送到 registry |
| 1.75GB 内存紧张 | 可能 OOM | 默认 50 节点，可降到 20；强制 swap；容器 mem_limit |
| 模拟器与真容器行为漂移 | 快照结构不一致 | 契约测试 + golden snapshot 基线 |
| SSH 密钥误用于生产 | 安全事故 | 仓库内密钥仅用于仿真，README 显式警告，密钥标注 `SIM-ONLY` |
| 44 模拟节点单进程 CPU 争抢 | 采集耗时波动 | 模拟器指标以伪随机+画像驱动，不做真实计算 |

**开放问题**
- Q-A1：模拟器是否需要支持 SSH 协议（当前用 HTTP Agent）。结论倾向不做，成本高收益低。
- Q-A2：快照是否需在 M1 就拆出 `metric_sample` 时序表。结论倾向 M2 再拆，M1 用 snapshot 足够。

---

## 11. 任务拆解（供创建事项）

| 编号 | 任务 | 预估 |
|---|---|---|
| T1.1 | 搭建 compose 骨架与 `fleet-net` 网络、内存限制 | 0.5 天 |
| T1.2 | 真容器节点镜像：sshd + 应用桩 + 日志生成器 | 1 天 |
| T1.3 | 模拟器 `node-sim`：44 节点状态机 + 画像注入接口 | 1.5 天 |
| T1.4 | 节点注册与标签体系 | 0.5 天 |
| T1.5 | `CollectorAdapter` + `SshCollector` | 1.5 天 |
| T1.6 | `SimulatedCollector` + 契约测试 | 1 天 |
| T1.7 | 采集调度（并发槽位、超时、任务汇总） | 1 天 |
| T1.8 | SQLite 落库 + 查询接口 + 调试页 | 1 天 |
| T1.9 | 快速开始文档 + 无密钥自检脚本 | 0.5 天 |
