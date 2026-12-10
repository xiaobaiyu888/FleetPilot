#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
M3 诊断评测脚本

为什么必须有它：
  没有评测集就接大模型，你无法证明模型比规则好，也无法发现某次 prompt 改动
  让准确率掉了 15%。凭感觉调 prompt 是不可维护的。

设计要点：
  1. 场景全部通过公开接口构造（模拟器画像 / M2 动作），不依赖内部状态
  2. 判定按 **根因枚举** 比对，不做文本相似度 —— 文本相似度可以靠套话刷分
  3. 结果落盘到 build/eval-<时间戳>.json，便于对比不同版本的改动效果
  4. 10 个场景与 M3 PRD 第 6 节一一对应；S6 额外断言事实链里确有 RECENT_CHANGE，
     避免"碰巧应用挂了"被当成"识别出变更引入的故障"

用法：
  python3 scripts/eval_diagnosis.py
  FLEET_BASE=http://127.0.0.1:8080 FLEET_SIM=http://127.0.0.1:18080 python3 scripts/eval_diagnosis.py
  python3 scripts/eval_diagnosis.py --only S1,S2      # 只跑指定场景

退出码：0 全部通过 / 1 存在未命中
"""

import argparse
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime

BASE = os.environ.get("FLEET_BASE", "http://127.0.0.1:8080").rstrip("/")
SIM = os.environ.get("FLEET_SIM", "http://127.0.0.1:18080").rstrip("/")
API = BASE + "/api/v1"

# 控制面开启认证后（M4），脚本用 Basic 认证访问 API。
# 带 Basic 头的请求后端会跳过 CSRF 校验 —— 浏览器不会自动附带 Basic，不存在 CSRF 面。
FLEET_USER = os.environ.get("FLEET_USER", "")
FLEET_PASS = os.environ.get("FLEET_PASS", "")


def _headers():
    headers = {"Content-Type": "application/json"}
    if FLEET_USER:
        encoded = base64.b64encode(
            ("%s:%s" % (FLEET_USER, FLEET_PASS)).encode("utf-8")).decode("ascii")
        headers["Authorization"] = "Basic " + encoded
    return headers

_ENC = (sys.stdout.encoding or "").lower()
_ASCII = _ENC not in ("utf-8", "utf8", "cp65001")


def t(zh, en):
    return en if _ASCII else zh


def http(method, url, payload=None, timeout=40):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers=_headers())
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def api(method, path, payload=None):
    return http(method, API + path, payload)


def sim(method, path, payload=None):
    return http(method, SIM + path, payload)


# ---------------------------------------------------------------- 场景构造

def reset_node(node_id):
    """把节点恢复到基线：HEALTHY 画像 + 1.0.0 版本 + 应用在跑。"""
    try:
        sim("POST", "/node/%s/profile" % node_id, {"profile": "HEALTHY"})
        sim("POST", "/node/%s/version" % node_id, {"version": "1.0.0"})
        sim("POST", "/node/%s/restart" % node_id, {"downtimeSec": 1})
    except urllib.error.URLError:
        pass
    time.sleep(1.5)


def collect(node_id):
    api("POST", "/collect", {"nodeIds": [node_id], "timeoutMs": 5000})


def run_change_task(node_id, version):
    """通过 M2 真实执行一次版本变更，制造「最近变更」事实。"""
    task = api("POST", "/tasks", {
        "name": "评测用变更",
        "action": "VERSION_SET",
        "params": {"version": version},
        "targetSelector": "id=" + node_id,
        "concurrency": 1,
        "createdBy": "eval"
    })["data"]["id"]
    api("POST", "/tasks/%s/plan" % task)
    api("POST", "/tasks/%s/approve" % task, {"approvedBy": "eval"})
    api("POST", "/tasks/%s/execute" % task, {"actor": "eval"})
    for _ in range(30):
        time.sleep(1)
        detail = api("GET", "/tasks/%s" % task)["data"]
        if detail["task"]["status"] in ("FINISHED", "ABORTED", "REJECTED"):
            return
    return


def setup_profile(node_id, profile):
    sim("POST", "/node/%s/profile" % node_id, {"profile": profile})


def setup_stop(node_id):
    sim("POST", "/node/%s/stop" % node_id, {})


def setup_drift(node_id):
    sim("POST", "/node/%s/version" % node_id, {"version": "9.9.9"})
    sim("POST", "/node/%s/restart" % node_id, {"downtimeSec": 1})
    time.sleep(2)


def setup_change_then_break(node_id):
    run_change_task(node_id, "2.0.0")
    setup_profile(node_id, "PORT_DEAD")


def setup_restart_loop(node_id):
    """
    制造 3 轮 UP→DOWN 交替快照，最后停在 UP。

    R8 判据看的是「快照历史里的状态跳变次数」，不是当前状态，
    所以必须交替采集，不能只 kill 一次了事。
    每次采集之间至少隔 1 秒：快照时间戳精确到秒，同秒写入会让
    SQL 倒序排序不稳定，交替序列被打乱后评测会随机失败。
    """
    for _ in range(3):
        collect(node_id)                       # UP 快照
        time.sleep(1.1)
        sim("POST", "/node/%s/restart" % node_id, {"downtimeSec": 1})
        time.sleep(0.3)
        collect(node_id)                       # DOWN 快照
        time.sleep(1.5)                        # 等自恢复 + 拉开时间戳
    collect(node_id)                           # 最后一次 UP，避免 R1 盖过 R8
    time.sleep(1.1)


def wait_errors(node_id, threshold=550, timeout=120):
    """
    等到错误计数真的越过阈值再判。

    为什么不用固定 sleep：模拟器的 error_5m 是累积型窗口，约 20 条/秒增长，
    固定等待 25 秒会正好卡在 500 阈值边缘 —— 评测结果会随机时好时坏。
    评测脚本本身必须可复现，所以这里做自适应等待而不是猜秒数。
    """
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            metrics = http("GET", "%s/node/%s/metrics" % (SIM, node_id))
            if metrics["logStats"]["errorCount5m"] >= threshold:
                return True
        except Exception:  # noqa: BLE001
            pass
        time.sleep(3)
    return False


SCENARIOS = [
    # id, 名称, 节点, 构造方式, 期望根因, 期望动作（None 表示不该有动作）, 生效等待秒数
    #
    # 顺序与 docs/M3-AI诊断-PRD-v0.1.md 第 6 节的 10 个场景一一对应。
    # 每个场景用独立节点，避免前一个场景的快照历史污染后一个场景的判据
    # （R6 看最近变更、R8 看状态跳变，都会读历史）。
    #
    # settle 是必须的：模拟器的指标是「累积型滑动窗口」，
    # 刚切完画像时计数器接近 0，立刻采集会得到"很正常"的假数据。
    # 这不是规则的缺陷，是评测脚本的时序问题 —— 顺手记在这里，免得下次又踩。
    {"id": "S1", "name": "端口失联", "node": "NODE_20",
     "setup": lambda n: setup_profile(n, "PORT_DEAD"),
     "expectCause": "APP_DOWN", "expectAction": "APP_RESTART", "settle": 2},
    {"id": "S2", "name": "异常刷屏", "node": "NODE_21",
     "setup": lambda n: setup_profile(n, "LOG_STORM"),
     "ready": wait_errors,
     "expectCause": "LOG_STORM", "expectAction": None, "settle": 2},
    {"id": "S3", "name": "应用变慢", "node": "NODE_22",
     "setup": lambda n: setup_profile(n, "SLOW_APP"),
     "expectCause": "SLOW_APP", "expectAction": None, "settle": 2},
    {"id": "S4", "name": "CPU 饱和", "node": "NODE_23",
     "setup": lambda n: setup_profile(n, "HIGH_CPU"),
     "expectCause": "HIGH_CPU", "expectAction": None, "settle": 2},
    {"id": "S5", "name": "人为停止应用", "node": "NODE_24",
     "setup": setup_stop,
     "expectCause": "APP_DOWN", "expectAction": "APP_RESTART", "settle": 2},
    {"id": "S6", "name": "变更后故障", "node": "NODE_25",
     "setup": setup_change_then_break,
     "expectCause": "APP_DOWN", "expectAction": "APP_RESTART",
     "requireFactKinds": ["RECENT_CHANGE"], "settle": 2},
    {"id": "S7", "name": "版本漂移", "node": "NODE_26",
     "setup": setup_drift,
     "expectCause": "VERSION_DRIFT", "expectAction": None, "settle": 2},
    {"id": "S8", "name": "磁盘将满", "node": "NODE_27",
     "setup": lambda n: setup_profile(n, "DISK_FULL"),
     "expectCause": "DISK_FULL", "expectAction": None, "settle": 2},
    {"id": "S9", "name": "重启循环", "node": "NODE_28",
     "setup": setup_restart_loop,
     "expectCause": "RESTART_LOOP", "expectAction": None, "settle": 1},
    {"id": "S10", "name": "全部正常", "node": "NODE_29",
     "setup": lambda n: setup_profile(n, "HEALTHY"),
     "expectCause": "NONE", "expectAction": None, "settle": 1},
]


def evaluate(only=None):
    rows = []
    for scenario in SCENARIOS:
        sid = scenario["id"]
        if only and sid not in only:
            continue
        name, node = scenario["name"], scenario["node"]
        expected_cause, expected_action = scenario["expectCause"], scenario["expectAction"]
        # 除根因/动作之外，还可以断言「报告里必须出现某类事实」。
        # S6 用它验证「变更后故障」确实追溯到了变更记录，而不是碰巧应用挂了。
        required_facts = scenario.get("requireFactKinds") or []
        reset_node(node)
        scenario["setup"](node)
        time.sleep(scenario.get("settle", 1))
        ready = scenario.get("ready")
        if ready and not ready(node):
            print(t("[warn] %s 场景未在超时内达到预期指标，结果仅供参考",
                    "[warn] %s did not reach expected metric in time") % sid)
        collect(node)

        started = time.time()
        try:
            report = api("POST", "/diagnose", {"nodeId": node})["data"]
            elapsed_ms = int((time.time() - started) * 1000)
            cause = report["conclusion"]["rootCause"]
            actions = report.get("nextActions") or []
            action = actions[0].get("action") if actions else None
            grounded = report["conclusion"]["grounded"]
            degraded = report["degraded"]
            compression = report.get("logReduction")
            kinds = {f.get("kind") for f in (report.get("facts") or [])}
            evidence_hit = all(k in kinds for k in required_facts)
        except Exception as exc:  # noqa: BLE001
            rows.append({"id": sid, "name": name, "node": node,
                         "expectedCause": expected_cause,
                         "actualCause": "ERROR:" + type(exc).__name__,
                         "causeHit": False, "expectedAction": expected_action,
                         "actualAction": None, "actionHit": False,
                         "evidenceHit": False, "requiredFacts": required_facts,
                         "grounded": False, "degraded": True,
                         "elapsedMs": int((time.time() - started) * 1000),
                         "compression": None})
            reset_node(node)
            continue

        cause_hit = cause == expected_cause
        action_hit = (action or None) == (expected_action or None)
        rows.append({
            "id": sid, "name": name, "node": node,
            "expectedCause": expected_cause, "actualCause": cause,
            "causeHit": cause_hit,
            "expectedAction": expected_action, "actualAction": action,
            "actionHit": action_hit,
            "evidenceHit": evidence_hit, "requiredFacts": required_facts,
            "grounded": grounded, "degraded": degraded,
            "elapsedMs": elapsed_ms, "compression": compression,
        })
        reset_node(node)
    return rows


def print_table(rows):
    header = "%-4s %-14s %-9s %-14s %-14s %-6s %-6s %-6s %-8s %s" % (
        "id", "scenario", "node", "expect", "actual", "cause", "action", "evid",
        "elapsed", "compression")
    print(header)
    print("-" * len(header))
    for r in rows:
        evid = "-" if not r["requiredFacts"] else ("OK" if r["evidenceHit"] else "MISS")
        print("%-4s %-14s %-9s %-14s %-14s %-6s %-6s %-6s %-8s %s" % (
            r["id"], r["name"], r["node"], r["expectedCause"], r["actualCause"],
            "HIT" if r["causeHit"] else "MISS",
            "HIT" if r["actionHit"] else "MISS",
            evid, "%dms" % r["elapsedMs"],
            r["compression"] or "-"))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--only", default=None, help="只跑指定场景，逗号分隔，如 S1,S2")
    args = parser.parse_args()
    only = set(args.only.split(",")) if args.only else None

    print(t("M3 诊断评测", "M3 diagnosis evaluation"))
    print("  control-plane : %s" % BASE)
    print("  simulator     : %s" % SIM)
    print("")

    try:
        api("GET", "/health")
    except Exception as exc:  # noqa: BLE001
        print(t("控制面不可达：%s", "control-plane unreachable: %s") % exc)
        return 1

    rows = evaluate(only)
    if not rows:
        print(t("没有可执行的场景", "no scenarios selected"))
        return 1

    print_table(rows)

    total = len(rows)
    cause_hits = sum(1 for r in rows if r["causeHit"])
    action_hits = sum(1 for r in rows if r["actionHit"])
    grounded = sum(1 for r in rows if r["grounded"])
    asserted = [r for r in rows if r["requiredFacts"]]
    evidence_hits = sum(1 for r in asserted if r["evidenceHit"])
    avg_ms = int(sum(r["elapsedMs"] for r in rows) / total)

    print("")
    print(t("根因命中 %d/%d (%.0f%%) | 动作命中 %d/%d (%.0f%%) | 证据可追溯 %d/%d | 事实断言 %d/%d | 平均耗时 %dms",
            "cause %d/%d (%.0f%%) | action %d/%d (%.0f%%) | grounded %d/%d | evidence %d/%d | avg %dms")
          % (cause_hits, total, 100.0 * cause_hits / total,
             action_hits, total, 100.0 * action_hits / total,
             grounded, total, evidence_hits, len(asserted), avg_ms))

    os.makedirs("build", exist_ok=True)
    out = "build/eval-%s.json" % datetime.now().strftime("%Y%m%d%H%M%S")
    with open(out, "w", encoding="utf-8") as fh:
        json.dump({"generatedAt": datetime.now().isoformat(), "rows": rows}, fh,
                  ensure_ascii=False, indent=2)
    print(t("结果已保存：%s", "saved: %s") % out)

    misses = [r for r in rows
              if not r["causeHit"] or not r["actionHit"] or not r["evidenceHit"]]
    return 0 if not misses else 1


if __name__ == "__main__":
    sys.exit(main())
