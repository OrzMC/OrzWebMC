# 直播冒烟（浏览器端到端）

用**无头 Edge + CDP** 模拟用户点「直播」，验证「浏览器采集/编码 → FLV → WebSocket → webmc → RTMP」整条链路。
不需要真实平台密钥：把推流地址填成本地 `ffmpeg` 的 RTMP 收流端即可。

## 前置

- Node 22+（自带 `fetch` / `WebSocket`）
- Edge 或 Chrome
- `ffmpeg`（当 RTMP 服务端）
- 一个跑起来的 webmc

## 步骤

```bash
# 1) 准备假客户端（WebGL2 canvas，模拟 Eaglercraft）
mkdir -p /tmp/webmc-smoke/versions/26.3
cp scripts/live-smoke/fake-client.html /tmp/webmc-smoke/versions/26.3/client.html

# 2) 起 webmc（允许推流到本地）
WEBMC_DATA_DIR=/tmp/webmc-smoke/versions \
WEBMC_CACHE_DIR=/tmp/webmc-smoke/cache \
WEBMC_PORT=8430 \
WEBMC_STREAM_TOKEN=devtoken \
WEBMC_STREAM_ALLOWED_HOSTS=127.0.0.1 \
./build/install/orzmc-webmc/bin/orzmc-webmc

# 3) 起 ffmpeg 当 RTMP 服务端（收流到文件）
ffmpeg -hide_banner -loglevel warning -listen 1 \
  -i rtmp://127.0.0.1:19350/live/testkey -c copy -y /tmp/webmc-smoke/out.flv

# 4) 浏览器端到端（canvas 采集，无弹框、无声音）
node scripts/live-smoke/e2e.mjs \
  --url 'http://127.0.0.1:8430/play?version=26.3&token=devtoken' \
  --key 'rtmp://127.0.0.1:19350/live/testkey' \
  --mode canvas

# 5) 校验收到的流
ffprobe -hide_banner -loglevel error -show_entries stream=codec_name,width,height \
  -of compact /tmp/webmc-smoke/out.flv
```

期望：第 4 步输出 `"ok": true`、`debug.state = "live"`、`debug.bytes > 0`；
第 5 步输出 `codec_name=h264`（canvas 模式没有音频，所以只有视频流）。

`--mode tab` 会走 `getDisplayMedia`，无头浏览器下需要额外授权参数，一般留给真机手动验收。

## 已知边界

- 这只验证「协议与封装」正确；画质、帧率、CPU 占用要在真实客户端 + 真实平台上测。
- `debug` 来自页面里的排障钩子 `window.__webmcLiveDebug()`（推流中才有值）。
