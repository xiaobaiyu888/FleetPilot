# FleetPilot 控制面镜像
#
# 刻意采用「只装 JRE + 拷贝已构建 jar」的方式，而不是多阶段 maven 构建：
# 目标机只有 2 核 / 1.75GB，在里面跑 Maven 拉依赖既慢又容易 OOM。
# 正确做法是在开发机 mvn package，把 jar 放进 target/ 再构建镜像。
FROM eclipse-temurin:21-jre-alpine

WORKDIR /app

# 构建前请确认：control-plane/target/control-plane-0.1.0.jar 已存在
COPY target/control-plane-0.1.0.jar /app/app.jar

ENV SPRING_PROFILES_ACTIVE=docker \
    TZ=Asia/Shanghai \
    JAVA_TOOL_OPTIONS="-Xmx256m -XX:MaxMetaspaceSize=128m"

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
