# M2 编排内核 · PRD v0.1

| 项 | 内容 |
|---|---|
| 所属项目 | FleetPilot |
| 里程碑 | M2（周期 5 周） |
| 上游文档 | 需求池 v0.2（FP-B-01 ~ FP-B-07） |
| 依赖 | M1 已完成并通过云端实测（50 节点 / 2299ms / 49 UP + 1 DOWN） |
| 状态 | 待评审 |

---

## 1. 背景与目标

### 1.1 背景

M1 解决了「看见」——50 个节点的状态能采上来。M2 解决「动手」——对一批节点执行变更，并且在任何一步出问题时都可控。

这是整个项目最容易做砸、也最值钱的部分。市面上大量"运维平台"的实际形态是：
一个 for 循环遍历节点列表，SSH 执行命令，失败就打印红字。这种做法在 5 台机上没事，在 50 台机上会同时炸出三种问题：

1. **并发失控**：50 个 SSH 同时打出去，源机连接数、目标机负载一起爆。
2. **无法续跑**：第 37 台失败，你只能从头再来，前 36 台被重复执行。
3. **无从审计**：出了事故，没人能说清"谁在几点对哪些机器做了什么"。

M2 的全部设计都是为了解这三件事。

### 1.2 目标

1. 一次变更任务可对 N 个节点执行，并发度可控。
2. **任何变更必须先产出可审阅的计划**（dry-run），人工确认后才执行。
3. 中途失败可**只重跑失败节点**，已成功的节点不会被重复执行（幂等）。
4. 全过程有审计记录，可回溯"谁批准了什么计划、实际执行成什么样"。
5. 单节点失败不扩散，不影响其余节点。

### 1.3 非目标

- 不做配置管理（不替代 Ansible）
- 不做自由命令执行（动作是白名单枚举，见第 4 节）
- 不做定时任务调度（V1）
- 不做双人复核（V2 / FP-S-01）

---

## 2. 核心设计判断

### 2.1 计划（Plan）不是内部对象，而是可审阅的产物

多数实现把"计划"当成一个临时变量，执行完就丢。本项目的做法是：

> **Plan 是一份要存进数据库、要给人看的文档**，内容包含每个节点的：
> 当前状态快照、将执行的动作与参数、预期影响、风险等级、失败时的回滚方式。

为什么这么设计：**审计需要证明"批准的人当时看到了什么"**。如果只存"谁批准了任务 123"，事后无法证明批准者是否知情。存 Plan 快照，才能形成完整证据链。这一点在面试里是明显的加分项。

### 2.2 幂等靠「节点级执行记录」，不靠"重试逻辑"

每个 (taskId, nodeId) 一条执行记录，带状态和 attempt 次数。续跑时：

- `SUCCEEDED` → 跳过，不重复执行
- `FAILED` / `PENDING` → 执行

这比"在代码里写 if 判断"可靠得多，因为状态是持久化的，进程重启后依然有效。

### 2.3 执行通道与采集通道对称

M1 有 `CollectorAdapter`（SSH / 模拟两条通道）。M2 同样需要 `ExecutorAdapter`：

| 实现 | 适用节点 | 执行方式 |
|---|---|---|
| `SshExecutor` | `CONTAINER` | SSH 执行白名单动作脚本 |
| `SimulatedExecutor` | `SIMULATED` | 调用 node-sim 的变更接口 |

**价值**：50 台里如果混有无法 SSH 的节点（如云托管服务），只需新增一个 Executor 实现，编排层不动。这个对称结构是"可扩展"的具体证据。

### 2.4 失败策略显式化，不写死在代码里

同一批节点，场景不同策略就不同：
- 灰度发布：前 5 台失败就该立刻停（`ABORT_ON_FAILURE`）
- 批量巡检：错几台无所谓，跑完再说（`BEST_EFFORT`）
- 紧急修复：失败就重试 2 次（`RETRY`）

策略是任务定义的一部分，由发起人选择。

---

## 3. 术语与模型

### 3.1 TaskDefinition（任务定义）

用户提交的意图，不可变。

```json
{
  "name": "灰度升级 v1.2.0",
  "action": "VERSION_SET",
  "params": { "version": "1.2.0" },
  "targetSelector": "group=area AND role=app",
  "concurrency": 5,
  "timeoutMs": 15000,
  "failurePolicy": "ABORT_ON_FAILURE"
}
```

### 3.2 Plan（计划）

