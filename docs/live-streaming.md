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

| 采集模式 | 弹窗 | 视频范围 | 声音 | 适用 |
|---|---|---|---|---|
| **游戏画面 + 声音（hybrid，默认）** | 一次系统选择框（只取音频） | **只含游戏 canvas** | ✅ | 推荐：观众只看到游戏，声音来自标签页 |
| 游戏画面（canvas） | 无 | 只含游戏 canvas | ❌ | 不想被录屏指示器 / 选择框打扰 |
| 整个标签页（tab） | 一次系统选择框 | 整个标签页（含工具栏、浏览器边框） | ✅ | 需要把工具栏一起播出去时 |

- 三种模式都不修改客户端 HTML（不注入任何脚本）：canvas 直采只是读同源 iframe 里已有的 `<canvas>`。
- **hybrid** 的做法：画面走 canvas，声音走 `getDisplayMedia` 的音频轨（拿完就停掉它的视频轨），
  因此视频里只有游戏区域；代价是仍需一次系统选择框（浏览器不允许无授权取标签页音频）。
- canvas / hybrid 要求 iframe 同源（本服务默认如此）；嵌在其它站点且跨源时会提示改用标签页模式。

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

### 5.0 凭据怎么拿（B 站 / YouTube）

两家的「串流密钥」都是**一次性的开播凭据**：不要 commit、不要贴进 issue；webmc 只在内存里用一次，不落盘、不写日志。

| | B 站 | YouTube |
|---|---|---|
| 入口 | <https://link.bilibili.com/p/center/index#/my-room/start-live>（直播中心 → 我的直播间 → 开播设置） | YouTube Studio → 右上角「创建」→「开始直播」→ 右侧「串流」 |
| 前置条件 | 账号实名认证 + 开通直播（手机绑定）；无需粉丝量 | 频道开启直播功能（通常需 **24 小时**冷却 + 手机验证）；无封禁记录 |
| 需要的字段 | 「推流地址」+「串流密钥」——**只把串流密钥**填进 webmc（形如 `?streamname=live_xxx&key=yyy&schedule=rtmp&pflag=1`） | 「串流密钥」（Stream key，一长串字母数字） |
| 服务端拼成的地址 | `rtmp://live-push.bilivideo.com/live-bvc/<你的密钥>` | `rtmps://a.rtmps.youtube.com/live2/<你的密钥>` |
| 有效期 | 每次在开播设置里保存/重开播会变；关播后旧密钥可能失效 | 长期有效直到在 Studio 里「重置」 |
| 画质上限 | 1080p **30fps**，码率 ≤ 8000 kbps（建议 4000–6000） | 1080p30/60，建议 ≤ 9000 kbps |
| 协议 | 只收 RTMP（不支持 RTMPS） | 优先 RTMPS（443），也接受 RTMP |

如果 B 站给你的推流地址主机不是 `live-push.bilivideo.com`（带地域前缀等），改用「自定义 RTMP」整段粘完整地址，
并把该主机加进 `WEBMC_STREAM_ALLOWED_HOSTS`。

B 站补充：拿密钥后要**在直播中心点「开始直播」**（分区/标题）才算开播；推流成功后直播间会自动出现预览，
一般 5–15 秒出画面。若提示「推流失败」，先查 ① 密钥是否整段粘贴（含开头的 `?`）、② 是否已点开始直播、③ 是否被限流。

YouTube 补充：创建直播时选「串流」而不是「网络摄像头」；「直播设置」里能看到延迟选项（低延迟 ≈ 几秒）。
推流开始后 Studio 顶部会显示「已连接」，10–30 秒后进入 `LIVE`。

### 5.1 B 站

1. 直播中心 → **我的直播间 → 开播设置**，选择分区/标题并点「开始直播」；
2. 页面下方的 **推流地址** + **串流密钥**：串流密钥形如 `?streamname=live_xxx&key=yyy&schedule=rtmp&pflag=1`；
3. 在 webmc 弹窗里选「哔哩哔哩直播」，把**串流密钥整段**粘进去（含开头的 `?`）；
4. 建议 1080p30 / 4000–6000 kbps。B 站**只收 RTMP**，不接受 RTMPS。

### 5.2 YouTube

新版 Studio 的用词容易误会，对照如下：

