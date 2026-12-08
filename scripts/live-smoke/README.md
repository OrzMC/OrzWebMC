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

## 1080p 回归（level 4 编码）

`fake-client.html` 是 1280×720；想验 1080p 用 `fake-client-hd.html`（1920×1080）：

```bash
mkdir -p /tmp/webmc-smoke/versions/26.3-hd
cp scripts/live-smoke/fake-client-hd.html /tmp/webmc-smoke/versions/26.3-hd/client.html
# 然后 --url '.../play?version=26.3-hd&token=devtoken'
```

期望 `ffprobe` 输出 `h264 1920x1080`。这条用例覆盖了一个真实 bug：
`avc1.4d401f` 是 Main **3.1**（最高 720p），1080p 必须用 level 4.0（`avc1.4d4028`/`avc1.640028`），
否则 `isConfigSupported` 恒为 false，页面只会报「不支持 H.264 编码」。

## 三种采集模式

| `--mode` | 视频范围 | 声音 | 备注 |
|---|---|---|---|
| `hybrid`（默认推荐） | 只含游戏 canvas | ✅（标签页音频） | canvas 画面 + getDisplayMedia 音轨 |
| `canvas` | 只含游戏 canvas | ❌ | 无弹框 |
| `tab` | 整个标签页 | ✅ | 需要浏览器授权 |

`--mode tab` / `hybrid` 在无头浏览器里需要 `--auto-select-tab-capture-source-by-title`
与 `--enable-usermedia-screen-capturing`（脚本不自动加，便于区分“浏览器没授权”和“代码有问题”）。