```json
{
  "planId": "p-20261210-001",
  "taskId": "t-20261210-001",
  "action": "VERSION_SET",
  "riskLevel": "MEDIUM",
  "createdAt": "2026-12-10T14:00:00+08:00",
  "estimatedDurationMs": 12000,
  "items": [
    {
      "nodeId": "NODE_03",
      "currentState": {
        "health": "UP", "version": "1.1.0", "portListening": true, "sshReachable": true
      },
      "willDo": "写入 runtime.properties version=1.2.0 并重启应用",
      "expectedEffect": "应用重启约 2-5 秒，期间不可用",
      "riskLevel": "LOW",
      "rollback": "将 version 写回 1.1.0 并重启",
      "blocked": false,
      "blockReason": null
    }
  ],
  "warnings": [
    "NODE_04 当前健康状态为 DOWN，变更可能无法验证结果"
  ]
}
```

**`blocked` 字段是重点**：计划阶段就要识别"这台机器现在不适合动"（如 SSH 不通、应用已挂），把它标出来而不是等执行时才发现。

### 3.3 NodeExecution（节点执行记录）

| 字段 | 说明 |
|---|---|
| taskId + nodeId | 联合唯一键（幂等的基础） |
| status | `PENDING` / `RUNNING` / `SUCCEEDED` / `FAILED` / `SKIPPED` |
| attempt | 执行次数 |
| startedAt / finishedAt | 时间 |
| beforeSnapshot / afterSnapshot | 变更前后快照引用，用于对比验证 |
| message | 失败原因或结果摘要 |
| rollbackHint | 回滚参数 |

### 3.4 任务状态机

```
DRAFT ──plan──> PLANNED ──approve──> APPROVED ──execute──> RUNNING ──> FINISHED
                    │                                          │
                    └── reject ──> REJECTED                    └─> ABORTED（策略触发）
```

**没有 APPROVED 就没有执行**。`execute` 接口对非 APPROVED 状态一律拒绝——这是"计划-确认-执行"不能被绕过的实现保证，不是靠流程约定。

---

## 4. 动作白名单（V1）

**不做自由 shell**。V1 三个动作，全部可验证、可回滚：

| 动作 | 参数 | 行为 | 验证方式 | 回滚 |
|---|---|---|---|---|
| `APP_RESTART` | — | 重启应用桩（kill 后由守护进程拉起） | 等待健康恢复，且重启后 5 秒内必须 UP | 再次重启 |
| `VERSION_SET` | `version` | 写入 `/app/runtime.properties` 的 `version` 字段并重启 | 健康接口返回的 version 必须等于目标值 | 写回变更前的 version |
| `APP_STOP` | — | 停止应用（制造故障，用于验证诊断链路） | 健康接口不可达 | `APP_RESTART` |

**`VERSION_SET` 是 M2 的主演示动作**：它同时具备"变更 → 验证 → 失败可重跑 → 可回滚"四个特性，一个动作就能把整套编排能力演完。

### 4.1 前置依赖（必须同步改造）

容器节点当前的 `app_stub.py` **不认识 version**。T2.1 要先改造它：

- 启动时读 `/app/runtime.properties`，取 `version`（无文件则用默认值 `1.0.0`）
- `/actuator/health` 返回体加入 `"version": "1.x.x"`
- 新增 `/version` 端点

模拟节点侧：`node-sim` 增加 `POST /node/{id}/version`、`POST /node/{id}/restart`、`POST /node/{id}/stop`，行为与真实节点对齐。

---

## 5. 功能需求

### FP-B-01 任务模型
The system shall 将一次变更表达为不可变任务定义（动作 + 参数 + 目标选择器 + 并发度 + 超时 + 失败策略），持久化后可供多次引用。

**验收**：任务定义入库后不可修改；同一任务可被重复规划（每次生成新 planId）。

### FP-B-02 计划生成（dry-run）
When 提交任务规划请求, the system shall 对每个目标节点采集当前状态并按动作类型生成变更计划，**不执行任何写操作**。

**验收**：
- 规划前后节点状态完全一致（可用快照对比证明）
- 计划包含每节点 `currentState` / `willDo` / `riskLevel` / `rollback`
- 不可执行的节点被标 `blocked=true` 并给出原因

### FP-B-03 人工确认闸门
The system shall 仅允许对 `PLANNED` 状态且 `planId` 匹配的任务执行；任何绕过确认的执行请求一律拒绝。

