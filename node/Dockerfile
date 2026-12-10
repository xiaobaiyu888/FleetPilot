# FleetPilot 容器节点镜像（SIM-ONLY）
# 内容：sshd（供控制面走真实 SSH 采集）+ Python 应用桩（真实健康端点与日志文件）
#
# 依赖说明（都是采集脚本要求，不是可选项）：
#   procps   提供 ps -eo pid,comm,pcpu,pmem,stat —— busybox ps 不支持 -eo
#   iproute2 提供 ss -lntp                       —— busybox 没有 ss
#   shadow   提供 chpasswd                       —— busybox 没有 chpasswd
FROM alpine:3.20

RUN apk add --no-cache openssh python3 tzdata curl procps iproute2 shadow \
    && mkdir -p /run/sshd /var/log/tomcat /app \
    && adduser -D -s /bin/sh fleet \
    # 应用目录与日志目录归 fleet 所有：
    # M2 的变更是「以非 root 的部署账户写自己的应用目录」，而不是用 root 到处改。
    && chown -R fleet:fleet /app /var/log/tomcat

COPY app_stub.py /app/app_stub.py
COPY entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh && chown fleet:fleet /app/app_stub.py

EXPOSE 22 8081

ENTRYPOINT ["/entrypoint.sh"]
