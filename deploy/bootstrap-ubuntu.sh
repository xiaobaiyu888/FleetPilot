#!/usr/bin/env bash
# FleetPilot 云主机初始化脚本（Ubuntu 24.04 LTS）
#
# 做四件事：
#   1. 配置 2GB swap 并写入 fstab（重启不丢）
#   2. 把 apt 源换成华为云镜像（避免 archive.ubuntu.com 超时/reset）
#   3. 安装 Ubuntu 自带的 docker.io（24.x/26.x，落在镜像加速器兼容区间）
#   4. 配置 registry-mirrors 与日志轮转
#
# 用法：
#   sudo bash bootstrap-ubuntu.sh
#   或指定华为云 SWR 专属加速地址（控制台 → SWR → 镜像加速器）：
#   sudo SWR_MIRROR="https://xxxxxxxx.mirror.swr.myhuaweicloud.com" bash bootstrap-ubuntu.sh
#
# 注意：本脚本只做环境准备，不安装 FleetPilot 本体，也不开放任何业务端口。

set -euo pipefail

if [ "$(id -u)" -ne 0 ]; then
    echo "请用 root 或 sudo 执行" >&2
    exit 1
fi

SWR_MIRROR="${SWR_MIRROR:-}"
SWAP_FILE="/swapfile"
SWAP_SIZE="2G"

echo "==== [1/4] swap ===="
if swapon --show | grep -q "$SWAP_FILE"; then
    echo "swap 已启用，跳过创建"
else
    if [ ! -f "$SWAP_FILE" ]; then
        fallocate -l "$SWAP_SIZE" "$SWAP_FILE" || dd if=/dev/zero of="$SWAP_FILE" bs=1M count=2048
        chmod 600 "$SWAP_FILE"
        mkswap "$SWAP_FILE"
    fi
    swapon "$SWAP_FILE"
    echo "swap 已启用：$SWAP_SIZE"
fi

if ! grep -q "^$SWAP_FILE " /etc/fstab; then
    echo "$SWAP_FILE none swap sw 0 0" >> /etc/fstab
    echo "已写入 /etc/fstab（重启后自动挂载）"
else
    echo "/etc/fstab 已包含 swap 记录"
fi
free -h

echo "==== [2/4] 换 apt 源为华为云 ===="
for f in /etc/apt/sources.list /etc/apt/sources.list.d/*.sources; do
    [ -e "$f" ] || continue
    cp -n "$f" "${f}.fleetpilot.bak" 2>/dev/null || true
    sed -i \
        -e 's|http://archive.ubuntu.com|https://mirrors.huaweicloud.com|g' \
        -e 's|http://security.ubuntu.com|https://mirrors.huaweicloud.com|g' \
        -e 's|http://cn.archive.ubuntu.com|https://mirrors.huaweicloud.com|g' \
        -e 's|http://ports.ubuntu.com|https://mirrors.huaweicloud.com|g' \
        -e 's|http://repo.huaweicloud.com|https://mirrors.huaweicloud.com|g' \
        "$f"
done
echo "源已替换，备份文件后缀 .fleetpilot.bak"

apt-get update -y

echo "==== [3/4] 安装 Docker ===="
DEBIAN_FRONTEND=noninteractive apt-get install -y docker.io

# compose v2：优先 docker-compose-v2，退回 docker-compose
if ! docker compose version >/dev/null 2>&1; then
    apt-get install -y docker-compose-v2 || apt-get install -y docker-compose || true
fi
# buildx：没装时 compose 会退回 legacy builder，只是有告警，不影响构建
apt-get install -y docker-buildx 2>/dev/null || true

systemctl enable docker >/dev/null 2>&1 || true
systemctl restart docker

echo "==== [4/4] 配置镜像加速与日志轮转 ===="
mkdir -p /etc/docker

MIRRORS=""
if [ -n "$SWR_MIRROR" ]; then
    MIRRORS="    \"$SWR_MIRROR\","
fi

cat > /etc/docker/daemon.json <<EOF
{
  "registry-mirrors": [
${MIRRORS}
    "https://docker.m.daocloud.net",
    "https://dockerproxy.net",
    "https://mirror.baidubce.com"
  ],
  "log-driver": "json-file",
  "log-opts": {
    "max-size": "10m",
    "max-file": "3"
  }
}
EOF

python3 -c "import json,sys; json.load(open('/etc/docker/daemon.json'))" \
    && echo "daemon.json 语法校验通过"

systemctl daemon-reload
systemctl restart docker

echo ""
echo "==== 结果 ===="
docker --version || true
docker compose version || true
echo ""
docker info 2>/dev/null | grep -A6 "Registry Mirrors" || true
echo ""
echo "下一步验证拉取："
echo "  docker pull hello-world && docker run --rm hello-world"