| Studio 界面上的名字 | 实际是什么 | 要不要填进 webmc |
|---|---|---|
| **直播码**（顶部下拉框 `Default (RTMP …)` + 复制按钮） | **就是串流密钥（Stream key）**，不再明文显示 | ✅ **只填这个** |
| 直播网址 `rtmp://a.rtmp.youtube.com/live2` | 推流服务器地址 | ❌ 不用填（服务端已内置） |
| 备用服务器网址 `rtmp://b.rtmp.youtube.com/live2?backup=1` | 备用入口 | ❌ 不用填 |

取密钥的步骤：

1. YouTube Studio → **创建 → 开始直播**（选「串流」）；
2. 顶部「直播码」下拉里选中一个（如 `Default (RTMP)`）；没有就点下拉里的 **「新建直播码 / 新建串流密钥」**；
3. 点「直播码」**右侧的复制图标**（刷新按钮右边那个叠方块按钮）→ 剪贴板里就是完整密钥，
   形如 `abcd-1234-efgh-5678`（4 组）；
4. 粘到 webmc 弹窗的「串流密钥」里，平台选「YouTube 直播」；
5. 服务端会拼成 `rtmps://a.rtmps.youtube.com/live2/<key>`（443，RTMPS）。

> 新版 Studio 不再显示明文密钥，只能复制；想换一把就点「新建直播码」，旧的可删除。
> 直播设置里的「视频流延迟」选**低延迟**即可（平台侧延迟，不影响推流参数）。

YouTube 官方建议码率（Studio 会实时提示“目标值”）：

| 分辨率 | 帧率 | 建议码率 |
|---|---|---|
| 720p | 30 | 2500 kbps |
| 720p | 60 | 3500–5000 kbps |
| 1080p | 30 | 4500–9000 kbps（Studio 常提示 ~6800） |
| 1080p | 60 | 4500–9000 kbps |

弹窗里的码率会按分辨率自动给默认值（1080p → 6000，720p → 2500），可手动改。

> **实测（2026-12-08）**：用**故意错误的密钥**直连 YouTube，服务端能完成 TLS、simple handshake、
> `connect` 与 `createStream`（均收到 `_result`），随后在 `publish` 后被对端关闭——这是 YouTube 对无效/过期
> 密钥的典型行为，说明协议层兼容。用户看到的文案已改为
> 「平台在发布阶段关闭了连接，常见原因是串流密钥无效或已过期、或账号尚未开启直播」。
>
> 另外注意：本机若开了 `HTTP_PROXY`/`HTTPS_PROXY`（如 Clash），`curl`/`ffmpeg` 会走代理而失败，
> 但 Java 不读这两个环境变量——对比测试时容易误判成「平台问题」。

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

### 资源实测（2026-12-08，Windows 11 / JDK 25 / 2 vCPU 开发机）

| 场景 | 进程 CPU（单核百分比） | RSS |
|---|---|---|
| 空闲（无推流） | 0.4% | ~145 MB |
| 2 路 canvas 直采（无头 Edge，静态画面 ~10 kbps） | 3.3% 合计 | 145 → 147 MB |
| **2 路 1080p30 @ 4.5 Mbps**（真实码率，总 9 Mbps） | **11.6% 合计（约 5.8%/路）** | 大致平稳 ~166 MB |

> 测法：`ffmpeg -listen 1` 收流 + 预编码 FLV 按时间戳推送 + `Get-Process.CPU` 采样 20 秒。
> 本轮据此做了一次热路径优化（`FlvTag` 改成 `data/offset/size` 视图，去掉每个 tag 的 `copyOfRange`），
> 同一场景从 25.9% 降到 11.6%。剩余开销主要是 WebSocket/RTMP 的字节搬运与 JVM GC。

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

### 真机音频验收（浏览器采集，10 分钟）

音频只能靠浏览器 `getDisplayMedia`（标签页模式）拿到；canvas 直采模式**没有声音**。
所以这一步必须用**真浏览器 + 人工点击**，无头浏览器测不了选择框。

前置：`127.0.0.1` 本身就是安全上下文，本地验收**不需要 HTTPS**；用 Chrome / Edge（Firefox 的 WebCodecs 支持不完整）。

