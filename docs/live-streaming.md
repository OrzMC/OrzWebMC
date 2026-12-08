# 直播推流（`/play` 工具栏「直播」）

> **状态**：可用（2026-12-08，`webmc 0.2.0`）。服务端零转码；浏览器侧 WebCodecs 硬编 + FLV 封装。
> **定位**：把正在玩的 Eaglercraft 网页客户端推到 **B 站 / YouTube** 直播，算力留给客户端，服务端只搬字节。
> **最后更新**：2026-12-08

---

## 1. 它是什么 / 不是什么

| 是 | 不是 |
|---|---|
| `/play` 工具栏最右侧的「直播」按钮 + 弹窗（平台、密钥、画质） | 不是服务端录屏（服务端看不到画面） |
| 浏览器 `getDisplayMedia` 采集当前标签页 + WebCodecs 编 H.264/AAC | 不是服务端转码（明确不做，见 §2） |
| 服务端把 FLV tag 原样搬进 RTMP 消息 | 不是浏览器直连 RTMP（浏览器没有裸 TCP） |
| 按平台描述的 SPI（新增平台只加一条记录） | 不是平台官方 API 封装（不代开播、不代刷礼物数据） |

---

## 2. 为什么服务端不转码

浏览器不能直接推 RTMP（没有裸 Socket、没有协议栈），B 站 / YouTube 也不提供 WHIP/WebRTC 推流入口，
所以「服务端完全不参与」做不到。但参与方式可以很轻：

| 每路 1080p30 | CPU | 内存 | 说明 |
|---|---|---|---|
| 服务端 x264 转码 | **100–150%** 一核 | 60–120 MB | **不采用** |
| 服务端 `ffmpeg -c copy` | 2–4% | 60–120 MB | 也不采用（要带 ffmpeg 子进程） |
| **本方案：纯 Kotlin RTMP 字节泵（实测）** | **~5.8%** 一核 | RSS 基本不变 | 无子进程、镜像不装 ffmpeg；数字见 §9 |

关键设计：**线上格式用 FLV tag**。浏览器编出 H.264（AVC）+ AAC 后自己封 FLV，
服务端只做 `FLV tag → RTMP 消息` 的拷贝（`rtmp/RtmpClient.kt`），不解析编码内容。

---

## 3. 链路

```text
浏览器                                          webmc 服务端                    平台
┌────────────────────────────┐   WS(二进制)   ┌──────────────────────┐   RTMP(S)   ┌──────────┐
│ getDisplayMedia(当前标签页) │ ────────────▶ │ /live/ingest/{nonce} │ ──────────▶ │ B 站     │
│ WebCodecs: H.264 + AAC      │   FLV tags    │  FlvTagParser        │  字节泵     │ YouTube  │
│ live.js: FLV 封装           │               │  RtmpClient          │             └──────────┘
└────────────────────────────┘               └──────────────────────┘
       算力在这里                                    这里只搬字节
```

- 采集（两种模式，弹窗里选）：
  - **标签页**（默认）：`getDisplayMedia({preferCurrentTab:true, audio:true})`，会弹一次选择框，
    勾选「分享音频」就有声音——这是浏览器里唯一能取到游戏声音的途径；
  - **游戏画面**：直接 `iframe.contentDocument` 拿同源 canvas 的 `captureStream(fps)`（见 `captureCanvasStream`），
    不弹框、不占屏幕共享指示器，但**没有声音**。不需要任何注入脚本，不动客户端本体。
- 编码：`VideoEncoder`（`avc1.*`，优先硬件）+ `AudioEncoder`（`mp4a.40.2`，即 AAC）。
- 封装：`live.js` 里的 FLV muxer（AVC 序列头、AAC 序列头、`onMetaData`、关键帧标记）。
- 传输：WebSocket 二进制分片，每 ~32 KB 或 120 ms 发一批；`bufferedAmount` 超 4 MB 时丢非关键帧。
- 服务端：`FlvTagParser` 切 tag → `RtmpClient` 发 RTMP 音视频消息；失败原因回传前端。

---

## 4. 浏览器能力与降级

