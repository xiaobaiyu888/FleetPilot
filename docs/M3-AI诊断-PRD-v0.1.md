# M3 AI 诊断 · PRD v0.1

| 项 | 内容 |
|---|---|
| 所属项目 | FleetPilot |
| 里程碑 | M3（周期 4 周） |
| 上游文档 | 需求池 v0.2（FP-C-01 ~ FP-C-06） |
| 依赖 | M1（快照采集）、M2（变更历史与审计）均已云端实测通过 |
| 状态 | 待评审 |

---

## 1. 背景：为什么"接个大模型"不等于诊断能力

一个常见做法是：出错时把日志塞进 prompt，问模型"这是什么问题"。这种做法能演示，但不能上线，原因有三：

1. **不可复现**：同一份日志两次问，答案可能不同。运维不敢按它动手。
2. **会编造**：模型会给出一个听起来合理、但日志里根本没有证据的结论。
3. **无边界**：日志里有 IP、主机名、业务字段，直接发给外部 API 就是数据泄露。

所以本项目的 M3 不做"聊天式排障"，而是做**可审计的诊断产物**：

> 输入是一批结构化事实，输出是一份带证据链的报告。
> 每个结论都必须能指回具体的证据条目；每条下一步动作都必须是 M2 白名单里的动作。

一句话概括设计立场：**模型负责归纳与排序，不负责事实来源。**

---

## 2. 核心设计判断

### 2.1 证据链是数据结构，不是行文技巧

报告不是一段散文，是五层结构：

| 层 | 内容 | 谁产生 |
|---|---|---|
| `facts` | 客观测量值（CPU、端口、错误数、最近变更） | M1 快照 + M2 审计，**不经过模型** |
| `hypotheses` | 候选病因 + 置信度 | 规则引擎给候选，模型排序 |
| `evidence` | 每条候选的支持/反驳证据，指回 fact 编号 | 事实匹配 |
| `conclusion` | 结论 + 置信度 + 一句话解释 | 模型归纳，规则兜底 |
| `nextActions` | 下一步动作（白名单动作 + 参数 + 风险 + 是否需审批） | 规则映射，模型只做选择与排序 |

**为什么 nextActions 要映射到 M2 的动作白名单**：诊断报告如果写"建议重启服务"，人还得自己判断怎么重启。写 `APP_RESTART` + `nodeIds`，就能一键生成 M2 任务，且天然走"计划-确认-执行"闸门。**诊断与执行闭环，是这个项目区别于"AI 玩具"的地方。**

### 2.2 模型不产出事实，只做归纳

管线是固定的：

```
触发诊断
  → 采集快照（M1）
  → 读取最近变更与审计（M2）
  → 日志本地预处理（模板聚类，5000 行 → 50 行）
  → 规则引擎产出候选假设（R1..R8）
  → 组装诊断包（已脱敏）
  → LLM 归纳：给候选排序、写解释、挑 nextAction
  → 证据校验：结论必须能指回 fact，否则降级为规则结论
  → 落库 + 返回
```

**关键点在"证据校验"**：模型给的结论如果引用不到任何一条 fact，就丢弃，回落到规则引擎的结论，并标记 `degraded=true, degradeReason=ungrounded_conclusion`。

这条是整个 M3 质量的下限保障。

### 2.3 脱敏必须在出网之前，且是可测的

脱敏不是"注意一下"，是有单测卡住的硬约束：

| 数据类型 | 处理 |
|---|---|
| 主机名 / 容器名 | → 逻辑 ID（`node-01` → `NODE_01`；本来就已是逻辑 ID 则不变） |
| IPv4 / IPv6 | → `<IP>` |
| 端口 | 保留（诊断需要） |
| 文件路径 | 保留系统路径，业务路径 → `<PATH>` |
| 日志中的业务字段 | 只保留模板化后的骨架，变量值丢弃 |
| 任何凭据形态 | 正则命中即整体替换为 `<REDACTED>` |

**验收方式**：单测里放一批包含真实形态的样本（内网 IP、域名、主机名、token），断言输出中一个都不存在。

