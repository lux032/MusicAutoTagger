# syntax=docker/dockerfile:1

# 阶段 1：源码编译阶段（JAR 为跨平台字节码，固定在构建机原生架构编译，供本地 `docker build .` 使用）
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-17 AS builder

WORKDIR /app

COPY pom.xml .
COPY src ./src

# 利用 BuildKit 挂载 Maven 本地仓库缓存，避免本地重复构建时反复下载依赖
RUN --mount=type=cache,target=/root/.m2 mvn -B clean package -DskipTests

# 阶段 2：公共运行时基础层（CI 中由原生 amd64 / arm64 runner 并行构建，并持久缓存在 GHCR）
FROM eclipse-temurin:17-jre AS runtime-base

# 安装 chromaprint (fpcalc)、ffmpeg 和 gosu（跳过无用的推荐 GUI/桌面依赖以提速并瘦身）
RUN DEBIAN_FRONTEND=noninteractive apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
       libchromaprint-tools ffmpeg gosu \
    && rm -rf /var/lib/apt/lists/* \
    && command -v fpcalc ffmpeg gosu >/dev/null

WORKDIR /app

# 先放置极少变动的配置模板与启动脚本，避免每次改代码失效这些层
COPY config.properties.example config.properties
COPY entrypoint.sh /entrypoint.sh
COPY entrypoint.sh /app/entrypoint.sh
RUN chmod +x /entrypoint.sh /app/entrypoint.sh \
    && mkdir -p /music

ENV JAVA_OPTS="-Xmx512m -Xms256m"
EXPOSE 8080
ENTRYPOINT ["/entrypoint.sh"]

# 阶段 3a：CI 预编译入口（直接复用单测阶段打出的 JAR，跳过二次 Maven 编译与依赖下载）
FROM runtime-base AS runtime-prebuilt
ARG JAR_FILE=build-dist/app.jar
COPY ${JAR_FILE} app.jar

# 阶段 3b：默认最终阶段（保持本地 `docker build .` 一键源码构建向后兼容）
FROM runtime-base AS runtime
COPY --from=builder /app/target/MusicDemo-*.jar app.jar