**验收**：直接对 `DRAFT` 任务调用 execute → HTTP 409 + 明确错误信息。

### FP-B-04 并发槽位
The system shall 限制同时执行的节点数为任务指定的并发度（默认 5，上限 50）。

**验收**：并发度设为 3 时，任一时刻 `RUNNING` 状态的节点数不超过 3（可通过审计记录的时间区间验证）。

### FP-B-05 幂等续跑
When 同一任务被再次执行, the system shall 跳过 `SUCCEEDED` 的节点，只处理 `PENDING` / `FAILED` 节点。

**验收**：50 节点任务中断后重跑，已成功节点的 `attempt` 不增加。

### FP-B-06 失败二分与定向重跑
When 执行结束, the system shall 返回成功/失败二分汇总，并支持仅对失败节点发起重跑（生成子任务，保留父任务记录）。

**验收**：`POST /tasks/{id}/retry-failed` 只对失败节点新建执行记录，父任务的 `SUCCEEDED` 记录不被改动。

### FP-B-07 失败策略
The system shall 支持三种失败策略：`ABORT_ON_FAILURE`（首个失败即停止后续）、`BEST_EFFORT`（跑完所有）、`RETRY`（失败节点自动重试 N 次）。

**验收**：同一批节点，三种策略产出不同的执行记录分布。

### FP-B-08 变更前后对比
The system shall 为每个成功节点保存变更前后快照，并提供对比视图（至少覆盖健康状态、版本号、进程存活）。

**验收**：`GET /tasks/{id}/diff` 能列出"哪些节点变更后 version 符合预期、哪些没有"。

### FP-B-09 审计日志
The system shall 记录任务全生命周期审计：创建人、规划时间、批准人、批准时的 plan 快照、每节点执行结果、耗时。

**验收**：给定 taskId 可还原完整时间线；plan 快照与批准时一致（事后修改计划不会影响已存审计）。

### FP-B-10 回滚
Where 任务已执行且保存了变更前版本, the system shall 支持生成回滚任务（对已成功节点执行反向动作）。

**验收**：`POST /tasks/{id}/rollback` 生成新任务，执行后节点 version 回到变更前值。

---

## 6. 接口设计

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/tasks` | 创建任务定义，状态 `DRAFT` |
| POST | `/api/v1/tasks/{id}/plan` | 生成计划（dry-run），状态 → `PLANNED` |
| GET | `/api/v1/tasks/{id}/plan` | 查看计划（含逐节点明细） |
| POST | `/api/v1/tasks/{id}/approve` | 批准，状态 → `APPROVED`（body 带 `approvedBy`） |
| POST | `/api/v1/tasks/{id}/execute` | 执行（仅 `APPROVED` 可用），状态 → `RUNNING` |
| GET | `/api/v1/tasks/{id}` | 任务详情 + 逐节点执行状态 |
| GET | `/api/v1/tasks/{id}/diff` | 变更前后对比 |
| POST | `/api/v1/tasks/{id}/retry-failed` | 仅重跑失败节点 |
| POST | `/api/v1/tasks/{id}/rollback` | 生成回滚任务 |
| GET | `/api/v1/audit?taskId=` | 审计时间线 |

**执行接口是异步的**：立即返回 `202 + taskId`，通过 `GET /tasks/{id}` 轮询进度。50 节点的任务不应该让 HTTP 连接挂 30 秒。

---

## 7. 数据模型（增量 DDL）

```sql
CREATE TABLE IF NOT EXISTS task (
  id              TEXT PRIMARY KEY,
  name            TEXT NOT NULL,
  action          TEXT NOT NULL,
  params_json     TEXT,
  target_selector TEXT,
  concurrency     INTEGER NOT NULL DEFAULT 5,
  timeout_ms      INTEGER NOT NULL DEFAULT 15000,
  failure_policy  TEXT NOT NULL DEFAULT 'BEST_EFFORT',
  status          TEXT NOT NULL DEFAULT 'DRAFT',
  created_by      TEXT,
  created_at      TEXT NOT NULL,
  approved_by     TEXT,
  approved_at     TEXT,
  parent_task_id  TEXT,          -- 重跑/回滚生成的任务指向父任务
  plan_json       TEXT,          -- 批准时看到的计划快照（审计证据）
  plan_id         TEXT
);

