#!/usr/bin/env bash
# 本机跑 webmc（只绑回环，浏览器用 http://127.0.0.1:8300）。
#
#   ./scripts/run-local.sh                 # 默认 data=webmc-data/versions，token=devtoken
#   WEBMC_STREAM_TOKEN= ./scripts/run-local.sh   # 关掉直播
#
# 首次使用前：
#   mkdir -p webmc-data/versions/26.3
#   # 把官方 26.3 单文件放成 webmc-data/versions/26.3/client.html（见 docs/self-hosted-client.md）
set -euo pipefail
cd "$(dirname "$0")/.."

DATA_DIR="${WEBMC_DATA_DIR:-webmc-data/versions}"
CACHE_DIR="${WEBMC_CACHE_DIR:-webmc-data/.cache}"
PORT="${WEBMC_PORT:-8300}"
TOKEN="${WEBMC_STREAM_TOKEN-devtoken}"

if [ ! -d "$DATA_DIR" ] || ! ls "$DATA_DIR"/*/client.html >/dev/null 2>&1; then
  cat >&2 <<MSG
[!] 数据目录里没有客户端：$DATA_DIR/<version>/client.html
    客户端不随仓库分发，按 docs/self-hosted-client.md §2 下载官方 26.3 后放进去：
      mkdir -p webmc-data/versions/26.3
      cp eaglercraft-26.3-*.html webmc-data/versions/26.3/client.html
MSG
  exit 1
fi

if [ ! -x build/install/orzmc-webmc/bin/orzmc-webmc ]; then
  echo "[*] 构建中（./gradlew installDist）…"
  ./gradlew --console=plain -q installDist
fi

echo "[*] 启动 webmc：http://127.0.0.1:$PORT/play?version=26.3&token=$TOKEN"
echo "[*] 日志文件：${WEBMC_LOG_DIR:-webmc-data/logs}/webmc.log（按天/10MB 滚动，保留 30 天）"
if [ -n "${WEBMC_STREAM_ALLOWED_HOSTS:-}" ]; then
  echo "[!] 推流白名单来自环境变量 WEBMC_STREAM_ALLOWED_HOSTS=$WEBMC_STREAM_ALLOWED_HOSTS"
  case "$WEBMC_STREAM_ALLOWED_HOSTS" in
    *youtube*) ;;
    *) echo "[!] 注意：白名单里没有 youtube.com，选 YouTube 推流会被拒绝" >&2 ;;
  esac
else
  echo "[*] 推流白名单：默认（B 站 + YouTube）"
fi
WEBMC_LOG_DIR="${WEBMC_LOG_DIR:-webmc-data/logs}" \
WEBMC_HOST=127.0.0.1 \
WEBMC_PORT="$PORT" \
WEBMC_DATA_DIR="$DATA_DIR" \
WEBMC_CACHE_DIR="$CACHE_DIR" \
WEBMC_STREAM_TOKEN="$TOKEN" \
exec ./build/install/orzmc-webmc/bin/orzmc-webmc
