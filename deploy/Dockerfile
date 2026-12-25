# 后端镜像。
#
# 两阶段构建：先在一个带 Maven 与 JDK 的镜像里打包，再把 jar 放进一个只有
# JRE 的镜像 —— 镜像从 ~700MB 降到 ~260MB。
#
# 前端不在这里构建：它由 Nginx 直接托管静默的 dist/ 目录
# （见 docker-compose.yml 里 nginx 的 volumes）。这样改前端样式不用重跑 Maven。

# ── 构建阶段 ──────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src

# 先只复制 pom，让依赖层能被 Docker 缓存住 —— 改一行 Java 不会重下 80MB 依赖
COPY backend/pom.xml .
RUN mvn -B -q dependency:go-offline

COPY backend/src ./src
RUN mvn -B -q -DskipTests package \
    && mv target/change-backend-*.jar /src/app.jar

# ── 运行阶段 ──────────────────────────────────────────────
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# tzdata：容器默认是 UTC，日志与「今天」的边界会错 8 小时
# fontconfig + ttf-dejavu：PDFBox/Tika 解析 PDF 时需要字体度量；alpine 默认没有字体，
# 缺字体时带未嵌入字体的 PDF 可能抽不出文字或抛 FontBox 异常（+约 15 MB，值得）。
RUN apk add --no-cache tzdata curl fontconfig ttf-dejavu \
    && cp /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone

COPY --from=build /src/app.jar app.jar

# 4C8G 的机器上：应用堆 1.2G，给 ES 留出 2.5G
# 堆 1.1G：容器上限 1280M，留 180M 给元空间、线程栈与直接内存。
# 写成跟上限一样大会被 OOMKilled，而不是抛 OutOfMemoryError —— 后者才有堆转储可查。
ENV JAVA_OPTS="-Xms512m -Xmx1126m -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/logs -Djava.awt.headless=true"

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -sf http://localhost:8080/actuator/health/readiness || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