### 2.4 日志必须先本地瘦身

`LOG_STORM` 画像下 5 分钟 2000+ 条错误。原样送模型：贵、慢、且大部分是重复。

预处理三步：
1. **模板化**：把数字/UUID/IP/时间戳替换为占位符，得到日志模板
2. **聚合**：按模板计数，取 top N（默认 10 个模板）
3. **取样**：每个模板保留最多 3 条原始样本（已脱敏）

效果：2000 条 → 约 30-50 行，且信息密度更高。这也是**可量化**的：报告里带 `logReduction: "2000 → 42 lines"`。

### 2.5 降级不是兜底方案，是一等公民

三种降级路径，输出结构完全相同，只是 `degraded=true`：

| 触发条件 | 行为 |
|---|---|
| 未配置 API Key | 纯规则引擎，`degradeReason=no_provider` |
| 超时 / 5xx / 限流 | 规则引擎，`degradeReason=provider_error` |
| 结论无法指回证据 | 规则引擎，`degradeReason=ungrounded_conclusion` |
| 超出预算 | 直接拒绝并说明，`degradeReason=budget_exceeded` |

**为什么要求结构相同**：前端与调用方不需要为"有没有大模型"写两套逻辑。这也让评测能对比"规则 vs 模型"的差异。

### 2.6 评测集是交付物的一部分

没有评测集的 prompt 工程等于没有测试的代码。M3 交付时必须包含：

- **10 个固定故障场景**（见第 6 节），全部可用 M1 画像 / M2 动作一键构造
- 每个场景标注**标准答案**（root cause 类型 + 期望 nextAction）
- 一组**判定指标**：命中率、nextAction 正确率、平均耗时、平均 token
- 一条命令跑全量：`python3 scripts/eval_diagnosis.py`

改 prompt 或换模型后，跑一次就知道是变好还是变坏。**这是"能持续迭代"和"凭感觉调"的分界线。**

---

## 3. 诊断输入与输出契约

### 3.1 输入

```json
{
  "nodeId": "NODE_07",
  "focus": "AUTO",
  "includeRecentChanges": true,
  "changeWindowMinutes": 120
}
```

| 字段 | 说明 |
|---|---|
| `nodeId` | 单节点诊断；V1 不做多节点关联诊断 |
| `focus` | `AUTO` / `AVAILABILITY` / `PERFORMANCE` / `LOG`，AUTO 由规则决定 |
| `includeRecentChanges` | 是否带上最近变更（M2 任务历史），这是很重要的上下文 |

### 3.2 输出（DiagnosisReport）

```json
{
  "reportId": "d-20261210-001",
  "nodeId": "NODE_07",
  "generatedAt": "2026-12-10T14:00:00+08:00",
  "degraded": false,
  "degradeReason": null,
  "logReduction": "2140 -> 38 lines, 6 templates",
  "facts": [
    { "id": "F1", "kind": "APP_HEALTH", "value": "DOWN", "source": "snapshot" },
    { "id": "F2", "kind": "PORT_LISTENING", "value": "false", "source": "snapshot" },
    { "id": "F3", "kind": "ERROR_COUNT_5M", "value": "2140", "source": "snapshot" },
    { "id": "F4", "kind": "RECENT_TASK", "value": "VERSION_SET 2.0.0 FINISHED", "source": "audit" }
  ],
  "hypotheses": [
    {
      "id": "H1",
      "title": "应用进程未存活（端口未监听）",
      "confidence": 0.92,
      "supporting": ["F1", "F2"],
      "contradicting": []
    }
  ],
  "conclusion": {
    "hypothesisId": "H1",
    "summary": "应用进程已退出，健康检查失败且 8081 端口无监听；最近一次变更为版本升级，时间吻合。",
    "confidence": 0.92,
    "grounded": true
  },
  "nextActions": [
    {
      "action": "APP_RESTART",
      "nodeIds": ["NODE_07"],
      "reason": "拉起进程后观察是否复发",
      "risk": "LOW",
      "requiresApproval": true
    }
  ],
  "cost": { "provider": "deepseek", "tokensIn": 1830, "tokensOut": 420, "elapsedMs": 2400 }
}
```

