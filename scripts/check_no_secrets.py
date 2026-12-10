#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
仓库合规自检：确保没有任何真实主机地址、凭据、内部标识进入代码库。

设计原则（重要）：
    本脚本**不硬编码任何真实 IP / 域名 / 公司标识**。
    因为把这些写进仓库本身，就是一次泄露。
    需要的黑名单放在 scripts/.forbidden.local（已 gitignore），只在本机存在。

检查项：
    1. IPv4 地址：只允许回环、仿真网段、RFC 5737 文档专用网段
    2. 端口号：只允许仿真端口清单内的取值
    3. 私钥 / 密码 / token 字面量
    4. 可选的本地黑名单词表

脱敏单测必须造假样本（否则测不出脱敏是否生效），这类文件用文件头标记
`SIM-SAMPLE-FILE` 显式声明：脚本跳过凭据 / 私钥字面量检查，
但 **IP 与本地黑名单仍然严格检查** —— 真实地址不会因为加了标记就被放行。

`.env` / `.env.*` 不扫描（`.env.example` 除外）：它们本来就是放密钥的地方，
扫描只会把 key 打印到输出里，等于制造一次新的泄露。

用法：
    python scripts/check_no_secrets.py
    python scripts/check_no_secrets.py --root . --verbose

退出码：0 通过 / 1 发现可疑内容
"""

import argparse
import os
import re
import sys

# ---------------------------------------------------------------- 允许清单

ALLOWED_IPS = {
    "127.0.0.1",
    "0.0.0.0",
    "172.28.0.0",   # docker-compose 自定义子网
}

IP_PREFIX_ALLOWED = (
    "172.28.",      # 仿真网络段
    "127.",         # 回环
    # RFC 5737 文档专用网段：按标准绝不会分配给任何真实主机，
    # 供脱敏单测构造「看起来像真实环境」的样本，彻底脱离用户网络。
    "192.0.2.",
    "198.51.100.",
    "203.0.113.",
)

ALLOWED_PORTS = {
    22, 80, 443,
    8080, 8081, 8082, 8083, 8084, 8085, 8086,   # 控制面 + 容器应用
    18080,                                       # node-sim
    22001, 22002, 22003, 22004, 22005, 22006,   # 容器 SSH 发布端口
}

# 仿真环境专用的默认值，已在 README 标注 SIM-ONLY
ALLOWED_SECRET_LITERALS = {
    "fleet-sim",
}

SKIP_DIRS = {".git", "target", "__pycache__", "node_modules", ".idea", "data", ".venv"}
SKIP_EXT = {".jar", ".gz", ".zip", ".png", ".jpg", ".ico", ".db", ".class"}

IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")

# 端口只在「有端口语义」的上下文里才算，避免把 3000ms 超时、4096 缓冲区误判成端口
PORT_PATTERNS = (
    re.compile(r"(?i)\b(?:sshPort|appPort|port|ssh-port|app-port|server\.port|SIM_PORT|SIM_APP_PORT)\s*[:=]\s*\"?(\d{2,5})"),
    re.compile(r"(?:localhost|127\.0\.0\.1)[:](\d{2,5})"),
    re.compile(r"[\"'](\d{2,5}):(\d{2,5})[\"']"),
)

PRIVATE_KEY_RE = re.compile(r"BEGIN (?:RSA |OPENSSH |EC |DSA )?PRIVATE KEY")
# 三条约束都是为了压掉代码里的误报，同时不放过真实凭据：
#   1. 前置 \b：否则 JS 的 csrfToken = ... 会被当成 "Token = ..."
#   2. 排除 XSRF-TOKEN：cookie 名不是凭据
#   3. 值只接受凭据字符（字母数字与常见符号），避免把 `));` 这类代码当值
SECRET_RE = re.compile(
    r"(?i)(?<!XSRF-)\b(password|passwd|secret|token|api[_-]?key)\s*[:=]\s*[\"']?"
    r"([A-Za-z0-9_$/{!@#%^&*.\-]+)")
SIM_SAMPLE_FILE_RE = re.compile(r"\bSIM-SAMPLE-FILE\b")
VERSION_LINE_RE = re.compile(r"(?i)version|artifactId|groupId|<parent>|pom\.xml|maven|junit|alpine|image:")


def iter_files(root):
    for base, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for name in files:
            # .env 是本地运行配置（已 gitignore），里面本来就有密钥。
            # 扫描它只会把 key 打印到自检输出里，反而制造一次泄露 —— 必须跳过。
            # .env.example 是模板（值为空），保留扫描，防止有人把真 key 填进模板。
            if name == ".env" or (name.startswith(".env.") and name != ".env.example"):
                continue
            if os.path.splitext(name)[1].lower() in SKIP_EXT:
                continue
            path = os.path.join(base, name)
            if os.path.abspath(path) == os.path.abspath(__file__):
                continue
            yield path


def load_local_blocklist(root):
    path = os.path.join(root, "scripts", ".forbidden.local")
    if not os.path.isfile(path):
        return []
    with open(path, encoding="utf-8") as fh:
        return [line.strip() for line in fh
                if line.strip() and not line.strip().startswith("#")]


def check_file(path, root, blocklist, findings):
    try:
        with open(path, encoding="utf-8", errors="ignore") as fh:
            lines = fh.readlines()
    except OSError:
        return

    rel = os.path.relpath(path, root)
    # 文件头显式声明的脱敏测试样本：只豁免「凭据 / 私钥字面量」，
    # IP 与本地黑名单保持严格，避免标记被滥用成泄露的挡箭牌。
    is_sample_file = any(SIM_SAMPLE_FILE_RE.search(l) for l in lines[:15])

    for lineno, line in enumerate(lines, 1):
        stripped = line.strip()
        if not stripped:
            continue

        for match in IPV4_RE.finditer(line):
            ip = match.group(0)
            if ip in ALLOWED_IPS or ip.startswith(IP_PREFIX_ALLOWED):
                continue
            if VERSION_LINE_RE.search(line):
                continue  # 依赖版本号形如 3.46.1.0，不是地址
            findings.append((rel, lineno, "可疑 IPv4: %s" % ip, stripped[:110]))

        if not is_sample_file:
            if PRIVATE_KEY_RE.search(line):
                findings.append((rel, lineno, "私钥内容", stripped[:110]))

            for match in SECRET_RE.finditer(line):
                value = match.group(2).strip()
                if value in ALLOWED_SECRET_LITERALS:
                    continue
                if value.startswith("${"):
                    continue  # 环境变量占位符
                if value.startswith("__") and value.endswith("__"):
                    continue  # 代码里的占位符常量（如 __LOOPBACK__），不是凭据
                if len(value) < 3:
                    continue
                findings.append((rel, lineno, "疑似凭据: %s=%s" % (match.group(1), value),
                                 stripped[:110]))

        for pattern in PORT_PATTERNS:
            for match in pattern.finditer(line):
                for group in match.groups():
                    if not group:
                        continue
                    port = int(group)
                    if port in ALLOWED_PORTS or port > 65535:
                        continue
                    findings.append((rel, lineno, "非仿真端口: %d" % port, stripped[:110]))

        for word in blocklist:
            if word and word in line:
                findings.append((rel, lineno, "命中本地黑名单: %s" % word, stripped[:110]))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    root = os.path.abspath(args.root)
    blocklist = load_local_blocklist(root)
    findings = []

    scanned = 0
    for path in iter_files(root):
        scanned += 1
        check_file(path, root, blocklist, findings)

    print("仓库合规自检")
    print("  扫描根目录 : %s" % root)
    print("  扫描文件数 : %d" % scanned)
    print("  本地黑名单 : %s" % ("已加载 %d 条" % len(blocklist) if blocklist
                                else "未提供（scripts/.forbidden.local）"))
    print("")

    if not findings:
        print("结果：通过 —— 未发现真实地址、凭据或内部标识。")
        return 0

    print("结果：发现 %d 处可疑内容" % len(findings))
    print("-" * 78)
    for rel, lineno, reason, snippet in findings[:80]:
        print("%s:%d  %s" % (rel, lineno, reason))
        if args.verbose:
            print("    %s" % snippet)
    if len(findings) > 80:
        print("... 其余 %d 处省略" % (len(findings) - 80))
    return 1


if __name__ == "__main__":
    sys.exit(main())