| 采集模式 | 弹窗 | 声音 | 适用 |
|---|---|---|---|
| 标签页（`getDisplayMedia`） | 一次系统选择框 | ✅（勾选分享音频） | 想要游戏声音时的唯一选择 |
| 游戏画面（canvas `captureStream`） | 无 | ❌ | 只推画面 / 不想被录屏指示器打扰 / 直播整个窗口时不希望工具条入镜 |

- 两种模式都不修改客户端 HTML（不注入任何脚本）：canvas 直采只是读同源 iframe 里已有的 `<canvas>`。
- canvas 模式要求 iframe 同源（本服务默认如此）；嵌在其它站点且跨源时会提示改用标签页模式。

| 浏览器 | 状态 | 说明 |
|---|---|---|
| Chrome / Edge 94+ | ✅ 推荐 | `MediaStreamTrackProcessor` + 硬件 H.264；AAC 编码在多数平台可用 |
| Chrome 无 GPU | ✅ | 退到浏览器软件编码，客户端 CPU 会高一些 |
| Safari 16.4+ | ⚠️ 部分 | `VideoEncoder` 可用性视版本；缺 `MediaStreamTrackProcessor` 时用 `<video>` + rVFC 兜底 |
| Firefox | ⚠️ 实验 | WebCodecs H.264 编码支持不完整，可能无法推流 |
| iOS / Android 移动浏览器 | ❌ | 无 `getDisplayMedia`（移动端不支持标签页捕获） |

- **没有 AAC 编码器**：只推画面，页面会提示「本次直播无声音」。
- **没有 WebCodecs H.264**：按钮置灰并提示换 Chrome/Edge。**不再有服务端转码兜底**（这是「最小服务端」的取舍）。

> **实测（2026-12-08，Windows 11 + 无头 Edge）**：`avc1.42001f` / `avc1.4d401f` / `avc1.64001f`
> 三种 H.264 与 AAC（`mp4a.40.2`）编码均可用；同源 iframe 的 WebGL2 canvas `captureStream(30)`
> 能正常出帧。真正的 26.3 客户端、以及 macOS/Linux 上的 AAC 编码支持仍需实机确认。
- 必须 HTTPS（`getDisplayMedia` 要求安全上下文；`http://localhost` 除外）。

---

## 5. 平台配置

### 5.1 B 站

1. 直播中心 → **我的直播间 → 开播设置**，开启直播分区/标题；
2. 页面下方的 **推流地址** + **串流密钥**：串流密钥形如 `?streamname=live_xxx&key=yyy&schedule=rtmp&pflag=1`；
3. 在 webmc 弹窗里选「哔哩哔哩直播」，把**串流密钥整段**粘进去（含开头的 `?`）；
4. 建议 1080p30 / 4000–6000 kbps。B 站**只收 RTMP**，不接受 RTMPS。

### 5.2 YouTube

1. YouTube Studio → **直播** → 创建直播 → 进入「直播设置」；
2. 复制 **串流密钥**（Stream key）；
3. webmc 弹窗选「YouTube 直播」，粘贴密钥；
4. 服务端使用 `rtmps://a.rtmps.youtube.com/live2/<key>`（443 端口），默认 1080p30。

### 5.3 其它平台

在 `live/src/main/kotlin/orzmc/webmc/live/provider/ProviderCatalog.kt` 的 `builtin(...)` 里加一条
`TemplatedProvider`（id / 名称 / `urlTemplate` 含 `{key}` / 上限 / 说明），再把它加进
`LiveRelayConfig.DEFAULT_ALLOWED_HOSTS`（或部署时用 `WEBMC_STREAM_ALLOWED_HOSTS`），无需改协议层与前端。

不想改代码：用 `custom` 平台粘贴完整地址，并把主机加进 `WEBMC_STREAM_ALLOWED_HOSTS`。

---

## 6. 配置

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `WEBMC_LIVE_ENABLED` | auto | `auto`（有令牌才开）/ `1` / `0` |
| `WEBMC_STREAM_TOKEN` | 空 | 推流控制令牌；不配则复用 `WEBMC_ACCESS_TOKEN`；都没有 = 功能关闭 |
| `WEBMC_LIVE_PROVIDERS` | 全部 | `bilibili,youtube,custom` 子集 |
| `WEBMC_STREAM_ALLOWED_HOSTS` | B 站 + YouTube | 目标主机白名单（防 SSRF），支持 `*.example.com` |
| `WEBMC_STREAM_MAX_SESSIONS` | `2` | 同时推流路数 |
| `WEBMC_STREAM_MAX_HEIGHT` | `1080` | 分辨率上限 |
| `WEBMC_STREAM_MAX_BITRATE` | `8000` | 码率上限（kbps） |