```bash
# 1) 真实客户端（不随仓库分发）：把官方 26.3 单文件放到数据目录
mkdir -p webmc-data/versions/26.3
#    webmc-data/versions/26.3/client.html  ← 官方 26.3 HTML

# 2) 起 webmc（本地允许推流）
WEBMC_DATA_DIR=webmc-data/versions \
WEBMC_CACHE_DIR=/tmp/webmc-cache \
WEBMC_STREAM_TOKEN=devtoken \
WEBMC_STREAM_ALLOWED_HOSTS=127.0.0.1 \
./build/install/orzmc-webmc/bin/orzmc-webmc

# 3) 起 ffmpeg 收流（直接落盘，用来判断有没有声音）
ffmpeg -hide_banner -loglevel warning -listen 1 \
  -i rtmp://127.0.0.1:19350/live/testkey -c copy -y /tmp/audio-check.flv
```

操作步骤：

1. 浏览器打开 `http://127.0.0.1:8300/play?version=26.3&token=devtoken`，等客户端进主界面；
2. 点右上角「直播」→ **采集方式 = 标签页**（默认）→ 平台 = 自定义 RTMP →
   推流地址填 `rtmp://127.0.0.1:19350/live/testkey` → 勾选 **「采集游戏声音」** → 开始直播；
3. 系统弹框里选 **「这个标签页 / This Tab」**，并**勾上「同时分享标签页音频」**（Chrome/Edge 的标签页页签才有这个勾选；
   选「窗口」或「整个屏幕」时音频选项会变成「系统音频」，只有整屏才有）；
4. 进单人世界，走到有声音的地方（BGM、脚步、放方块），保持 **15–30 秒**；
5. 点右上角「停止」或系统条的「停止共享」，然后验收：

```bash
# 必须能看到 aac 音频流
ffprobe -hide_banner -loglevel error \
  -show_entries stream=codec_name,channels,sample_rate -of compact /tmp/audio-check.flv
# 期望两行：video|h264|... 和 audio|aac|48000|2 附近

# 人耳确认
ffplay -autoexit /tmp/audio-check.flv
```

失败对照：

| 现象 | 原因 / 处理 |
|---|---|
| ffprobe 只有 `h264` | 弹窗里没勾「采集游戏声音」，或系统框里没勾「分享标签页音频」 |
| 系统框里音频选项是灰的 | 选的是「窗口/整个屏幕」；改选「标签页」 |
| 有音轨但是静音 | 客户端/系统被静音；浏览器标签页右键「取消静音」；游戏内音量设置 |
| 首次没有声音、点一下才有 | `AudioContext` 需要用户交互才能启动；点一下画面即可 |
| 声音断续/延迟大 | 码率过高或上行不稳；降到 720p30 / 2500 kbps 再看 |

> 推流中可以在控制台执行 `__webmcLiveDebug()` 看 `state / bytes / kbps / dropped`；
> 服务端 `GET /api/health` 的 `live.sessions` 也能看到当前会话统计。

```bash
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


## 11. 局域网访问（调试用）

**根目录服务本身默认就监听全部网卡**：`WEBMC_HOST` 缺省 `0.0.0.0`。只在本机推流时建议显式绑回环（更安全，
局域网也访问不到），浏览器照旧用 `http://127.0.0.1:8300`（localhost 算安全上下文，声音可用）：

```bash
WEBMC_HOST=127.0.0.1 ./build/install/orzmc-webmc/bin/orzmc-webmc

netstat -ano | grep :8300   # 0.0.0.0:8300（默认）或 127.0.0.1:8300（显式绑回环）
# 注意：Ktor 启动日志会打印 "Responding at http://127.0.0.1:8300"，那只是日志，不代表绑定地址
```

需要放行端口（Windows，管理员 PowerShell；仅对专用网络生效）：

```powershell
New-NetFirewallRule -DisplayName "OrzWebMC 8300" -Direction Inbound `
  -Protocol TCP -LocalPort 8300 -Action Allow -Profile Private
```

然后别的机器访问 `http://<局域网IP>:8300/play?version=26.3&token=…`。

两个坑：

1. **Docker 部署**：`docker-compose.yml` 默认 `"127.0.0.1:8300:8300"`（本机用，最安全）；
   局域网访问改成 `"8300:8300"` 并在防火墙放行 8300。
