# FleetPilot

[![ci](https://github.com/xiaobaiyu888/FleetPilot/actions/workflows/ci.yml/badge.svg)](https://github.com/xiaobaiyu888/FleetPilot/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

多主机运维编排与 AI 诊断平台。面向 20 个以上 Java 应用节点的团队，把「批量发布、批量巡检、故障定位」从一堆手工脚本收敛成可审计、可回滚、可对话的系统。

> **当前进度：M1–M4 最小可用版本完成，云端实测通过**
> M1：混合仿真集群（6 真容器 + 44 模拟节点）、双通道采集、快照契约、SQLite 落库。实测 50/50 采集约 2.3s。
> M2：计划-批准-执行三阶段、并发分批、幂等续跑、失败二分、审计、对比、回滚。DoD 10/10。
> M3：证据链诊断、日志瘦身、脱敏、规则引擎 R1-R8、报告转任务、10 场景评测集、控制台诊断面板。
> 全量评测 **根因 10/10、动作 10/10、证据可追溯 10/10**，单测 24 条全绿。
> **所有诊断报告的 `degraded=true`（no_provider）是预期行为** —— 未接大模型，结论来自规则引擎。
> `DeepSeekProvider`（T3.6）已实现：在服务器 `.env` 填 `DEEPSEEK_API_KEY` 即启用，无 key 自动走规则引擎；
> 规则报告与模型报告共用同一份 schema，接上后用同一套 10 场景评测集即可对比「规则 vs 模型」。
> M4（最小可用）：单用户登录、CSRF 保护、登录失败锁定、公网 demo。
> 未完成：正式前端与双语文档。

---

## 界面

**节点矩阵**：6 个真实容器 + 44 个模拟节点，两条采集通道输出同一份 `NodeSnapshot` 契约。

![节点矩阵](docs/images/nodes.png)

**诊断报告**：结论 → 候选假设 → 事实 → 建议动作，每条结论都能指回事实编号；
证据对不上就降级，动作为 `null` 时明确写「需人工」。

![诊断报告](docs/images/diagnosis.png)

---

## 为什么需要仿真集群

真实生产环境不能用于演示，但编排逻辑又必须在**真实压力**下验证。所以本项目采用混合仿真：

| 节点类型 | 数量 | 用途 | 实现 |
|---|---|---|---|
| `CONTAINER` | 6 | 验证真实远程链路（SSH 鉴权、超时、连接拒绝） | Alpine + sshd + 应用桩 |
| `SIMULATED` | 44 | 验证规模与并发行为 | 单进程状态机（`sim/node_sim.py`） |

两类节点最终输出**同一份 `NodeSnapshot` 结构**，由契约测试兜住一致性。这样既不需要 50 台真机器，也不牺牲逻辑可信度。

---

## 前置要求

- Docker Engine 20.10+ 与 Docker Compose v2
- 可用内存 ≥ 2GB（全栈实测约 450MB，留余量）
- 端口 `18080`、`22001-22006`、`8081-8086` 未被占用

> **本机（Windows）当前未安装 Docker。** 二选一：
> 1. 安装 Docker Desktop（需启用 WSL2），本地开发用；
> 2. 直接在云主机（2 核 / 1.75GB）上部署，但需先加 swap：
>    ```sh
>    sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
>    sudo mkswap /swapfile && sudo swapon /swapfile
>    ```

---

## 快速开始

```sh
cp .env.example .env          # 按需修改节点数
docker compose up -d --build  # 首次构建约 2-4 分钟
python scripts/smoke.py       # 冒烟自检，打印 50 节点状态矩阵
```

预期输出：

```
节点状态矩阵（ok=正常  ~~=降级  !!=故障  --=不可达）
------------------------------------------------------------------------
NODE_01 ok  NODE_02 ok  NODE_03 ~~  NODE_04 !!  NODE_05 ok
NODE_06 ok  NODE_07 ok  NODE_08 ok  NODE_09 ok  NODE_10 ok
...
------------------------------------------------------------------------
总数 50 | 正常 47 | 降级 1 | 故障 1 | 不可达 0

冒烟通过：50 节点全部可探测。
```

`node-03` 默认注入 `SLOW_APP`（降级）、`node-04` 注入 `PORT_DEAD`（故障），这是刻意留的演示样本。

---

## 目录结构

```
fleetpilot/
├── docker-compose.yml        # 仿真集群编排
├── .env.example              # 节点数量与画像配置
├── node/                     # 真实容器节点
│   ├── Dockerfile
│   ├── entrypoint.sh         # sshd + 只读账户 fleet
│   └── app_stub.py           # 应用健康端点 + 真实日志文件
├── sim/                      # 节点模拟器
│   ├── Dockerfile
│   └── node_sim.py           # 单进程承载 N 个虚拟节点
├── control-plane/            # Spring Boot 控制面
│   ├── pom.xml
│   ├── build/maven-settings.xml
│   └── src/main/java/com/fleetpilot/
│       ├── collector/        # CollectorAdapter + SSH / 模拟 双通道采集
│       ├── executor/         # ExecutorAdapter + SSH / 模拟 双通道执行
│       ├── diagnosis/        # 证据链、日志压缩、脱敏、规则引擎、Provider 抽象
│       ├── registry/         # 节点自动注册
│       ├── service/          # 采集调度 / 计划 / 任务 / 诊断服务
│       ├── store/            # SQLite 持久化（快照 / 任务 / 诊断报告）
│       └── api/              # REST 接口（M1 采集 / M2 编排 / M3 诊断）
└── scripts/
    ├── smoke.py              # 冒烟自检
    ├── eval_diagnosis.py     # M3 诊断评测（10 场景）
    └── check_no_secrets.py   # 合规自检
```

## 控制面启动

### 方式一：本机直接跑（开发调试）

```sh
sh deploy/build-control-plane.sh          # 自动探测 JDK 21 与 mvn，跑测试并打包
cd control-plane
java -Xmx256m -jar target/control-plane-0.1.0.jar
```

### 方式二：跑进 compose（与仿真集群同网络）

控制面进了 compose 网络后，节点地址会变化（`node-01:22` 而不是宿主机 `node-01:22001`），
这部分由 `application-docker.yml` 自动覆盖，不用手工改配置。

```sh
sh deploy/build-control-plane.sh
scp control-plane/target/control-plane-0.1.0.jar root@<主机>:/root/fleetpilot/control-plane/target/
```

服务器上：

```sh
cd /root/fleetpilot
docker compose up -d --build
```

启动后控制台在 `<主机IP>:8080`，**需要登录**（见下一节）。公网演示时 ufw 与云安全组都要放行 8080。

需要零公网暴露时，继续用 SSH 隧道（隧道内同样要登录）：

```sh
ssh -i <私钥> -L 8080:127.0.0.1:8080 root@<主机>
# 然后本机打开 http://localhost:8080/
```

## 登录与安全（M4）

控制台与所有 `/api/**` 都需要认证，只有 `/api/v1/health`（探活）和 `/api/v1/csrf`（取 CSRF token）放行。

| 项 | 实现 |
|---|---|
| 账号 | 单用户，`FLEET_ADMIN_USER` / `FLEET_ADMIN_PASSWORD` 从环境变量注入，BCrypt 编码进内存，**不落库、不入库** |
| 浏览器 | 表单登录 + session；CSRF 用 cookie token，写请求带 `X-XSRF-TOKEN` |
| 脚本 | HTTP Basic；带 `Authorization: Basic` 的请求跳过 CSRF（浏览器不会自动附带 Basic 头，无 CSRF 面） |
| 防爆破 | 同一 IP 连续 5 次失败锁 5 分钟（内存实现，单实例） |
| 记住我 | 勾选后 7 天免登录；签名密钥 `FLEET_REMEMBER_KEY` 必须固定，否则重启后全部重登 |
| 未登录 | 浏览器（`Accept: text/html`）302 到 `/login.html`；脚本返回 401 |

账号密码由部署方在 `.env` 设置，仓库内不提供默认口令：

```sh
ssh <主机> 'grep -E "FLEET_ADMIN_(USER|PASSWORD)" /root/fleetpilot/.env'
```

首次登录后勾选「记住我」，之后 7 天内打开控制台无需再输入。

**公网 demo 的边界**：当前是 HTTP、没有 TLS，限流是单实例内存实现。只用于演示，不要放真实数据；
要长期公网运行，建议在前面加一层 Caddy/Nginx 做 TLS 与全局限流。

## M1 接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/health` | 控制面健康与节点总数 |
| GET | `/api/v1/nodes` | 节点清单，支持 group / role / status / kind 过滤 |
| GET | `/api/v1/nodes/{id}` | 节点详情 |
| GET | `/api/v1/nodes/{id}/snapshot/latest` | 最新快照 |
| GET | `/api/v1/nodes/{id}/snapshots?limit=20` | 历史快照 |
| POST | `/api/v1/collect` | 触发采集，返回任务二分汇总 |
| GET | `/api/v1/collect/{taskId}` | 任务结果 |
| POST | `/api/v1/sim/nodes/{id}/profile` | 切换模拟节点故障画像 |

## M2 编排接口

流程强制：**创建 → 生成计划（dry-run）→ 批准 → 执行**。未批准直接执行返回 409。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/tasks` | 创建任务（DRAFT） |
| POST | `/api/v1/tasks/{id}/plan` | 生成计划（只读，不产生写操作） |
| POST | `/api/v1/tasks/{id}/approve` | 批准（记录批准人与计划快照） |
| POST | `/api/v1/tasks/{id}/execute` | 执行（仅 APPROVED；FINISHED/ABORTED 可续跑） |
| GET | `/api/v1/tasks/{id}` | 任务详情 + 逐节点执行记录 |
| GET | `/api/v1/tasks/{id}/diff` | 变更前后对比（看「是否达成目标」，不只是「是否有变化」） |
| POST | `/api/v1/tasks/{id}/retry-failed` | 仅对失败节点生成重跑任务 |
| POST | `/api/v1/tasks/{id}/rollback` | 生成回滚任务（DRAFT，仍需走批准） |
| GET | `/api/v1/tasks/{id}/audit` | 审计时间线 |

动作白名单（V1）：`APP_RESTART` / `VERSION_SET` / `APP_STOP`。**不提供自由 shell。**

## M3 诊断接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/diagnose` | 发起诊断，返回带证据链的报告 |
| GET | `/api/v1/diagnosis/{id}` | 查历史报告 |
| GET | `/api/v1/nodes/{id}/diagnoses` | 某节点诊断历史 |
| POST | `/api/v1/diagnosis/{id}/to-task` | 把推荐动作转成 M2 任务（DRAFT） |

报告的结论**必须能指回事实编号**，否则 `grounded=false` 并降级。推荐动作只能是 M2 白名单动作，
`action=null` 表示"需人工处理"——宁可不给动作，也不给错的动作。

### 评测集（10 场景）

```sh
FLEET_BASE=http://127.0.0.1:8080 FLEET_SIM=http://127.0.0.1:18080 \
  python3 scripts/eval_diagnosis.py
python3 scripts/eval_diagnosis.py --only S2,S9    # 只跑指定场景
```

判定按 **根因枚举** 比对，不做文本相似度（套话刷不了分）；结果落盘 `build/eval-<时间戳>.json`。
场景与 `docs/M3-AI诊断-PRD-v0.1.md` 第 6 节一一对应，全部通过公开接口构造，不碰内部状态：

| # | 场景 | 标准答案 | 期望动作 |
|---|---|---|---|
| S1 | 端口失联 `PORT_DEAD` | `APP_DOWN` | `APP_RESTART` |
| S2 | 异常刷屏 `LOG_STORM` | `LOG_STORM` | 需人工 |
| S3 | 应用变慢 `SLOW_APP` | `SLOW_APP` | 无 |
| S4 | CPU 饱和 `HIGH_CPU` | `HIGH_CPU` | 无 |
| S5 | 人为停止应用 | `APP_DOWN` | `APP_RESTART` |
| S6 | 变更后故障（M2 变更 → 停应用） | `APP_DOWN`，且 facts 须含 `RECENT_CHANGE` | `APP_RESTART` |
| S7 | 版本漂移 | `VERSION_DRIFT` | 需人工指定目标版本 |
| S8 | 磁盘将满 `DISK_FULL` | `DISK_FULL` | 无 |
| S9 | 重启循环（3 轮 UP→DOWN） | `RESTART_LOOP` | 需人工 |
| S10 | 全部正常 | `NONE` | 不产生动作 |

云端实测（同一套场景，两种 Provider）：

| Provider | 根因 | 动作 | 证据可追溯 | 平均耗时 |
|---|---|---|---|---|
| 规则引擎（无 key） | 10/10 | 10/10 | 10/10 | 65 ms |
| DeepSeek `deepseek-flash` | 10/10 | 10/10 | 10/10 | 3003 ms |

S2 自适应等待错误计数真正越过阈值，S9 交替采集制造状态跳变 —— 两处都是为了让结果可复现，不靠猜秒数。
模型版首轮曾出现「S2/S4 不该给动作却给了」，加上动作白名单约束后才恢复 10/10 —— 这条差异本身就值得记下来。

---

## 操作故障画像

模拟节点支持 6 类画像，用于制造诊断素材：

| 画像 | 现象 |
|---|---|
| `HEALTHY` | 正常 |
| `SLOW_APP` | 健康检查 1200-3000ms，CPU 偏高但未饱和 |
| `PORT_DEAD` | 应用端口不监听，健康检查失败 |
| `LOG_STORM` | 每秒 14-22 条 ERROR，5 分钟累计 2000+ |
| `HIGH_CPU` | CPU 85%+，出现异常进程 |
| `DISK_FULL` | 根分区使用率 93.5%，其余指标正常（M3 评测 S8 专用） |

```sh
# 单个节点
curl -X POST -H "Content-Type: application/json" \
  -d '{"profile":"LOG_STORM"}' http://localhost:18080/node/NODE_07/profile

# 批量（全部模拟节点）
curl -X POST -H "Content-Type: application/json" \
  -d '{"profile":"HIGH_CPU","all":true}' http://localhost:18080/profiles

# 指定多个
curl -X POST -H "Content-Type: application/json" \
  -d '{"profile":"PORT_DEAD","ids":["NODE_11","NODE_12"]}' http://localhost:18080/profiles
```

容器节点（NODE_01-06）通过各自端口操作：`curl -X POST -d '{"profile":"SLOW_APP"}' http://localhost:8083/profile`

---

## 接口一览（模拟器）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 进程健康与节点数 |
| GET | `/nodes` | 全部节点摘要 |
| GET | `/node/{id}/metrics` | 节点快照（NodeSnapshot 契约） |
| GET | `/node/{id}/logs?lines=50` | 日志尾部（最多 200 行） |
| GET | `/node/{id}/profile` | 当前画像 |
| POST | `/node/{id}/profile` | 切换画像 |
| POST | `/profiles` | 批量切换 |

---

## 安全声明

- 本仓库内的 `SSH_PASSWORD`、主机密钥、日志内容**仅用于仿真**，标注 `SIM-ONLY`。
- 采集/变更账户 `fleet` 为非 root 账户；`/app` 与 `/var/log/tomcat` 归其所有，
  控制面只允许执行代码内写死的命令白名单（**不提供自由 shell**）。
- 控制台目前无认证，公网只应通过 SSH 隧道访问，不要开放 `0.0.0.0/0`。
- 部署到任何真实环境前，必须改为**仅密钥认证**并移除密码登录。
- 仓库内不得出现任何真实主机地址、凭据、客户信息。

### 合规自检（提交前必跑）

```sh
python3 scripts/check_no_secrets.py     # 退出码 0 才允许提交
```

检查项：可疑 IPv4、非仿真端口、私钥内容、凭据字面量、本地黑名单。
允许的 IPv4 只有三类：回环、`172.28.*` 仿真网段、RFC 5737 文档专用网段
（`192.0.2.*` / `198.51.100.*` / `203.0.113.*`，按标准不会分配给任何真实主机）。

设计上刻意**不把真实地址写进检查脚本**——那样的脚本本身就是一次泄露。
但脱敏单测必须造「看起来像真实」的假样本，否则测不出脱敏是否生效；这类文件用文件头
`SIM-SAMPLE-FILE` 显式声明，脚本只豁免凭据 / 私钥字面量，**IP 与本地黑名单仍严格检查**——
真实地址不会因为加了标记就被放行。需要的私密词表放在 `scripts/.forbidden.local`
（已 gitignore），本机存在即可，不入库。

---

## 排查记录

**节点全部显示不可达，但 `curl` 是通的？**

大概率是 `localhost` 解析到了 IPv6。Python 的 `localhost` 可能优先解析到 `::1`，
而 `docker compose` 的端口发布通常只有 IPv4（`0.0.0.0:8081->8081/tcp`），
于是 `::1:8081` 上没人监听，表现为"连接被拒"的假故障。

```bash
docker compose ps              # 看 PORTS 列有没有 [::]:8081
curl http://127.0.0.1:8081/actuator/health    # 用 IPv4 验证
```

本项目所有脚本统一使用 `127.0.0.1`，如需覆盖：`FLEET_HOST=... python3 scripts/smoke.py`。

**查看容器重启与 OOM 情况**（注意 `RestartCount` 是顶层字段，不在 `.State` 下）：

```bash
docker inspect -f '{{.State.Status}} restarts={{.RestartCount}} oom={{.State.OOMKilled}}' node-01
```

## 接入大模型（可选）

默认不接模型：诊断走规则引擎，报告 `degraded=true / degradeReason=no_api_key`。
接 DeepSeek 只需一个环境变量，**代码不用改**：

```sh
# 1) 在服务器项目目录编辑 .env（已 gitignore，不会入库）
cd /root/fleetpilot
vi .env
# 找到 DEEPSEEK_API_KEY 那一行，在等号后面填上你的 key

# 2) 让容器读到新环境变量
docker compose up -d --force-recreate control-plane

# 3) 验证：degraded 应为 false，provider 为 deepseek:<model>，tokensIn > 0
curl -s -X POST -H 'Content-Type: application/json' \
  -d '{"nodeId":"NODE_04"}' http://127.0.0.1:8080/api/v1/diagnose \
  | python3 -c "import json,sys; d=json.load(sys.stdin)['data']; print(d['degraded'], d['degradeReason'], d['cost'])"
```

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `DEEPSEEK_API_KEY` | 空 | 留空 = 规则模式；**只写服务器 `.env`**，不要提交或贴到聊天里 |
| `DEEPSEEK_MODEL` | `deepseek-flash` | 也可换 `deepseek-v4-pro` |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com/v1/chat/completions` | OpenAI 兼容端点 |
| `FLEET_DIAG_PROVIDER` | `auto` | `auto` / `rule` / `deepseek` |

降级链（任何一环失败都不会让诊断接口 500）：

- 无 key / `FLEET_DIAG_PROVIDER=rule` → 规则引擎，`no_api_key` / `no_provider`
- 超时、非 200（401/402/429）、响应不是 JSON → 规则引擎，`provider_error`
- 结论引用了不存在的 fact 编号 → **回落到规则结果**，`ungrounded_conclusion`
- 超出 token 预算 → 截断日志正文，facts 永远保留

实测（`deepseek-flash`，2026-12-10）：单次诊断 1.3–7.2 秒、约 560–900 tokens，成本约 ¥0.0004/次；
10 场景评测根因 / 动作 / 证据均 10/10。两个必须知道的行为差异：

- 模型会返回**中文症状描述**而不是枚举名（如「应用进程崩溃，端口未监听」），
  解析层做了关键词映射回枚举，否则一次好诊断会被判成 `UNKNOWN`。
- 模型**很愿意给动作**（日志风暴也建议重启），所以动作要再过一道白名单：
  只有 `APP_DOWN` / `CHANGE_INDUCED` 允许自动处置，其余一律转「需人工」。

**安全边界**：key 只存在于服务器 `.env` 与容器环境变量；prompt 里只有 facts 与已脱敏日志，
不发送原始日志、主机名或凭据；`Authorization` 头不会写进应用日志。

## 已知限制

- **容器节点的 mem/disk 读的是宿主机指标**（`/proc/meminfo` 在容器内看到宿主），6 个容器数字相同。
  真实多机场景无此问题，仿真环境属已知限制。
- **SSH 通道的 `logStats` 是尾部 100 行采样**，不是真正 5 分钟滑窗；规则 R2 因此采用
  「绝对数 > 500 **或** 尾部 ≥50 行且错误占比 ≥50%」双判据，兼容两条采集通道。
- 报告 `degraded=true` 且 `cost.tokensIn/Out=0`：尚未接大模型。但 `grounded` 证据校验、
  脱敏、日志瘦身、四路降级都已按真模型的标准实现，接 Provider 时无需改报告 schema。
- 诊断 V1 只做单节点；多节点关联（同组多台同时 DOWN）留给 V2。
- 诊断前会检查快照年龄，**超过 60 秒先自动重采一次**。否则手动点「诊断」可能基于一小时前的状态，
  曾出现「端口早就恢复、模型仍说端口不通」这类假结论。
- 登录失败锁定是**单实例内存**实现：多实例部署时各实例计数独立，需要换成 Redis 才能全局限流。
- 公网 demo 走 HTTP，没有 TLS；登录密码在传输层是明文（仅限演示环境）。

## 下一步

| 里程碑 | 内容 | 状态 |
|---|---|---|
| M1 | 仿真集群、节点注册、双通道采集、SQLite 落库、调试台 | 已完成，云端 50/50 采集 |
| M2 | 编排内核：任务模型、并发槽位、幂等续跑、失败二分、审计、对比、回滚 | 已完成，DoD 10/10 |
| M3 | AI 诊断：证据链、脱敏层、降级、规则引擎、10 场景评测集、诊断面板 | 已完成（规则引擎版），评测 10/10 |
| M3 / T3.6 | `DeepSeekProvider`（纯 HTTP）+ 证据校验 + 四路降级 | **已完成并实测**：10/10，单次约 3s / 600 tokens |
| M4 最小可用 | 单用户登录、CSRF、失败锁定、公网 demo | **已完成** |
| M4 剩余 | 正式前端（图表/证据链可视化）、双语文档、TLS 反代 | 未开始 |

接模型时不需要改评测脚本：把 key 写进服务器环境变量，新增一个 `DiagnosisProvider` 实现，
用同一份 10 场景评测集对比「规则 vs 模型」，直接量化模型带来了多少提升。

需求与设计文档见 [`docs/`](docs/)：需求池、M1/M2/M3 PRD（含验收清单与实测回填）。