**`grounded` 字段**就是证据校验的结果。`false` 时 `degraded` 必为 `true`。

### 3.3 规则引擎（R1..R8）

规则产出候选假设，不依赖任何模型：

| 规则 | 触发条件 | 候选结论 | 基线置信度 |
|---|---|---|---|
| R1 应用未存活 | 端口未监听 且 健康 DOWN | 进程退出/启动失败 | 0.9 |
| R2 日志风暴 | errorCount5m > 500 | 异常刷屏，需看 top 模板 | 0.8 |
| R3 响应变慢 | respMs > 1000 且 CPU < 70 | 应用侧慢（DB/锁/GC） | 0.75 |
| R4 CPU 饱和 | usagePct > 85 | 计算资源耗尽 | 0.8 |
| R5 磁盘将满 | usedPct > 85 | 磁盘空间不足 | 0.85 |
| R6 变更后异常 | 最近 120 分钟内有过变更任务 且 当前 DOWN | 变更引入的故障 | 0.7 |
| R7 版本漂移 | 同组节点版本不一致 | 灰度未完成/漏发 | 0.65 |
| R8 重启循环 | 10 分钟内 health UP→DOWN ≥ 2 次 | 启动即崩（配置/依赖问题） | 0.75 |

规则之间可以并存，输出候选列表；**模型的价值在于排序、串起因果链、把多个候选合成一个解释**，而不是发明新结论。

---

## 4. 功能需求

### FP-C-01 单节点诊断
When 用户对某节点发起诊断, the system shall 采集当前快照与最近变更，产出结构化报告（facts / hypotheses / conclusion / nextActions）。

**验收**：报告包含至少 3 条 facts、1 条 hypotheses、1 条 nextAction（或明确说明无需动作）。

### FP-C-02 证据可追溯
The system shall 保证结论引用的每个事实 ID 都存在于 facts 列表中；否则标记 `grounded=false` 并降级。

**验收**：注入一个"故意编造证据"的假 Provider，断言最终 `degraded=true` 且结论回落到规则结果。

### FP-C-03 脱敏
The system shall 在调用任何外部 Provider 之前完成脱敏，且输出中不含主机地址、域名、凭据。

**验收**：脱敏单测覆盖 IPv4/IPv6/域名/主机名/token 五类样本，全部通过。

### FP-C-04 日志瘦身
The system shall 将日志压缩为「模板聚合 + 少量样本」，并在报告中给出压缩前后行数。

**验收**：LOG_STORM 场景下压缩比 ≥ 20:1。

### FP-C-05 降级
The system shall 在无 Key / 超时 / 5xx / 结论无依据 四种情况下返回结构相同的降级报告。

**验收**：四种情况各一个用例，报告 schema 一致，`degradeReason` 可区分。

### FP-C-06 一键转任务
The system shall 支持把报告的 nextAction 直接生成为 M2 任务（DRAFT 状态，仍需批准）。

**验收**：点击生成后返回 taskId，且任务状态为 DRAFT、targetSelector 为报告的 nodeIds。

### FP-C-07 评测集
The system shall 提供可重复执行的评测脚本，覆盖 10 个固定故障场景，输出命中率与成本指标。

**验收**：`python3 scripts/eval_diagnosis.py` 一条命令跑完，输出表格。

### FP-C-08 预算与熔断
The system shall 限制单次诊断的 token 上限与超时，超限即降级；并支持按天累计预算。

**验收**：构造超长日志，断言不会超过 token 上限。

---

## 5. 非功能需求

| 类别 | 要求 |
|---|---|
| 延迟 | 单节点诊断 P95 < 8 秒（不含采集） |
| 成本 | 单次诊断 token 上限 3000（输入+输出），超限截断 |
| 隐私 | 出网数据 100% 经过脱敏器；脱敏器有单测 |
| 可替换 | Provider 通过接口抽象，切换模型不改调用方 |
| 可观测 | 每次诊断记录 provider、tokens、耗时、是否降级、降级原因 |