2. **音频模式在局域网 HTTP 下不可用**：`getDisplayMedia` 需要安全上下文（`localhost` 或 HTTPS）。
   用 `http://192.168.x.x:8300` 打开时，弹窗会提示并只允许「游戏画面」模式（无声音）。
   要局域网里也能带声音，用 Caddy + 内网证书（或 `mkcert`）套一层 HTTPS。

---

## 12. 常见问题：拿不到 B 站推流码

**推流码不是独立申请的**：它只出现在「直播中心 → 开播设置」里，前提是账号已经拿到**开播权限**。
页面提示的「粉丝数 ≥ 5000」是**你这个账号当前分区/身份的开播门槛**（常见于游戏区的主播认证），
不同分区、不同账号状态（新号 / 未实名 / 有违规记录 / 公会主播）看到的要求不一样，**以页面提示为准**。

自查顺序：

1. 打开 <https://link.bilibili.com/p/center/index#/my-room/start-live>，看具体红字提示；
2. **实名认证** + 绑定手机（「个人中心 → 账号安全」）；
3. 若提示要「主播认证 / 游戏主播认证」，按入口提交（粉丝数是这类认证的条件之一）；
4. 达不到就**无法绕过**——不要相信"代开播/买粉丝"（有封号风险，密钥也会被第三方掌握）；
5. 走「直播客服」确认你的分区是否真的要求 5000 粉、是否有豁免/活动通道。

### 不等 B 站权限，也能把链路验完

| 办法 | 能验证什么 | 成本 |
|---|---|---|
| 本地 `ffmpeg -listen 1` 收流 | 采集/编码/FLV/WS/RTMP 全链路、音画是否正常 | 0（已给命令） |
| 自建 nginx-rtmp / MediaMTX，用 `custom` 推送 | **B 站同款 RTMP 语义**（`app` + `?streamname=&key=` 形式的推流名） | 一个容器/二进制 |
| YouTube 直播 | 真实平台鉴权、RTMPS、长时间稳定性 | 需频道验证（通常 24h + 手机验证），无粉丝门槛 |

自建 nginx-rtmp 时，把推流地址写成 B 站那种形态就能覆盖同样的解析路径：

```bash
# 目标地址（custom 平台）
rtmp://127.0.0.1:1935/live-bvc/?streamname=live_123&key=demo
# 记得把 127.0.0.1 加进 WEBMC_STREAM_ALLOWED_HOSTS
```

这条路径与 `bilibili` 平台的 URL 模板完全同构（`rtmp://host/live-bvc/{key}`），
所以能验证「带 `?` 的串流密钥是否正确拼进 RTMP 的 publish 名」——这正是 B 站最容易踩的坑。

---

## 13. 画面不清晰怎么排查

先看**实际编码参数**（推流中右上角浮标会显示 `720p · 0:12 · 2500 kbps`，或控制台 `__webmcLiveDebug().encode`）：

```js
__webmcLiveDebug().encode
// { codec: 'avc1.4d401f', width: 1280, height: 720, bitrate: 2500000 }
```

按顺序排查：

| 现象 | 原因 | 处理 |
|---|---|---|
| `encode.height` 只有 720p | 浏览器视口不够高（最大化窗口时 4K 屏只剩 ~1920×825） | 按 **F11** 或点工具栏「全屏」（现在会请求整页全屏）→ 视口到 1080 就自动升档；`__webmcLiveDebug().source.canvas` 看源尺寸 |
| `encode.bitrate` 偏低 | 选的分辨率档位对应低码率 | 服务端会按「实际分辨率 + 帧率」把码率收敛到平台建议值；1080p30 目标是 6000 kbps |
| YouTube 提示「高于建议值」 | 推的码率超过它按你**实际分辨率**给出的目标 | 不用管，或把码率下拉调低；超过目标不会更清晰，只会浪费上行 |
| 有声音但画面糊、动作拖尾 | 码率不够 / 软编 | 1080p30 用 6000 kbps；确认 `chrome://gpu` 里 *Video Encode* 是 Hardware accelerated |
| 播放器里就是糊 | YouTube 播放器自动选了 720p | 播放器右下角齿轮手动选 1080p |
| 60fps 反而更糊 | 60fps 需要更多码率 | 1080p60 目标 8000 kbps；上行不够就退回 30fps |

