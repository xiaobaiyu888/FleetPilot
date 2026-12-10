#!/bin/sh
# FleetPilot 容器节点启动脚本（SIM-ONLY，禁止用于真实业务服务器）
set -e

NODE_NAME="${SIM_NODE_NAME:-app-node}"
SSH_PASSWORD="${SSH_PASSWORD:-fleet-sim}"
PROFILE="${SIM_PROFILE:-HEALTHY}"

echo "[entrypoint] node=${NODE_NAME} profile=${PROFILE}"

# 1) SSH 主机密钥（首次启动生成，容器重建后轮换，仅仿真环境可接受）
ssh-keygen -A

# 2) 部署账户：非 root。采集与变更都用它，因此它必须是 /app 的属主。
if ! id fleet >/dev/null 2>&1; then
    adduser -D -s /bin/sh fleet
fi

# chpasswd 来自 shadow 包；失败时明确报错而不是静默继续（否则 sshd 登不上，排查很费时）
if ! echo "fleet:${SSH_PASSWORD}" | chpasswd 2>/dev/null; then
    echo "[entrypoint][ERROR] 设置 fleet 密码失败，SSH 采集将无法登录" >&2
    echo "[entrypoint][ERROR] 请确认镜像安装了 shadow 包" >&2
fi

# 3) 收紧 sshd：禁止 root 登录；仿真环境允许密码登录（M2 切换为仅密钥）
sed -i 's/^#\?PermitRootLogin.*/PermitRootLogin no/' /etc/ssh/sshd_config
sed -i 's/^#\?PasswordAuthentication.*/PasswordAuthentication yes/' /etc/ssh/sshd_config
sed -i 's/^#\?UseDNS.*/UseDNS no/' /etc/ssh/sshd_config

# 4) 日志目录可被应用桩写入
mkdir -p /var/log/tomcat
chmod 755 /var/log/tomcat

# 5) 启动 sshd 与应用桩
/usr/sbin/sshd -e
echo "[entrypoint] sshd started on 22"

export SIM_NODE_NAME="${NODE_NAME}"
export SIM_PROFILE="${PROFILE}"

# 从这里开始不能再让任何子进程的退出码影响 PID 1：
# 早先用 `set -e` + `wait`，结果应用桩被 kill 后 wait 返回非零，
# 整个容器直接退出（日志里表现为 "Terminated"）。
set +e

# 应用桩自守护：进程被 kill 后 1 秒内自动拉起。
# 这是 M2 编排动作（APP_RESTART）的前提 —— 否则「重启后健康恢复」无法验证。
#
# 关键：应用以 fleet 身份运行（不是 root）。
# 这样 fleet 才能 pkill 自己的进程、才能写 /app 下的 runtime.properties 与 .hold。
# 若应用跑在 root 下，SSH 用 fleet 登录时既杀不掉进程也写不了文件，命令会静默失败。
# /app/.hold 存在时不再拉起，用于 APP_STOP 动作；删除该标记（APP_RESTART）即可恢复。
(
    while true; do
        if [ -f /app/.hold ]; then
            sleep 2
            continue
        fi
        su -s /bin/sh fleet -c "python3 /app/app_stub.py"
        rc=$?
        echo "[entrypoint] app stub exited rc=${rc}, restarting in 1s"
        sleep 1
    done
) &

# PID 1 永不退出，容器生命周期由 docker 管理
while true; do
    sleep 30
done
