# syntax=docker/dockerfile:1

# ---------- Stage 1: 构建前端 ----------
FROM node:22-alpine AS frontend-builder
ARG NPM_REGISTRY=https://registry.npmmirror.com
WORKDIR /build
COPY frontend/package.json frontend/package-lock.json ./
RUN npm config set registry ${NPM_REGISTRY} && npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

# ---------- Stage 2: 构建后端单 JAR（内嵌前端静态资源） ----------
FROM maven:3.9.9-eclipse-temurin-21 AS backend-builder
ARG MAVEN_OPTS="-Xmx768m"
WORKDIR /workspace/backend
COPY backend/pom.xml ./
RUN mvn -B -ntp -q dependency:go-offline
COPY backend/src ./src
COPY --from=frontend-builder /build/dist /workspace/frontend/dist
RUN mvn -B -ntp clean package -DskipTests

# ---------- Stage 3: 轻量运行时（目标常驻内存 ~600MB 以内） ----------
FROM eclipse-temurin:21-jre-jammy
LABEL maintainer="TickForge" description="TickForge Quant Trading Terminal (All-in-One JAR)"
WORKDIR /app
ENV JAVA_TOOL_OPTIONS="-Xms128m -Xmx512m -XX:+UseG1GC -Dfile.encoding=UTF-8"
ENV SERVER_ADDRESS=0.0.0.0
ENV TICKFORGE_MARKET_FEEDMODE=MOCK
EXPOSE 8080
VOLUME ["/app/data"]
COPY --from=backend-builder /workspace/backend/target/tickforge-backend-0.1.0-SNAPSHOT.jar /app/tickforge.jar

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /api/market/status HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" >&3 && head -1 <&3 | grep -q "200"' || exit 1

# 使用 exec 形式让 java 作为 PID 1 接收 SIGTERM，触发 Spring 优雅停机（刷盘+关闭账本快照）
ENTRYPOINT ["java", "-jar", "/app/tickforge.jar"]