参考（YouTube Live 官方编码器设置表）：

| 分辨率 | 30fps | 60fps |
|---|---|---|
| 1080p | 3000–6000 kbps | 4500–9000 kbps |
| 720p | 1500–4000 kbps | 2250–6000 kbps |
| 480p | 500–2000 kbps | — |

音频固定 AAC 128 kbps；关键帧间隔 2 秒（我们已按此编码）。

---

## 14. 自动档位（不再让用户选）

弹窗里只剩三项：**平台 / 串流密钥 / 采集方式**。分辨率、帧率、码率由服务端 + 前端自动决定：

1. **按当前画面尺寸取标准档**：2160 → 1440 → 1080 → 720 → 480（向下取整），宽度按比例并封顶 1920；
2. **帧率固定 30**（60fps 需要双倍码率与编码余量，默认不冒险）；
3. **码率取平台建议值**（YouTube：1080p30 → 6000、720p30 → 2500、480p → 1500），并夹在官方区间内。

弹窗里会显示一行只读摘要，例如：

```
1080p · 30fps · 6.0 Mbps · 画面 1920×1010
```

### 14.1 分辨率 = 游戏 canvas 尺寸（2026-12-09 实测，真实客户端）

Eaglercraft 26.3（TeaVM / WASM-GC）的 canvas 尺寸是：

```
canvas.width  = iframe 视口宽 × min(devicePixelRatio, maxPixelRatio)
canvas.height = iframe 视口高 × min(devicePixelRatio, maxPixelRatio)
```

实测（真实客户端）：DPR=2 / maxPixelRatio=1.5 时，视口 1920×1000 → canvas 2880×1500；
DPR=1 时 canvas 就等于视口。**全屏切换、窗口缩放都会让它跟着变**，我们的编码档位每 3 秒跟着重配。

所以「全屏了还推 720p」的真正原因是**浏览器视口不够高**：4K 屏 200% 缩放 + 浏览器窗口最大化时，
标签栏 / 屏幕共享提示条 / 任务栏会吃掉二三百像素，视口往往只剩 **1920×825**：

| 视口 | canvas | 取档 | 画面比例 |
|---|---|---|---|
| 1920×825（最大化窗口） | 1920×825 | **720p**（825 < 864） | 2.33:1 → 平台播放器上下有黑边 |
| 1920×1080（真全屏 / F11） | 1920×1080 | **1080p** | 16:9 → 铺满播放器 |

取档规则是「按源高度就近往上贴一档」：源高度达到上一档的 80% 就按上一档推
（1010/1080 ≈ 0.94 → 1080p；825/1080 ≈ 0.76 → 保持 720p）。

**工具栏「全屏」现在会同时请求整页全屏**（Fullscreen API → 相当于 F11），
所以点它之后视口就是整块屏幕，档位和比例都会立刻正确。

另外两点便利：

- **canvas 直采模式点「开始直播」时会顺手请求整页全屏**（还在点击手势里，浏览器才允许）；
- **带系统选择框的模式（游戏画面 + 声音 / 整个标签页）不预先全屏**：浏览器的「允许共享此标签页」弹框
  会把页面踢出全屏，预先前全屏只会造成「先 1080p、确认后掉 720p」的闪跳。
  这类模式在开播后由右上角悬浮条上的 **「全屏」按钮** 一键补上（点击手势才能进全屏）；
- 浏览器顶部那条「正在与 … 共享此标签页」是 Chrome 自己画的，页面无法移除；
  但真全屏后它只占几十像素，视口仍在 1030 以上，按就近升档仍是 1080p。
- 若全屏被浏览器拒绝（各平台策略不同），控制台会打印 `[webmc-live] fullscreen denied: …`，
  直播悬浮条（右上角 `720p · 0:12 · 2500 kbps`）的悬停提示也会说明「按 F11 可升到 1080p」。

> 排查踩过的坑：`scripts/live-smoke` 里的**假客户端** canvas 写死 `1280×720`，拿它测分辨率会得出
> 「客户端只渲染 720p」的错误结论。分辨率相关的验证必须用 `webmc-data/versions` 里的真实客户端。

**不做强制放大**：源只有 720p 时不会替你推到 1080p——放大不增加任何细节，
只会白烧码率。想要更高档位就让画面本身变大（真全屏）。