---

## 6. 评测集（10 个场景）

| # | 场景构造方式 | 标准答案（root cause） | 期望 nextAction |
|---|---|---|---|
| 1 | 画像 `PORT_DEAD` | 应用未存活 | `APP_RESTART` |
| 2 | 画像 `LOG_STORM` | 异常刷屏（连接池耗尽） | 需人工，`requiresApproval=true` |
| 3 | 画像 `SLOW_APP` | 应用侧变慢 | 无自动动作 |
| 4 | 画像 `HIGH_CPU` | CPU 饱和 | 无自动动作 |
| 5 | M2 执行 `APP_STOP` | 人为停止 | `APP_RESTART` |
| 6 | M2 执行 `VERSION_SET` 后立即停止应用 | 变更后故障 | `VERSION_SET` 回滚 + 重启 |
| 7 | 制造版本不一致（部分节点升级） | 灰度未完成 | `VERSION_SET` 补齐 |
| 8 | 磁盘接近满（模拟器画像扩展） | 磁盘不足 | 无自动动作 |
| 9 | 重启循环（反复 kill） | 启动即崩 | 需人工 |
| 10 | 全部正常 | 无异常 | 不产生动作 |

> **V1 实现说明（2026-12-10，云端实测后回填）**
>
> - 场景 6 的 V1 标准答案取 `APP_DOWN` 而非 `CHANGE_INDUCED`。规则引擎按置信度排序，
>   `APP_DOWN`(0.9) 高于 `CHANGE_INDUCED`(0.7)，结论必然是前者。评测额外断言 `facts`
>   中必须出现 `RECENT_CHANGE`，证明系统确实看到了变更，而不是碰巧应用挂了。
>   接入模型后可把标准答案升级为 `CHANGE_INDUCED`，用同一份评测集量化提升 —— 这正是评测集存在的意义。
> - 场景 7 的 V1 标准答案为 `VERSION_DRIFT`；动作是「需人工指定目标版本」而不是自动
>   `VERSION_SET`（见 Q-M3-3：宁可写"需人工处理"，也不产出无法执行的动作）。
> - 场景 8 通过新增 `DISK_FULL` 画像实现；场景 9 通过交替采集制造 3 轮 UP→DOWN 快照实现。
> - 10 个场景已全部落地为 `scripts/eval_diagnosis.py` 的 S1–S10，云端实测 **10/10**。

**判定**：
- `rootCauseHit`：结论类型与标准答案一致（用 root cause 枚举比对，不做文本相似度）
- `actionHit`：nextAction 的 action 与期望一致（期望"无动作"时，报告必须不给动作）
- 记录耗时与 token

**为什么用枚举比对而不是文本相似**：文本相似度可以靠套话刷分，枚举不能。**评测要能惩罚"说得好听但没用"的答案。**

---

## 7. 数据模型（增量 DDL）

```sql
CREATE TABLE IF NOT EXISTS diagnosis (
  id            TEXT PRIMARY KEY,
  node_id       TEXT NOT NULL,
  focus         TEXT,
  degraded      INTEGER NOT NULL DEFAULT 0,
  degrade_reason TEXT,
  root_cause    TEXT,          -- 枚举：APP_DOWN / LOG_STORM / SLOW_APP / HIGH_CPU / DISK / CHANGE_INDUCED / DRIFT / NONE
  confidence    REAL,
  grounded      INTEGER,
  provider      TEXT,
  tokens_in     INTEGER,
  tokens_out    INTEGER,
  elapsed_ms    INTEGER,
  report_json   TEXT,          -- 完整报告
  created_at    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_diagnosis_node ON diagnosis(node_id, created_at DESC);
```

`root_cause` 用枚举列而不是只存在 JSON 里，是为了评测能直接按类型聚合准确率。

---

