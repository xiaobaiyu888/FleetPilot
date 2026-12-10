#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
FleetPilot 节点模拟器（node-sim）

一个进程承载 N 个虚拟节点，对控制面暴露统一的 Agent HTTP 接口。

设计约束（来自 PRD 第 4 节资源预算）：
1. 单进程承载 44 个节点，进程内存目标 < 160MB
2. 每个节点有独立状态机、独立日志环形缓冲、可切换的故障画像
3. 只依赖 Python 标准库 —— 无第三方包，镜像小、启动快
4. 指标由「画像 + 带种子的随机数」生成，同一节点在 2 秒窗口内读数稳定可复现

对外接口：
  GET  /health                      进程健康与节点总数
  GET  /nodes                       全部节点摘要
  GET  /node/{id}/metrics           节点快照（结构与 NodeSnapshot 对齐）
  GET  /node/{id}/logs?lines=50     节点日志尾部
  GET  /node/{id}/profile           当前故障画像
  POST /node/{id}/profile           {"profile": "LOG_STORM"}
  POST /profiles                    批量设置 {"profile": "X", "ids": [...]} 或 {"profile": "X", "all": true}
"""

import json
import math
import os
import random
import threading
import time
from collections import deque
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

# ---------------------------------------------------------------- 配置

SIM_NODE_COUNT = int(os.environ.get("SIM_NODE_COUNT", "44"))
SIM_START_INDEX = int(os.environ.get("SIM_START_INDEX", "7"))
SIM_PORT = int(os.environ.get("SIM_PORT", "18080"))

# DISK_FULL 是 M3 评测集第 8 个场景专用的画像：只抬高磁盘使用率，
# 其余指标保持健康，这样规则 R5 能被单独验证而不被别的症状干扰。
PROFILES = ("HEALTHY", "SLOW_APP", "PORT_DEAD", "LOG_STORM", "HIGH_CPU", "DISK_FULL")

GROUPS = ("area", "ops", "core")
ROLES = ("app", "app", "app", "app", "db", "gateway")

# 每秒衰减系数，等效「最近 5 分钟」滑动窗口，用 O(1) 内存换取近似计数
DECAY = math.exp(-1.0 / 300.0)

LOG_TEMPLATES = {
    "INFO": [
        "Order sync finished, {n} records in {n} ms",
        "Cache warm-up completed, {n} keys loaded",
        "Health probe passed, response {n} ms",
        "Scheduled job finished, cost {n} ms",
    ],
    "WARN": [
        "Slow query detected, cost {n} ms, threshold 500 ms",
        "Connection pool usage {n}%, approaching limit",
        "Retry attempt {n} for remote call",
        "GC pause {n} ms, heap pressure rising",
    ],
    "ERROR": [
        "java.sql.SQLException: ORA-01000 maximum open cursors exceeded",
        "java.net.SocketTimeoutException: Read timed out after {n} ms",
        "Failed to acquire connection from pool, timeout {n} ms",
        "Connection reset by peer",
    ],
}
LOG_WRITERS = (
    "c.x.OrderService",
    "c.x.SyncTask",
    "c.x.DbPool",
    "c.x.HealthProbe",
    "org.apache.catalina.core.ContainerBase",
)

# 画像 -> 指标区间
PROFILE_RANGES = {
    "HEALTHY":   {"cpu": (20, 40),  "resp": (20, 80),    "health": "UP",       "code": 200, "listen": True},
    "SLOW_APP":  {"cpu": (55, 75),  "resp": (1200, 3000), "health": "UP",       "code": 200, "listen": True},
    "PORT_DEAD": {"cpu": (6, 15),   "resp": (0, 0),      "health": "DOWN",     "code": 0,   "listen": False},
    "LOG_STORM": {"cpu": (45, 65),  "resp": (100, 300),  "health": "UP",       "code": 200, "listen": True},
    "HIGH_CPU":  {"cpu": (88, 97),  "resp": (200, 600),  "health": "DEGRADED", "code": 200, "listen": True},
    "DISK_FULL": {"cpu": (20, 40),  "resp": (20, 80),    "health": "UP",       "code": 200, "listen": True,
                  "diskPct": 93.5},
}


def now_iso() -> str:
    """带本地时区偏移的 ISO8601 时间戳。"""
    return datetime.now().astimezone().isoformat(timespec="seconds")


def _fill(template: str, rng: random.Random) -> str:
    """把模板里的 {n} 替换为随机数值。"""
    out = template
    while "{n}" in out:
        out = out.replace("{n}", str(rng.randint(1, 990)), 1)
    return out


# ---------------------------------------------------------------- 节点状态


class NodeState:
    """单个虚拟节点的全部可变状态。使用 __slots__ 压低单节点内存开销。"""

    __slots__ = (
        "idx", "node_id", "name", "group", "role", "profile",
        "started_at", "logs", "error_5m", "warn_5m", "total_5m", "lock",
        "version", "stopped", "restart_until",
    )

    def __init__(self, idx: int):
        self.idx = idx
        self.node_id = "NODE_%02d" % idx
        self.name = "app-sim-%02d" % idx
        self.group = GROUPS[idx % len(GROUPS)]
        self.role = ROLES[idx % len(ROLES)]
        self.profile = "HEALTHY"
        self.started_at = time.time()
        # M2 变更动作会改写以下三个字段，用于模拟「重启中 / 已停止 / 版本变更」
        self.version = "1.0.0"
        self.stopped = False
        self.restart_until = 0.0
        self.logs = deque(maxlen=200)
        self.error_5m = 0.0
        self.warn_5m = 0.0
        self.total_5m = 1.0
        self.lock = threading.Lock()

    def status(self) -> str:
        # 停止 / 重启中 优先于画像：变更动作的影响必须真实反映在状态上
        if self._down():
            return "DOWN"
        health = PROFILE_RANGES[self.profile]["health"]
        if health == "DOWN":
            return "DOWN"
        if health == "DEGRADED":
            return "DEGRADED"
        return "UP"

    def _down(self) -> bool:
        return self.stopped or time.time() < self.restart_until

    def summary(self) -> dict:
        with self.lock:
            profile = self.profile
            version = self.version
        return {
            "id": self.node_id,
            "name": self.name,
            "kind": "SIMULATED",
            "groupName": self.group,
            "env": "sim",
            "role": self.role,
            "host": "node-sim",
            "appPort": 8081,
            "version": version,
            "status": self.status(),
            "profile": profile,
        }

    def snapshot(self) -> dict:
        """生成一份与 NodeSnapshot 契约对齐的快照。"""
        with self.lock:
            profile = self.profile
            version = self.version
            err5 = int(round(self.error_5m))
            warn5 = int(round(self.warn_5m))
            total5 = int(round(self.total_5m))
            tail = list(self.logs)[-100:]
            uptime = int(time.time() - self.started_at)

        rng = random.Random("%s:%d" % (self.node_id, int(time.time()) // 2))
        r = PROFILE_RANGES[profile]

        # 重启中 / 已停止：端口不监听、进程消失、健康检查失败
        if self.stopped or time.time() < self.restart_until:
            r = dict(r, health="DOWN", code=0, listen=False, resp=(0, 1))

        cpu = rng.uniform(*r["cpu"])
        mem_used = rng.randint(480, 900)
        resp = rng.randint(*r["resp"])

        processes = []
        if r["listen"]:
            processes.append({
                "pid": 128,
                "name": "java",
                "cpuPct": round(cpu * 0.8, 1),
                "memMb": 256 + rng.randint(0, 120),
                "state": "S",
            })
        if profile == "HIGH_CPU":
            processes.append({
                "pid": 431,
                "name": "stress-ng-cpu",
                "cpuPct": round(cpu * 0.9, 1),
                "memMb": rng.randint(8, 20),
                "state": "R",
            })

        ports = [{"port": 22, "proto": "tcp", "state": "LISTEN", "pid": 96}]
        if r["listen"]:
            ports.append({"port": 8081, "proto": "tcp", "state": "LISTEN", "pid": 128})

        return {
            "nodeId": self.node_id,
            "collectedAt": now_iso(),
            "reachable": True,
            "collectMs": rng.randint(12, 48),
            "os": {"uptimeSec": uptime},
            "cpu": {"usagePct": round(cpu, 1), "load1": round(cpu / 33.0, 2), "cores": 2},
            "mem": {"totalMb": 1755, "usedMb": mem_used, "freeMb": 1755 - mem_used},
            "disk": [{"mount": "/", "totalGb": 39.3,
                      "usedGb": round(39.3 * r.get("diskPct", 19.8) / 100.0, 1),
                      "usedPct": r.get("diskPct", 19.8)}],
            "processes": processes,
            "ports": ports,
            "app": {
                "tomcatState": "RUNNING" if r["listen"] else "DEAD",
                "healthStatus": r["health"],
                "httpCode": r["code"],
                "respMs": resp,
                "jvmHeapUsedMb": 0 if not r["listen"] else 180 + rng.randint(0, 90),
                "version": version,
            },
            "logTail": tail,
            "logStats": {
                "errorCount5m": err5,
                "warnCount5m": warn5,
                "totalLines5m": total5,
            },
        }


NODES = {}
for _i in range(SIM_START_INDEX, SIM_START_INDEX + SIM_NODE_COUNT):
    NODES["NODE_%02d" % _i] = NodeState(_i)


# ---------------------------------------------------------------- 日志与计数


def _append(node: NodeState, level: str, message: str) -> None:
    entry = {
        "ts": now_iso(),
        "level": level,
        "thread": "http-nio-8081-exec-%d" % random.randint(1, 20),
        "logger": random.choice(LOG_WRITERS),
        "message": message,
    }
    with node.lock:
        node.logs.append(entry)
        node.total_5m += 1.0
        if level == "ERROR":
            node.error_5m += 1.0
        elif level == "WARN":
            node.warn_5m += 1.0


def _generate_logs(node: NodeState, rng: random.Random) -> None:
    """按画像概率生成日志。LOG_STORM 每秒 14-22 条 ERROR，5 分钟窗口累计 2000+。"""
    profile = node.profile

    if profile == "LOG_STORM":
        for _ in range(rng.randint(14, 22)):
            _append(node, "ERROR", _fill(rng.choice(LOG_TEMPLATES["ERROR"]), rng))
        return

    if profile == "PORT_DEAD":
        if rng.random() < 0.35:
            _append(node, "ERROR", "java.net.ConnectException: Connection refused")
        if rng.random() < 0.10:
            _append(node, "ERROR", _fill(LOG_TEMPLATES["ERROR"][1], rng))
        return

    if profile == "SLOW_APP":
        if rng.random() < 0.80:
            _append(node, "WARN", _fill(rng.choice(LOG_TEMPLATES["WARN"]), rng))
        if rng.random() < 0.12:
            _append(node, "ERROR", _fill(LOG_TEMPLATES["ERROR"][2], rng))
        return

    if profile == "HIGH_CPU":
        if rng.random() < 0.30:
            _append(node, "WARN", _fill(rng.choice(LOG_TEMPLATES["WARN"]), rng))
        return

    if profile == "DISK_FULL":
        if rng.random() < 0.40:
            _append(node, "WARN", "Disk space low on /: {n}% used, log cleanup recommended"
                    .format(n=rng.randint(90, 97)))
        return

    if rng.random() < 0.30:
        _append(node, "INFO", _fill(rng.choice(LOG_TEMPLATES["INFO"]), rng))
    if rng.random() < 0.05:
        _append(node, "WARN", _fill(rng.choice(LOG_TEMPLATES["WARN"]), rng))
    if rng.random() < 0.01:
        _append(node, "ERROR", _fill(rng.choice(LOG_TEMPLATES["ERROR"]), rng))


def ticker() -> None:
    """每秒推进所有节点：计数衰减 + 生成日志。"""
    rng = random.Random(20261210)
    while True:
        for node in NODES.values():
            with node.lock:
                node.error_5m *= DECAY
                node.warn_5m *= DECAY
                node.total_5m = node.total_5m * DECAY + 0.5
            _generate_logs(node, rng)
        time.sleep(1.0)


# ---------------------------------------------------------------- HTTP 服务


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "FleetPilotNodeSim/0.1.0"

    def log_message(self, fmt, *args):  # 关闭逐请求日志，避免刷屏与内存抖动
        return

    def _send(self, code: int, payload: dict) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        self._dispatch("GET")

    def do_POST(self):
        self._dispatch("POST")

    def _dispatch(self, method: str):
        parsed = urlparse(self.path)
        parts = [p for p in parsed.path.split("/") if p]
        query = parse_qs(parsed.query)

        try:
            if parts == ["health"]:
                return self._send(200, {"status": "UP", "nodes": len(NODES), "port": SIM_PORT})

            if parts == ["nodes"]:
                items = [n.summary() for n in NODES.values()]
                return self._send(200, {"count": len(items), "items": items})

            if len(parts) == 3 and parts[0] == "node":
                node = NODES.get(parts[1])
                if node is None:
                    return self._send(404, {"error": "node not found", "id": parts[1]})

                if parts[2] == "metrics":
                    return self._send(200, node.snapshot())

                if parts[2] == "logs":
                    lines = int(query.get("lines", ["50"])[0])
                    lines = max(1, min(lines, 200))
                    with node.lock:
                        tail = list(node.logs)[-lines:]
                    return self._send(200, {"nodeId": node.node_id, "lines": len(tail), "items": tail})

                if parts[2] == "profile":
                    if method == "GET":
                        with node.lock:
                            return self._send(200, {"nodeId": node.node_id, "profile": node.profile})
                    if method == "POST":
                        body = self._read_json()
                        profile = (body or {}).get("profile")
                        if profile not in PROFILES:
                            return self._send(400, {"error": "invalid profile", "allowed": list(PROFILES)})
                        with node.lock:
                            node.profile = profile
                            node.logs.clear()
                            node.error_5m = 0.0
                            node.warn_5m = 0.0
                        return self._send(200, {"nodeId": node.node_id, "profile": profile})

                if parts[2] == "version":
                    if method == "GET":
                        with node.lock:
                            return self._send(200, {"nodeId": node.node_id, "version": node.version})
                    if method == "POST":
                        body = self._read_json() or {}
                        version = str(body.get("version") or "").strip()
                        if not version or len(version) > 32:
                            return self._send(400, {"error": "invalid version"})
                        with node.lock:
                            node.version = version
                        return self._send(200, {"nodeId": node.node_id, "version": version})

                if parts[2] == "restart" and method == "POST":
                    body = self._read_json() or {}
                    try:
                        seconds = float(body.get("downtimeSec") or 2)
                    except (TypeError, ValueError):
                        seconds = 2.0
                    seconds = max(0.5, min(seconds, 30.0))
                    with node.lock:
                        node.stopped = False
                        node.restart_until = time.time() + seconds
                        node.logs.clear()
                        node.error_5m = 0.0
                        node.warn_5m = 0.0
                    return self._send(200, {"nodeId": node.node_id, "restartingForSec": seconds})

                if parts[2] == "stop" and method == "POST":
                    with node.lock:
                        node.stopped = True
                    return self._send(200, {"nodeId": node.node_id, "stopped": True})

                return self._send(404, {"error": "unknown sub-resource", "path": parts[2]})

            if parts == ["profiles"] and method == "POST":
                body = self._read_json() or {}
                profile = body.get("profile")
                if profile not in PROFILES:
                    return self._send(400, {"error": "invalid profile", "allowed": list(PROFILES)})
                if body.get("all"):
                    targets = list(NODES.values())
                else:
                    ids = body.get("ids") or []
                    targets = [NODES[i] for i in ids if i in NODES]
                for node in targets:
                    with node.lock:
                        node.profile = profile
                        node.logs.clear()
                        node.error_5m = 0.0
                        node.warn_5m = 0.0
                return self._send(200, {"updated": len(targets), "profile": profile})

            return self._send(404, {"error": "not found", "path": parsed.path})

        except Exception as exc:  # 兜底：模拟器任何异常都不能让进程退出
            return self._send(500, {"error": type(exc).__name__, "message": str(exc)})

    def _read_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return None
        raw = self.rfile.read(length)
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return None


def main() -> None:
    threading.Thread(target=ticker, daemon=True, name="node-ticker").start()
    server = ThreadingHTTPServer(("0.0.0.0", SIM_PORT), Handler)
    server.daemon_threads = True
    print("[node-sim] %d nodes on port %d (index %d..%d)"
          % (len(NODES), SIM_PORT, SIM_START_INDEX, SIM_START_INDEX + SIM_NODE_COUNT - 1),
          flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