### 14.3 整场固定分辨率（中途改会让平台花屏）

实测：推 1080p → 源变小自动重配成 720p 之后，**YouTube 播放端直接变成彩条 + 灰块的失步画面**，
整场直播废掉。原因是中途改分辨率 = 换 SPS/PPS + 关键帧，平台侧的转码链路不保证跟上。

所以现在：

| 时机 | 行为 |
|---|---|
| 开播时 | 按当时的源尺寸定档，整场不再改 |
| 推流中源变大/变小（进/退全屏、改窗口） | **不动编码器**，只挂一个「待重开」标记：悬浮条出现 **「用 1080p 重开」** 按钮，tooltip 说明原因 |
| 点「重开」 | 用内存里保存的密钥自动 `stop` → 等服务端释放旧会话（`maxSessionsPerIp`）→ 用新档位 `start` |
| 码率 | 仍然会自适应（调码率不影响解码器，平台允许） |

> 换分辨率只能「停一场、开一场」，这是平台限制，不是实现偷懒。

### 14.4 Esc 退出全屏 / 键盘焦点（2026-12-09）

- **Esc 无法拦截**：退出全屏是浏览器的保留行为，页面拿不到也拦不住。所以改成「退出全屏也不影响推流」：
  源比编码小时，帧会**等比缩放 + 黑边**画进固定尺寸的编码画布（以前是直接拉伸，画面会被压扁），
  编码器参数不变 → 流不断、不花屏，档位保持 1080p。实测：视口从 1536×864 缩到 1536×674 后，
  会话仍 `live`、`encode` 不变、字节继续增长，落地文件依旧是 `h264 1670×1080`。
- **悬浮条提示**：只有「源变大」才出现「用 1080p 重开」（升档才有意义）；变小就保持原档 + 黑边。
- **键盘焦点**：进/退全屏、开流、共享选择框都会把焦点抢到外层文档，游戏收不到按键。现在
  `fullscreenchange`、开流成功、点悬浮条按钮之后都会 `focusGame()` 把焦点交回 iframe。

### 推流中会自己调

| 触发 | 行为 |
|---|---|
| 游戏画面变大/变小（切全屏、改窗口） | 每 3 秒读一次 `track.getSettings()`；尺寸跨档就**重建编码器**（1080p 自动换 `avc1.640028` level 4.0）、重发 AVC 序列头、强制关键帧，码率同步换成新档建议值。8 秒内不重复调整，小抖动忽略 |
| 上行发不出去（`WebSocket.bufferedAmount > 2MB` 连续 3 次） | 码率按 20% 步长下调，但不低于官方区间下限 |
| 持续稳定 15 秒 | 码率按 10% 步长回升，直到建议值 |

编码出问题不会再打断整场直播：音频失败只关音频；视频编码器重建失败则保留原档继续推。

`.live-auto` 是这行摘要的样式；`__webmcLiveDebug().encode` 可随时查看实际 `{codec,width,height,bitrate}`。

---

## 15. 本地预览（Ctrl+Shift+L，纯前端）

调试/对比画质不需要平台密钥，也不需要服务端参与。

| 场景 | 快捷键行为 | 看到的内容 | 服务端开销 |
|---|---|---|---|
| 推流中 | 打开/关闭「编码后画质」预览 | 把 **已编码的 H.264** 用 `VideoDecoder` 解回来播放 —— 与观众看到的一致（码率低时能看到块效应） | 0（不新增请求） |
| 未推流 | 打开/关闭「仅采集」预览 | 直接预览同源 canvas（不编码、不建会话、不连 RTMP） | **0**（服务端完全不知情） |

**模式自动跟随推流状态**（`syncPreviewMode()`）：预览开着的时候开播 → 自动切到「编码后画质」并重建解码器；
停播（用户点停止、平台断开、推流异常）→ 自动切回「仅采集」**而不是关掉窗口**。
以前是开窗时定死模式、停播时直接 `hidePreview()`，所以必须来回按两次快捷键才能看到最新状态。

实现要点：

- 预览面板是一个**像普通窗口一样可拖动/缩放**的浮窗，默认停在右下角（560px 宽），
  显示 `分辨率 · fps · 目标码率 · 丢帧 · 显示比例`；
