#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
FleetPilot M1 冒烟检查

作用：不依赖控制面，直接验证仿真集群里 50 个节点是否都活着的两条通道。
  容器节点  -> GET http://127.0.0.1:8081 ~ 8086/actuator/health   （真实应用端点）
  模拟节点  -> GET http://127.0.0.1:18080/nodes                  （模拟器 Agent）

用法：
  python3 scripts/smoke.py
  FLEET_SIM_NODES=44 python3 scripts/smoke.py
  FLEET_HOST=<主机地址> python3 scripts/smoke.py     # 从别的机器检查

退出码：0 全部正常 / 1 存在不可达节点
"""

import json
import os
import sys
import urllib.error
import urllib.request

SIM_BASE = os.environ.get("FLEET_SIM_BASE", "http://127.0.0.1:18080").rstrip("/")
CONTAINER_NODES = int(os.environ.get("FLEET_CONTAINER_NODES", "6"))
SIM_NODES = int(os.environ.get("FLEET_SIM_NODES", "44"))
TIMEOUT = float(os.environ.get("FLEET_SMOKE_TIMEOUT", "5"))

# 必须用 127.0.0.1 而不是 localhost：
# localhost 在 Python 里可能优先解析到 IPv6 ::1，
# 而 docker compose 的端口发布通常只有 IPv4(0.0.0.0)，导致「连接被拒」的假故障。
CONTAINER_HOST = os.environ.get("FLEET_HOST", "127.0.0.1")

# 终端不是 UTF-8 时（SSH 默认 locale 常见）自动改用英文，避免输出乱码
_ENCODING = (sys.stdout.encoding or "").lower()
_ASCII_MODE = _ENCODING not in ("utf-8", "utf8", "cp65001")


def t(zh: str, en: str) -> str:
    return en if _ASCII_MODE else zh


MARK = {"UP": "ok", "DEGRADED": "~~", "DOWN": "!!", "LOST": "--"}


def _get(url: str):
    request = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
        return json.loads(response.read().decode("utf-8"))


def _container_row(index: int):
    node_id = "NODE_%02d" % index
    port = 8080 + index
    url = "http://%s:%d/actuator/health" % (CONTAINER_HOST, port)
    base = {"id": node_id, "kind": "CONTAINER", "port": port}
    try:
        payload = _get(url)
        status = str(payload.get("status", "UNKNOWN")).upper()
        if status not in MARK:
            status = "UP"
        return dict(base, status=status, reason="-")
    except urllib.error.HTTPError as exc:
        # 应用活着但自报不健康（PORT_DEAD 画像返回 503）：这是「故障」，不是「不可达」
        status = "DOWN" if exc.code == 503 else "DEGRADED"
        return dict(base, status=status, reason="health HTTP %d" % exc.code)
    except urllib.error.URLError as exc:
        return dict(base, status="LOST", reason="connect failed: %s" % exc.reason)
    except Exception as exc:  # noqa: BLE001
        return dict(base, status="LOST", reason=type(exc).__name__)


def _sim_rows():
    try:
        payload = _get(SIM_BASE + "/nodes")
    except Exception as exc:  # noqa: BLE001
        print(t("[warn] 模拟器不可达：%s", "[warn] simulator unreachable: %s") % exc)
        return [{"id": "NODE_%02d" % i, "kind": "SIMULATED", "status": "LOST",
                 "profile": "-", "port": 18080, "reason": "simulator down"}
                for i in range(CONTAINER_NODES + 1, CONTAINER_NODES + SIM_NODES + 1)]
    rows = []
    for item in payload.get("items", []):
        rows.append({
            "id": item["id"],
            "kind": "SIMULATED",
            "status": item.get("status", "UNKNOWN"),
            "profile": item.get("profile", "-"),
            "port": 18080,
            "reason": "-",
        })
    return rows


def _matrix(rows):
    print("")
    print(t("节点状态矩阵（ok=正常  ~~=降级  !!=故障  --=不可达）",
            "Node matrix (ok=up  ~~=degraded  !!=fault  --=unreachable)"))
    print("-" * 72)
    line = []
    for i, row in enumerate(rows, 1):
        line.append("%s %s" % (row["id"], MARK.get(row["status"], "??")))
        if i % 5 == 0:
            print("  ".join(line))
            line = []
    if line:
        print("  ".join(line))
    print("-" * 72)


def main() -> int:
    rows = [_container_row(i) for i in range(1, CONTAINER_NODES + 1)]
    rows.extend(_sim_rows())

    _matrix(rows)

    total = len(rows)
    counts = {}
    for row in rows:
        counts[row["status"]] = counts.get(row["status"], 0) + 1

    print(t("总数 %d | 正常 %d | 降级 %d | 故障 %d | 不可达 %d",
            "total %d | up %d | degraded %d | down %d | unreachable %d")
          % (total, counts.get("UP", 0), counts.get("DEGRADED", 0),
             counts.get("DOWN", 0), counts.get("LOST", 0)))

    abnormal = [row for row in rows if row["status"] != "UP"]
    if abnormal:
        print("")
        print(t("异常节点明细：", "Abnormal nodes:"))
        for row in abnormal:
            print("  %-9s %-10s %-9s %s:%-6s %s"
                  % (row["id"], row["kind"], row["status"],
                     CONTAINER_HOST, row["port"], row.get("reason", "-")))

    failed = [row for row in rows if row["status"] == "LOST"]
    if failed:
        print("")
        print(t("不可达节点：%s", "Unreachable: %s") % ", ".join(r["id"] for r in failed))
        print(t("排查建议：docker compose ps / docker compose logs --tail=50 node-sim",
                "Check: docker compose ps / docker compose logs --tail=50 node-sim"))
        return 1

    print("")
    print(t("冒烟通过：%d 个节点全部可探测。", "SMOKE PASSED: %d nodes reachable.") % total)
    return 0


if __name__ == "__main__":
    sys.exit(main())
