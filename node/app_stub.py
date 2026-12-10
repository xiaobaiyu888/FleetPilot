#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
FleetPilot 容器节点内的应用桩（app stub）

作用：让「真容器」节点拥有一个真实的应用健康端点和真实不断增长的日志文件，
从而让控制面的 SshCollector 能采集到真实数据（而不是全是伪造的）。

对外：
  GET  /actuator/health    {"status":"UP"|"DOWN"|"DEGRADED"}
  GET  /metrics            本桩自身指标（非业务指标，仅调试用）
  GET  /profile            当前画像
  POST /profile            {"profile":"LOG_STORM"}

注意：本文件只用于仿真环境（SIM-ONLY），不得部署到任何真实业务服务器。
"""

import json
import os
import random
import threading
import time
from collections import deque
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PROFILE = os.environ.get("SIM_PROFILE", "HEALTHY")
PORT = int(os.environ.get("SIM_APP_PORT", "8081"))
LOG_PATH = os.environ.get("SIM_LOG_PATH", "/var/log/tomcat/catalina.out")
NODE_NAME = os.environ.get("SIM_NODE_NAME", "app-node")

# 运行时配置：M2 的 VERSION_SET 动作会改写这个文件再重启应用。
# 每次都从文件读（而不是只在启动时读一次），这样动作生效后无需额外机制即可观测到。
RUNTIME_FILE = os.environ.get("SIM_RUNTIME_FILE", "/app/runtime.properties")
DEFAULT_VERSION = "1.0.0"

PROFILES = ("HEALTHY", "SLOW_APP", "PORT_DEAD", "LOG_STORM", "HIGH_CPU")

HEALTH_BY_PROFILE = {
    "HEALTHY": "UP",
    "SLOW_APP": "UP",
    "PORT_DEAD": "DOWN",
    "LOG_STORM": "UP",
    "HIGH_CPU": "DEGRADED",
}

STATE = {"profile": PROFILE if PROFILE in PROFILES else "HEALTHY"}
RECENT = deque(maxlen=200)
LOCK = threading.Lock()


def _now():
    return datetime.now().astimezone().isoformat(timespec="seconds")


def read_version() -> str:
    """从 runtime.properties 读取当前版本；文件缺失或格式不对时返回默认值。"""
    try:
        with open(RUNTIME_FILE, encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if line.startswith("version="):
                    value = line.split("=", 1)[1].strip()
                    return value or DEFAULT_VERSION
    except OSError:
        pass
    return DEFAULT_VERSION


# 刻意在进程启动时读一次并缓存：真实的 Java 应用也是这样（配置在启动时加载）。
# 这样「写入配置 → 必须重启才生效」才是真的，执行器的验证步骤才有意义。
VERSION = read_version()


def _write_log(level, message):
    line = "%s %-5s [%s] %s\n" % (_now(), level, NODE_NAME, message)
    try:
        os.makedirs(os.path.dirname(LOG_PATH), exist_ok=True)
        with open(LOG_PATH, "a", encoding="utf-8") as fh:
            fh.write(line)
    except Exception:
        pass
    with LOCK:
        RECENT.append({"ts": _now(), "level": level, "message": message})


def log_producer():
    """按画像持续产出日志，保证日志文件是真实增长的文件。"""
    rng = random.Random()
    while True:
        profile = STATE["profile"]
        if profile == "LOG_STORM":
            for _ in range(12):
                _write_log("ERROR", "java.sql.SQLException: ORA-01000 maximum open cursors exceeded")
        elif profile == "PORT_DEAD":
            _write_log("ERROR", "java.net.ConnectException: Connection refused")
        elif profile in ("SLOW_APP", "HIGH_CPU"):
            _write_log("WARN", "Slow query detected, cost %d ms" % rng.randint(600, 2400))
        else:
            if rng.random() < 0.6:
                _write_log("INFO", "Health probe passed, response %d ms" % rng.randint(8, 60))
            if rng.random() < 0.08:
                _write_log("WARN", "Connection pool usage %d%%" % rng.randint(60, 88))
        time.sleep(2.0)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        return

    def _send(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = self.path.split("?")[0]
        profile = STATE["profile"]

        if path == "/actuator/health":
            # SLOW_APP 必须真的慢：否则「健康检查超时/慢响应」这类诊断场景就是假的
            if profile == "SLOW_APP":
                time.sleep(1.2)
            elif profile == "HIGH_CPU":
                time.sleep(0.3)
            status = HEALTH_BY_PROFILE.get(profile, "UP")
            return self._send(200 if status != "DOWN" else 503, {
                "status": status,
                "node": NODE_NAME,
                "version": VERSION,
            })

        if path == "/version":
            return self._send(200, {"node": NODE_NAME, "version": VERSION})

        if path == "/metrics":
            with LOCK:
                recent = list(RECENT)[-20:]
            return self._send(200, {
                "node": NODE_NAME,
                "profile": profile,
                "pid": os.getpid(),
                "recentLogs": recent,
            })

        if path == "/profile":
            return self._send(200, {"profile": profile})

        return self._send(404, {"error": "not found", "path": path})

    def do_POST(self):
        path = self.path.split("?")[0]
        if path != "/profile":
            return self._send(404, {"error": "not found", "path": path})
        length = int(self.headers.get("Content-Length") or 0)
        body = {}
        if length > 0:
            try:
                body = json.loads(self.rfile.read(length).decode("utf-8"))
            except Exception:
                return self._send(400, {"error": "invalid json"})
        profile = body.get("profile")
        if profile not in PROFILES:
            return self._send(400, {"error": "invalid profile", "allowed": list(PROFILES)})
        STATE["profile"] = profile
        _write_log("INFO", "profile switched to %s" % profile)
        return self._send(200, {"profile": profile})


def main():
    threading.Thread(target=log_producer, daemon=True, name="log-producer").start()
    _write_log("INFO", "app stub starting on port %d, profile=%s" % (PORT, STATE["profile"]))
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    server.daemon_threads = True
    server.serve_forever()


if __name__ == "__main__":
    main()
