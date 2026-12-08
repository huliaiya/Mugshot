# syntax=docker/dockerfile:1
# Mugshot 服务端多架构镜像：linux/amd64、linux/arm64、linux/arm/v7
# arm/v7 覆盖群晖/威联通等 32 位 ARM NAS，arm64 覆盖 64 位 ARM NAS 与 ARM 服务器
FROM --platform=$BUILDPLATFORM golang:1.24-bookworm AS build
ARG TARGETOS
ARG TARGETARCH
ARG TARGETVARIANT
ARG VERSION=dev

WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .

# 纯静态编译，运行镜像不依赖 glibc；arm/v7 的 GOARM 由 TARGETVARIANT(v7) 得出
RUN CGO_ENABLED=0 GOOS=${TARGETOS} GOARCH=${TARGETARCH} GOARM=${TARGETVARIANT#v} \
    go build -trimpath -buildvcs=false \
    -ldflags "-s -w -X main.version=${VERSION} -X main.commit=${VERSION} -X main.releaseTag=0.0.0" \
    -o /out/mugshot-server .

FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates tzdata \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build /out/mugshot-server /usr/local/bin/mugshot-server

# 工作目录即数据卷：config.json 与 ./data（历史数据）都落在 /data
# 首次启动未指定 --config 时自动生成随机 token 并写回 /data/config.json
WORKDIR /data
ENV MUGSHOT_LISTEN=:8080
EXPOSE 8080
VOLUME ["/data"]

ENTRYPOINT ["/usr/local/bin/mugshot-server"]
