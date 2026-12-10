#!/bin/sh
# 在开发机（Windows + Git Bash / Linux）上构建控制面 jar
#
# 为什么不在云主机上构建：
#   目标机 2 核 / 1.75GB，跑 Maven 拉依赖又慢又容易 OOM。
#   正确做法是本机构建、只把 jar 传到服务器。
#
# 本机没有 Maven 时（用户环境实际情况）：
#   JDK 用 IDEA 自带的 JBR 21，Maven 用 D:\apache\apache-maven-3.9.0
#   脚本会自动探测这两个位置。
set -e

cd "$(dirname "$0")/.."

# 1) 选择 JAVA_HOME（优先已有环境变量，否则尝试 IDEA 的 JBR）
if [ -z "$JAVA_HOME" ]; then
    for candidate in \
        "/d/JETBRAINS/IntelliJ IDEA 2025.3.1/jbr" \
        "C:/Program Files/Java/jdk-21" \
        "/usr/lib/jvm/java-21-openjdk-amd64"
    do
        if [ -x "$candidate/bin/javac" ]; then
            JAVA_HOME="$candidate"
            break
        fi
    done
fi
if [ -z "$JAVA_HOME" ]; then
    echo "[ERROR] 找不到 JDK 17+，请设置 JAVA_HOME" >&2
    exit 1
fi
export JAVA_HOME

# 2) 选择 mvn
MVN="mvn"
if ! command -v mvn >/dev/null 2>&1; then
    for candidate in "/d/apache/apache-maven-3.9.0/bin/mvn" "/usr/bin/mvn"; do
        if [ -x "$candidate" ]; then
            MVN="$candidate"
            break
        fi
    done
fi
if ! command -v "$MVN" >/dev/null 2>&1 && [ ! -x "$MVN" ]; then
    echo "[ERROR] 找不到 mvn" >&2
    exit 1
fi

echo "JAVA_HOME = $JAVA_HOME"
echo "MVN       = $MVN"

cd control-plane
# 国内网络走阿里云镜像，避免 Maven Central 超时
"$MVN" -s build/maven-settings.xml -B clean package

echo ""
echo "构建完成："
ls -lh target/control-plane-*.jar
echo ""
echo "下一步（在开发机上执行，把 jar 传到服务器的 compose 构建目录）："
echo "  scp control-plane/target/control-plane-0.1.0.jar root@<主机>:/root/fleetpilot/control-plane/target/"