关闭方式（三层，任选）：

1. 运行期：不配任何令牌 / `WEBMC_LIVE_ENABLED=0` → 不注册路由、`/play` 不渲染按钮；
2. 平台级：`WEBMC_LIVE_PROVIDERS=` 只留想开的平台；
3. 编译期：`settings.gradle.kts` 去掉 `include(":live")` 并删除 webmc 里对 `LiveRelay` 的 3 处引用。

---

## 7. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/live/api/providers` | 平台清单（需 `X-Live-Token`） |
| POST | `/live/api/sessions` | `{provider,key,height,fps,bitrateKbps,audio}` → `{id,ingestPath,expiresInSec,…}` |
| WS | `/live/ingest/{nonce}` | 推流数据入口；nonce 一次性、60 秒有效 |
| DELETE | `/live/api/sessions/{id}` | 主动停止（幂等） |

- 令牌来自 `X-Live-Token` 头（也接受 `?token=`、`Authorization: Bearer`）。
- **推流 URL 里不放长期令牌**：POST 用令牌换一次性 nonce，WS 只用 nonce，避免令牌进代理日志。
- 服务端每秒通过 WS 下发 `{"type":"stats","state":"live|connecting|failed|stopped","kbps":…,"uptimeMs":…}`。

---

## 8. 安全与资源