- **拖标题栏移动、拖四边/四角改大小**（8 个缩放手柄，贴内边缘，最小 280×170），
  位置与尺寸存 `localStorage: webmc.preview.geo`，下次打开沿用；超出视口会自动夹回来；
  双击标题栏回到默认位置（右下角）；
- **全屏看 1:1**（标题栏 `⤢`）：画面按可用空间等比放到最大，1080p 画面 + 1080p 屏幕时就是原始像素，
  状态栏会显示 `显示 1:1` 或 `显示 86%`（知道自己看的是缩放后的）；Esc 退出并还原浮窗尺寸；
- **点击画面冻结**（状态栏出现 `已冻结`）：方便逐帧看块效应/糊边，再点继续；
- 快捷键同时挂在顶层页面和游戏 iframe 上（焦点在游戏里也能触发）；
- 编码预览复用编码器输出（`decoderConfig` 会被记住，切档后自动重建解码器）；
- 解码/渲染失败只关预览，**绝不影响推流**；
- 「仅采集」模式必须从 `<video>`（`canvas.captureStream()`）取帧：WebGL canvas 未开 `preserveDrawingBuffer` 时直接 `drawImage(canvas)` 会是黑屏。

自动化断言：

```bash
node scripts/live-smoke/e2e.mjs --url … --key … --mode canvas --preview
# 输出里的 preview.nonBlank > 0 且 visible=true 才算过（--preview 会把它计入 ok）
```

> 注意：`整个标签页` 模式下列表里的预览面板会出现在直播画面里（观众能看到缩略图）；用「游戏画面 + 声音」或「游戏画面」模式时不会。

### 本地预览的自动验收（2026-12-09，无头 Edge）

| 检查 | 方法 | 结果 |
|---|---|---|
| 预览内容 = 实际推出去的画面 | 冻结假客户端颜色后，同一时刻比较「页面截图里的游戏区域」与「预览 canvas」平均色 | 屏幕 `(129,74,150)` vs 预览 `(130,69,153)`（压缩容差内） |
| 主链路不受影响 | 同一场推流分三段采样：未开预览 / 开预览 / 关闭预览 | `dropped` 全为 0；字节速率 6826 →（开预览）5002 →（关预览）**6808** B/s |

> 「开预览」期间速率下降是**无头浏览器软渲染**的 CPU 争用（解码+绘制抢渲染线程）；
> 关掉预览后立刻回到基线（差 0.3%），说明预览不污染主链路。真机硬编下这个差可忽略。

### 预览尺寸与画质判断（2026-12-09）

默认浮窗（560px）只够看「有没有画面」，判断清晰度要放大：

| 操作 | 效果 |
|---|---|
| 拖标题栏 | 移动窗口（位置会记住） |
| 拖任意一边 / 角 | 缩放窗口（最小 280×170，跨到最小尺寸时对面边钉住不动） |
| **按住 Shift 拖边/角** | **等比缩放**（以按下时窗口的长宽比为基准；角手柄取位移大的轴驱动，边手柄另一端保持中心不动，缩到最小仍不变形） |
| 拖画面 / 状态栏 | 同样能移动窗口（不用非得抓标题栏） |
| 双击标题栏 | 回到默认位置（右下角、默认大小） |
| 点标题栏 `⤢` | 铺满屏幕，画面等比放到最大（1080p 素材在 1080p 屏幕上即 1:1） |
| 点画面 | 冻结当前帧（`已冻结`），逐帧看块效应/糊边 |
| Esc | 退出全屏，还原之前的浮窗尺寸 |

状态栏的 `显示 44% / 70% / 1:1` 是当前缩放比：**只有接近 1:1 才是真实像素**，
百分比小的时候看起来的「糊」有相当一部分是缩放造成的，不代表编码质量。

交互实现（`live.js`）：