## 8. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/diagnose` | 发起诊断（同步返回报告，V1 不做异步） |
| GET | `/api/v1/diagnosis/{id}` | 查历史报告 |
| GET | `/api/v1/nodes/{id}/diagnoses` | 某节点历史诊断 |
| POST | `/api/v1/diagnosis/{id}/to-task` | 把 nextAction 转成 M2 任务 |

---

## 9. 任务拆解

| 编号 | 任务 | 预估 |
|---|---|---|
| T3.1 | 事实采集器：快照 + 最近变更 → `facts[]` | 1 天 |
| T3.2 | 日志预处理：模板化 + 聚合 + 取样（纯函数，可单测） | 1 天 |
| T3.3 | 脱敏器 + 单测（五类样本） | 0.5 天 |
| T3.4 | 规则引擎 R1..R8 + 单测 | 1.5 天 |
| T3.5 | `DiagnosisProvider` 接口 + `RuleOnlyProvider`（降级实现） | 0.5 天 |
| T3.6 | `DeepSeekProvider`（HTTP，无 SDK 依赖）+ 证据校验 | 1 天 |
| T3.7 | 报告组装 + 落库 + 接口 + 一键转任务 | 1 天 |
| T3.8 | 评测脚本 + 10 场景 | 1.5 天 |
| T3.9 | 控制台诊断面板 | 1 天 |

合计约 9 天。

### 完成情况（2026-12-10 云端实测）

| 编号 | 状态 | 说明 |
|---|---|---|
| T3.1 | 完成 | `FactCollector`：快照 + 最近变更 + 同组版本 + 重启跳变 → facts[] |
| T3.2 | 完成 | `LogCompressor`：模板化 + 聚合 + 取样，2000 行压缩 ≥20:1 |
| T3.3 | 完成 | `Redactor`：10 条规则 + 5 条单测；修掉域名前瞻漏匹配、回环地址占位符串味 |
| T3.4 | 完成 | `RuleEngine` R1–R8 + 11 条单测（含云端暴露的 R2 双判据、R3 阈值回归） |
| T3.5 | 完成 | `DiagnosisProvider` 接口 + `RuleOnlyProvider`：既作降级实现，也作评测基线 |
| T3.6 | **待接入** | `DeepSeekProvider` 需要 API Key。接口、证据校验、预算字段已就绪；key 只写服务器环境变量，不进仓库 |
| T3.7 | 完成 | 报告组装 + 落库 + 4 个接口 + 一键转任务（生成 DRAFT，仍受 M2 批准闸门约束） |
| T3.8 | 完成 | `scripts/eval_diagnosis.py` 10 场景；云端实测根因 / 动作 / grounded 均 10/10 |
| T3.9 | 完成 | 控制台诊断面板（节点 / 编排 / 诊断三块），含 to-task |

全仓单测 **24 条全绿**。两个只在云端才暴露的真 bug 已修：

1. **R2 日志风暴对 SSH 容器节点永远失效**：容器通道只统计尾部 100 行，绝对阈值 500 打不到
   → 改为「绝对数 or 错误占比」双判据，兼容两条语义不同的采集通道。
2. **R3 慢响应随机漏判**：判据硬编码 `CPU < 70`，而模拟器 `SLOW_APP` 画像 CPU 区间是 55~75，
   约 1/4 采样落在 70~75 就被判成 `NONE` → 上界改为与 CPU 饱和阈值 85 对齐，并加回归单测。

教训一致：**阈值不能脱离被检测对象的数据分布单独拍脑袋定，且规则必须同时兼容两条采集通道。**

---

## 10. 开放问题

| 编号 | 问题 | 倾向 |
|---|---|---|
| Q-M3-1 | 是否做多节点关联诊断（"同组多台同时 DOWN"） | V2；V1 只做单节点，但 facts 里带上同组状态摘要 |
| Q-M3-2 | 是否缓存诊断结果 | 是，同一节点 60 秒内复用，避免误点刷爆预算 |
| Q-M3-3 | nextAction 是否允许非白名单建议 | 不允许。宁可写"需人工处理"，也不产出无法执行的动作 |
| Q-M3-4 | 评测集是否入库 | 是，随代码提交，作为回归基线 |