CREATE TABLE IF NOT EXISTS node_execution (
  task_id      TEXT NOT NULL,
  node_id      TEXT NOT NULL,
  status       TEXT NOT NULL DEFAULT 'PENDING',
  attempt      INTEGER NOT NULL DEFAULT 0,
  started_at   TEXT,
  finished_at  TEXT,
  message      TEXT,
  before_json  TEXT,
  after_json   TEXT,
  rollback_hint TEXT,
  PRIMARY KEY (task_id, node_id)     -- 幂等的物理保证
);

CREATE TABLE IF NOT EXISTS audit_log (
  id         TEXT PRIMARY KEY,
  task_id    TEXT,
  actor      TEXT,
  event      TEXT,      -- CREATED / PLANNED / APPROVED / EXECUTED / FAILED / ROLLED_BACK
  detail     TEXT,
  created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_exec_task_status ON node_execution(task_id, status);
CREATE INDEX IF NOT EXISTS idx_audit_task ON audit_log(task_id, created_at);
```

---

## 8. 非功能需求

| 类别 | 要求 |
|---|---|
| 性能 | 50 节点 `APP_RESTART` 全流程（含等待健康）< 90 秒；规划阶段 < 10 秒 |
| 内存 | 控制面新增逻辑后 RSS 仍 < 400MB（当前 157MB，有余量） |
| 一致性 | plan 生成到执行之间节点状态可能变化 → 执行前对每个节点重新校验前置条件，不满足则标 `SKIPPED` 而不是硬执行 |
| 安全 | 执行动作脚本为代码常量，参数只做白名单校验 + 长度限制，不拼接进 shell |
| 可观测 | 每个执行记录有独立的 startedAt/finishedAt，可用于验证并发度 |

---

## 9. 验收清单（M2 DoD）

- [ ] 创建任务 → 生成计划 → 批准 → 执行，全流程走通
- [ ] 未批准直接执行 → 被拒绝（409）
- [ ] 规划阶段不产生任何写操作（对比规划前后快照）
- [ ] 50 节点 `VERSION_SET` 执行成功，`GET /diff` 显示全部版本符合预期
- [ ] 并发度设为 3 时，同时 RUNNING 的节点数 ≤ 3
- [ ] 人为让 3 个节点失败 → 二分汇总正确 → `retry-failed` 只重跑这 3 个
- [ ] 重跑成功后，原成功节点的 attempt 未变化
- [ ] `ABORT_ON_FAILURE` 策略下，首个失败后后续节点不再执行
- [ ] 审计时间线可完整还原：谁创建、谁批准、批准了什么计划、执行结果
- [ ] 回滚任务能把版本恢复为变更前值

---

## 10. 任务拆解

| 编号 | 任务 | 预估 |
|---|---|---|
| T2.1 | `app_stub.py` 支持 version（读 runtime.properties + health 返回 version） | 0.5 天 |
| T2.2 | `node-sim` 增加变更接口（version / restart / stop） | 0.5 天 |
| T2.3 | 任务与执行记录的数据模型 + 存储层 | 1 天 |
| T2.4 | `ExecutorAdapter` 接口 + `SshExecutor` + `SimulatedExecutor` | 1.5 天 |
| T2.5 | 动作白名单实现（APP_RESTART / VERSION_SET / APP_STOP）+ 参数校验 | 1 天 |
| T2.6 | 计划生成（逐节点 dry-run + 前置条件检查 + 风险评级） | 1 天 |
| T2.7 | 执行引擎（并发槽位 / 超时 / 三种失败策略 / 幂等跳过） | 1.5 天 |
| T2.8 | 重跑失败 / 回滚 / 变更对比接口 | 1 天 |
| T2.9 | 审计日志 + 时间线接口 | 0.5 天 |
| T2.10 | 云端实测：50 节点跑通全部 DoD + 文档更新 | 1 天 |

合计约 9 天，按每周 15 小时算，5 周排期有富余（留给联调反复）。

---

## 11. 开放问题

| 编号 | 问题 | 倾向 |
|---|---|---|
| Q-M2-1 | 计划到执行间隔过长时，节点状态漂移怎么办 | 执行前重校验，不满足则 SKIPPED |
| Q-M2-2 | 并发槽位是否允许运行时调整 | V1 固定为任务级参数，不支持热改 |
| Q-M2-3 | 回滚是否需要独立审批 | 需要，回滚同样是变更，不能绕过确认闸门 |
| Q-M2-4 | 审计是否记录"查看计划"行为 | V1 不记录，只记录批准 |