- **谁能推流**：只有持令牌的人（`/play` 里没权限时按钮根本不渲染）。同一 IP 默认 1 路、全局 2 路。
- **SSRF**：只允许 `rtmp`/`rtmps` 且主机命中白名单；`custom` 平台也受同一张白名单约束。
- **密钥卫生**：串流密钥只存内存、只在创建会话时出现一次；日志与错误文案统一走 `TargetUrl.redact()`（只保留 `scheme://host:port/***`）。
- **资源（实测）**：2 路 1080p30 @ 4.5 Mbps 并发时，进程 CPU ≈ **11.6%**（约 5.8%/*路*）一核，
  RSS 平稳在 ~166 MB（不随推流线性增长）；空闲基线 0.4%。无子进程，`idleTimeout=30s` 无画面自动收尾。
- **不做录像**：需要时在浏览器侧同时 `MediaRecorder` 落本地文件（服务端零成本）。

---

## 9. 验收记录

| 日期 | 项 | 结果 |
|---|---|---|
| 2026-12-08 | `./gradlew test`（本机 JDK 25 + toolchain 自动下载 17） | 通过（含 36 个 `:live` 用例：AMF0/chunk/FLV/URL 白名单/假 RTMP 服务器端到端/路由鉴权/nonce 单次） |
| 2026-12-08 | 本地 `installDist` + `WEBMC_STREAM_TOKEN=devtoken` | `/api/health` 含 `live`；`/live/api/providers` 无令牌 401、有令牌 200；`/play` 含 `id="live"` |
| 2026-12-08 | **真实媒体端到端**（webmc → RTMP → FFmpeg 8.1 收流） | 用 `ffmpeg -listen 1 -i rtmp://127.0.0.1:19350/live/key -c copy out.flv` 当真实 RTMP 服务端，推 3 秒 H.264+AAC（236 个 FLV tag，321,907 B）：会话进入 `live`，`bytesSent` 318,354，收流文件 `ffprobe` 确认为 `h264 320x180` + `aac 48000Hz`，字节数与源 FLV 一致 |
| 待补 | 真机 B 站 / YouTube 各 10 分钟 | 需要维护者提供串流密钥，且确认 VPS 出站 1935/443 未被限制 |
| 待补 | 2 路 1080p30 并发 CPU/RSS | 目标：CPU <5%、RSS <200 MB |
| 2026-12-08 | **同源 iframe 的 WebGL2 canvas 直采（Phase 2 前置 spike）** | 无头 Edge + CDP：`/play` 里同源 iframe 的 canvas 可跨文档拿到；`captureStream(30)` 返回 1 条轨道（1280×720@30），2.5 秒收到 41 帧 |
| 2026-12-08 | **浏览器端到端（canvas 模式，无弹框）** | `scripts/live-smoke/e2e.mjs` 驱动无头 Edge：点「直播」→ 选「游戏画面」→ 推 18 秒，`debug.state=live`、`bytes=229786`；FFmpeg 收流文件 `ffprobe` = `h264 1280x720`；期间修掉一个真机才能暴露的 FLV 封装 bug（缺 `PreviousTagSize` 导致 tag 错位） |

> 未做真机推流前，握手实现只覆盖 **simple handshake**（nginx-rtmp / YouTube 常用）。
> 若某平台要求 FP9 digest 握手，会在 `RtmpClient.connectAndPublish()` 报握手失败，届时在
> `rtmp/RtmpHandshake.kt` 补 digest 分支（约 100 行）即可，不影响其它层。

### 本地复现端到端（不需要平台密钥）

一键脚本：`scripts/live-smoke/`（假客户端 + 无头浏览器 CDP 驱动 + ffmpeg 收流），
用法见该目录的 README。手动版本：

```bash
# 1. 用 ffmpeg 当真实 RTMP 服务端（收流到文件）
ffmpeg -hide_banner -loglevel warning -listen 1 \
  -i rtmp://127.0.0.1:19350/live/testkey -c copy -y /tmp/out.flv

# 2. 起 webmc（允许本地目标）
WEBMC_STREAM_TOKEN=devtoken WEBMC_STREAM_ALLOWED_HOSTS=127.0.0.1 ./gradlew run

# 3. 无头浏览器点一次「直播」（canvas 模式）
node scripts/live-smoke/e2e.mjs \
  --url 'http://127.0.0.1:8300/play?version=26.3&token=devtoken' \
  --key 'rtmp://127.0.0.1:19350/live/testkey' --mode canvas
```

这条链路已验证到「FFmpeg 的 RTMP 实现能完整接收并解出 H.264/AAC」，即协议层正确；
剩下的变量只有平台的鉴权与网络。

---

## 10. 明确不做的 / backlog

| 项 | 决定 | 理由 |
|---|---|---|
| 服务端录像落 `/data/recordings` | **不做** | 磁盘与清理策略未定，且平台侧本来就有回放；需要录制时在浏览器侧同时 `MediaRecorder` 落本地文件，服务端零成本（backlog） |
| 服务端转码兜底 | **不做** | 与「算力在客户端」冲突；太老的浏览器直接提示换 Chrome/Edge |
| Phase 2：canvas 直采（免「选择标签页」弹框） | **已完成** | `captureCanvasStream()` + 弹窗新增「采集方式」；无弹框、无声音；音频仍需标签页模式（浏览器唯一途径，不注入客户端脚本） |
| 平台扩充（斗鱼/虎牙/Twitch/Kick） | **不做**（维护者决定） | 先把 B 站 / YouTube 做稳；新增平台仍只需在 `ProviderCatalog` 加一条记录 |
| 高阶选项：WHIP/WebRTC 低延迟、组件发布到 Maven | 待做 | `publishToMavenLocal` 已可用；WHIP 需要平台支持或自建中转 |

### 资源实测（2026-12-08，Windows 11 / JDK 25 / 2 vCPU 开发机）

| 场景 | 进程 CPU（单核百分比） | RSS |
|---|---|---|
| 空闲（无推流） | 0.4% | ~145 MB |
| 2 路 canvas 直采（无头 Edge，静态画面 ~10 kbps） | 3.3% 合计 | 145 → 147 MB |
| **2 路 1080p30 @ 4.5 Mbps**（真实码率，总 9 Mbps） | **11.6% 合计（约 5.8%/路）** | 大致平稳 ~166 MB |

> 测法：`ffmpeg -listen 1` 收流 + 预编码 FLV 按时间戳推送 + `Get-Process.CPU` 采样 20 秒。
> 本轮据此做了一次热路径优化（`FlvTag` 改成 `data/offset/size` 视图，去掉每个 tag 的 `copyOfRange`），
> 同一场景从 25.9% 降到 11.6%。剩余开销主要是 WebSocket/RTMP 的字节搬运与 JVM GC。