| 部分 | 做法 |
|---|---|
| 手势入口 | 标题栏 / 状态栏 → 移动；画面区 → 移动 + 点击冻结；8 个边框手柄 → 缩放 |
| **指针捕获** | `setPointerCapture()`：指针划过游戏 iframe（另一个文档）时事件仍回到捕获元素。**这是"拖快了就失效"的根因** —— 之前监听 `window.pointermove`，指针一进 iframe 事件就断了 |
| 移动 | 拖动期间**只改 `transform: translate3d()`**（合成层，一次布局都不做），松手才把位移提交成 `left/top` |
| 缩放 | 每个 `pointermove` 直接写样式（pointermove 本身已按帧合并，不再套 rAF，否则掉帧时更不跟手）；面板尺寸减掉缓存的「标题栏+状态栏」高度直接算出画面区尺寸，不读布局 |
| 等比缩放 | `ev.shiftKey` 传给 `previewResizeGeo(d, dx, dy, shift)`：按 `d.base` 的宽高比换算另一维；角手柄用 `|dx| >= |dy|` 决定驱动轴，边手柄把未驱动方向居中；最小尺寸按比例一起收（`w = max(MIN_W, MIN_H × ratio)`），否则比例会被 clip 拉坏 |
| 拖动期性能 | 加 `.moving/.resizing` 关掉 `backdrop-filter`（大面积模糊重绘是掉帧主因），底色换成纯色 |
| 点击 vs 拖动 | 位移 < 3px 视为点击（画面区 → 冻结/继续），否则视为拖动 |
| 画面 | `.live-preview-stage` 用 flex 撑满剩余空间，canvas 由 `fitPreviewCanvas()` 按 `min(宽比, 高比)` 居中摆放（多余空间留黑边），比例永不拉伸 |
| 全屏 | 优先 Fullscreen API，失败退化成 `.max`（铺满窗口）；进入前先清掉内联几何，退出后按存的 geo 还原 |
| 兜底 | `lostpointercapture` / `pointercancel` / `window.blur` 都会结束手势并复位（避免 transform 残留） |
| 模式同步 | `syncPreviewMode()` 挂在「`live` 对象建立后」和 `stop()` 两处；预览隐藏时不做任何事；切 `raw` 失败（找不到 canvas）则收起窗口 |

---

## 16. 多平台同播（服务端扇出）

一条流同时推到 **B 站 + YouTube**：客户端**只采集/编码一次、只发一条 WebSocket**，
服务端为每个平台各开一条 RTMP，把同一份 FLV tag 复制过去。

| 位置 | 行为 |
|---|---|
| 弹窗 | 「平台」选主平台，「同时推到第二个平台（可选）」选副平台并填它的串流密钥；下拉里会排除主平台（同一平台不支持双路） |
| 自动档位 | 取两个平台的**交集**（B 站 30fps 上限 + YouTube 60fps → 30；分辨率/码率同理），摘要显示 `按 A + B 建议` |
| 接口 | `POST /live/api/sessions` 支持 `targets: [{provider,key}, …]`（为空时回落到旧的 `provider`+`key`） |
| 连接 | 各目标**并发**连接，最多等 8 秒；全部失败才报错，部分成功照常开播 |
| 运行期 | 某个目标写失败只把它标记为断开（`targets[].connected=false` + `error`），其它目标继续推 |
| 统计 | WS 每秒推送与 `GET /live/api/sessions` 都会带 `targets: [{provider,target,connected,error}]` |

时序上还有个关键点：**平台连接成功后才通知前端开始发数据**（WS 文本帧 `{"type":"ready"}`），
避免连接期间把缓冲撑满（多目标时更容易触发「推流缓冲已满」）。

### 资源与限制

- 客户端：编码/上行 **不增加**（服务端扇出）；
- 服务端：每多一个目标多一条 TCP + 一次字节拷贝，1080p30 每路约 5.8% 单核（实测），内存 + 几 MB；
- **出站带宽 ×N**，这是多平台同播真正的成本；
- 配置：`maxTargetsPerSession`（默认 2，`WEBMC_STREAM_MAX_TARGETS` 可调）。

### 验收（2026-12-09）

| 场景 | 结果 |
|---|---|
| 两个本地 RTMP 目标（同一条流） | 两边各收到 **321,907 B**，`ffprobe` 均为 `h264 + aac`，统计里两个 `connected=true` |
| YouTube 假密钥 + 本地目标 | 会话 `live`，本地目标收到 1.5 MB；YouTube 目标 `connected=false`，错误为「平台在发布阶段关闭了连接…」 |
| 浏览器 UI（主 custom + 副 YouTube 假密钥） | 摘要显示 `按 自定义 RTMP(S) + YouTube 直播 建议`，推流正常，副平台失败不影响主平台 |
