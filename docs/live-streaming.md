# 直播推流（`/play` 工具栏「直播」）

> **状态**：可用（2026-12-08，`webmc 0.2.0`）。服务端零转码；浏览器侧 WebCodecs 硬编 + FLV 封装。
> **定位**：把正在玩的 Eaglercraft 网页客户端推到 **B 站 / YouTube / X（Twitter）** 直播，算力留给客户端，服务端只搬字节。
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

| 步骤 | 弹窗 | 视频范围 | 声音 |
|---|---|---|---|
| 画面（固定） | 无 | **只含游戏 canvas**（同源 iframe 里已有的 `<canvas>`，不注入任何脚本） | — |
| 声音（可选，默认开） | 一次系统选择框（只取音频） | — | 取 `getDisplayMedia` 的音频轨，拿完立刻停掉它的视频轨 |

- 浏览器不允许无授权取标签页音频，所以**想要声音就必须过一次选择框**（选当前标签页并勾「分享标签页音频」）；
  不想被打扰就关掉「带上游戏声音」。
- 画面永远来自 canvas，所以观众只看到游戏区域，工具栏/浏览器边框永远不入镜；
  要求 iframe 同源（本服务默认如此）。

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

### 5.0 凭据怎么拿（B 站 / YouTube / X）

各家的「串流密钥」都是**一次性的开播凭据**：不要 commit、不要贴进 issue；webmc 只在内存里用一次，不落盘、不写日志。

| | B 站 | YouTube | X（Twitter） |
|---|---|---|---|
| 入口 | <https://link.bilibili.com/p/center/index#/my-room/start-live>（直播中心 → 我的直播间 → 开播设置） | YouTube Studio → 右上角「创建」→「开始直播」→ 右侧「串流」 | <https://x.com/i/live-studio/sources> →「管理源」→ 编码器设置 |
| 前置条件 | 账号实名认证 + 开通直播（手机绑定）；无需粉丝量 | 频道开启直播功能（通常需 **24 小时**冷却 + 手机验证）；无封禁记录 | 账号已开通直播权限（部分账号需申请；企业号通常可用） |
| 需要的字段 | 「推流地址」+「串流密钥」——**只把串流密钥**填进 webmc（形如 `?streamname=live_xxx&key=yyy&schedule=rtmp&pflag=1`） | 「串流密钥」（Stream key，一长串字母数字） | **「串流码」**（Stream key）+ 顶部 RTMPS 地址。**只填串流码**即可，也可整段粘地址 |
| 服务端拼成的地址 | `rtmp://live-push.bilivideo.com/live-bvc/<你的密钥>` | `rtmps://a.rtmps.youtube.com/live2/<你的密钥>` | 只填串流码时拼 `rtmps://b.live.x.com/x/<串流码>`；粘完整地址则原样使用 |
| 有效期 | 每次在开播设置里保存/重开播会变；关播后旧密钥可能失效 | 长期有效直到在 Studio 里「重置」 | 每次创建直播会变（X 的 key 跟着这场直播走） |
| 画质上限 | 1080p **30fps**，码率 ≤ 8000 kbps（建议 4000–6000） | 1080p30/60，建议 ≤ 9000 kbps | **1920×1080 / 30fps / 视频 9.0 Mbps / 音频 128 kbps**（X 面板上的推荐值，我们的默认就是这个） |
| 协议 | 只收 RTMP（不支持 RTMPS） | 优先 RTMPS（443），也接受 RTMP | **只收 RTMPS（443）** |

如果 B 站给你的推流地址主机不是 `live-push.bilivideo.com`（带地域前缀等），改用「自定义 RTMP」整段粘完整地址，
并把该主机加进 `WEBMC_STREAM_ALLOWED_HOSTS`。

B 站补充：拿密钥后要**在直播中心点「开始直播」**（分区/标题）才算开播；推流成功后直播间会自动出现预览，
一般 5–15 秒出画面。若提示「推流失败」，先查 ① 密钥是否整段粘贴（含开头的 `?`）、② 是否已点开始直播、③ 是否被限流。

YouTube 补充：创建直播时选「串流」而不是「网络摄像头」；「直播设置」里能看到延迟选项（低延迟 ≈ 几秒）。
推流开始后 Studio 顶部会显示「已连接」，10–30 秒后进入 `LIVE`。

X 补充（2026-12 现行规则）：Live Studio 的「编码器设置」里给的是 **串流码 + `rtmps://b.live.x.com/x`** 两行，
等价于推流地址 `rtmps://b.live.x.com/x/<串流码>` —— 所以**只把串流码填进来**就够了（也可整段粘地址）。
X 只接受 **RTMPS（443）**，走 TLS。默认白名单已放行 `*.live.x.com`（含 a/b 等地区入口）与老入口
`*.twimg.com` / `live-api-s.twimg.com` / `*.pscp.tv`；换成别的主机时加进 `WEBMC_STREAM_ALLOWED_HOSTS`。
「管理源」里显示「编码器离线」是正常的 —— 那是 X 在等你的编码器连上来。开播后 10–20 秒出画面。

### 5.1 B 站

1. 直播中心 → **我的直播间 → 开播设置**，选择分区/标题并点「开始直播」；
2. 页面下方的 **推流地址** + **串流密钥**：串流密钥形如 `?streamname=live_xxx&key=yyy&schedule=rtmp&pflag=1`；
3. 在 webmc 弹窗里选「哔哩哔哩直播」，把**串流密钥整段**粘进去（含开头的 `?`）；
4. 建议 1080p30 / 4000–6000 kbps。B 站**只收 RTMP**，不接受 RTMPS。

### 5.2 YouTube

新版 Studio 的用词容易误会，对照如下：

| Studio 界面上的名字 | 实际是什么 | 要不要填进 webmc |
|---|---|---|
| **串流密钥 / 直播码**（右侧「串流」面板里的复制按钮） | **Stream key**，新版界面不再明文显示 | ✅ **只填这个** |
| 直播网址 `rtmp://a.rtmp.youtube.com/live2` | 推流服务器地址 | ❌ 不用填（服务端已内置） |
| 备用服务器网址 `rtmp://b.rtmp.youtube.com/live2?backup=1` | 备用入口 | ❌ 不用填 |

> ⚠️ 旧的「直播 → 直播设置」入口**已下线**，别再去那里找。

1. YouTube Studio → 右上 **「创建」→「开始直播」**（选「串流」）；
2. 右侧「串流」面板里就是 **「串流密钥」**（旧文案叫「直播码」）；没有就点下拉里的
   **「新建串流密钥 / 新建直播码」**；
3. 点密钥**右侧的复制图标** → 剪贴板里就是完整密钥，形如 `abcd-1234-efgh-5678`（4 组）；
4. 粘到 webmc 弹窗的「串流密钥」里，平台选「YouTube 直播」；
5. 服务端会拼成 `rtmps://a.rtmps.youtube.com/live2/<key>`（443，RTMPS）。

> 新版 Studio 不再显示明文密钥，只能复制；想换一把就点「新建串流密钥」，旧的可删除。
> 「视频流延迟」选**低延迟**即可（平台侧参数，不影响推流）。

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
| `WEBMC_LIVE_PROVIDERS` | 全部 | `bilibili,youtube,x,custom` 子集 |
| `WEBMC_STREAM_ALLOWED_HOSTS` | B 站 + YouTube + X | 目标主机白名单（防 SSRF），支持 `*.example.com` |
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

- **谁能推流**：只有持令牌的人。未配任何令牌时直播整体关闭，`/play` 不渲染按钮；`/play` 未携带有效令牌时，点击「直播」会先弹出凭据输入框，验证通过后才进入开播弹窗（凭据只存当前标签页会话）。同一 IP 默认 1 路、全局 2 路。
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
2. 点右上角「直播」→ 平台 = 自定义 RTMP → 推流地址填 `rtmp://127.0.0.1:19350/live/testkey`
   → 保持勾选 **「带上游戏声音」** → 开始直播；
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
| Phase 2：canvas 直采（画面固定走 canvas） | **已完成** | `captureCanvasStream()`；音频是可选项（勾「带上游戏声音」才弹选择框）。整页/标签页视频模式已移除（2026-12-09 简化） |
| 平台扩充（斗鱼/虎牙/Twitch/Kick） | **不做**（维护者决定） | 先把 B 站 / YouTube / X 做稳；新增平台仍只需在 `ProviderCatalog` 加一条记录 |
| **Phase 2：平台侧 7×24 保活**（YouTube API 重开播 / B 站自动开播 / 后台标签页保活 / 7 天 soak） | **暂缓（2026-12-09，维护者决定）** | Phase 1 自愈已让网络抖动不断播；这部分要凭据、要碰平台接口，风险高于收益。清单与做法见 §16.5.2，需要时照单推进 |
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

## 12.5 排障：诊断浮层（没有任何快捷键）

为了不和游戏抢键盘，**直播模块不注册任何快捷键**（早期的 Ctrl+Shift+L 预览、Ctrl+Alt+D 诊断都已删除）。
诊断信息一律从按钮打开：

- 直播中：右上角悬浮条 → **诊断**；
- 未开播：开播弹窗底部左侧 → **诊断**。

面板按「能定位问题」分组，**重复/恒定的信息都合并掉了**（2026-12-09 精简，行数 21 → 15）：

| 分组 | 行 | 能回答什么 |
|---|---|---|
| 画面来源 | `视口` `canvas` | 分辨率为什么不是 1080：视口小 / dpr / 窗口化 / canvas 与轨道不一致 |
| 编码 | `编码` `码率` `帧` `亮度` `上行` | 黑屏（亮度 0）、掉帧（入→出 差距、编码队列）、码率上不去（实测 vs 目标）、发不出去（待发/WS 缓冲） |
| ⚠ 按源 | （**只在不一致时出现**） | 中途改过窗口导致「实编码 ≠ 现在应推」 |
| 服务端 | `服务端` `JVM` `会话表` `队列` `日志` `⚠ 可疑` | 是否在漏资源（线程/fd/会话表是否归零、日志是否受控） |
| 事件 | `事件` | 最近 6 条浏览器侧事件（切后台/断线/重连） |
| 环境 | `UA` | 报 issue 时要的浏览器版本 |

合并/删除的（因为它们不指向任何判断）：

- 「屏幕可用区」→ 并进 `视口`（只在窗口化时有用）；
- `实编码` 与 `编码器` 两行里的 codec 重复 → 合成一行 `编码`；
- `丢帧率` 与 `视频链路` 重复（入帧/出片/丢帧各出现两次）→ 合成一行 `帧`；
- 「关键帧数」（固定每 2 秒 1 个，恒定）、「帧峰值」（平均值够用）、「码率区间」（静态配置）、
  「编码排队丢弃」（已含在丢帧% 里）、「悬浮条文案」（页面上直接看得到）→ 删除；
- 「指标更新时间」→ 并进 `服务端` 行。

右上角「复制」写剪贴板，方便贴到 issue。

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
| 60fps 反而更糊 | 60fps 需要更多码率 | 现在固定 1080p30（6000 kbps）；60fps 暂不开放 |

参考（YouTube Live 官方编码器设置表）：

| 分辨率 | 30fps | 60fps |
|---|---|---|
| 1080p | 3000–6000 kbps | 4500–9000 kbps |
| 720p | 1500–4000 kbps | 2250–6000 kbps |

（只用于「没有 1080p 硬件编码器」时的自动兜底，见 §14.1。）

音频固定 AAC 128 kbps；关键帧间隔 2 秒（我们已按此编码）。

---

## 14. 档位：固定 1080p（不再让用户选）

弹窗里只有三项：**平台（+ 可选第二平台）/ 串流密钥 / 带上游戏声音**。分辨率、帧率、码率自动决定：

1. **编码固定 1080p**（平台上限允许时）：主流平台都按 1080p 出画质档位。源比 1080 小就等比放大
   （细节不增加，但平台会给到 1080 档），源比 1080 大就等比缩小；
2. **编码尺寸固定 16:9（1920×1080 / 1280×720 / 854×480），与源比例无关**：
   平台只认标准分辨率。早期按源比例算宽度，全屏时推出了 **1670×1080** 这种怪尺寸
   （平台不按 1080 给档，画面还被上下补黑边）。现在源不是 16:9 就居中加黑边（OBS 的 base canvas 同款）；
3. **帧率固定 30**（60fps 要双倍码率与编码余量，默认不冒险）；
4. **码率取平台建议值**：YouTube 1080p30 → **6800 kbps**（Studio 的明确建议值；官方表 4500–9000），
   B 站 1080p30 → 6000（4000–8000）。上行吃紧时在官方区间内自动下调，稳定后回升。

弹窗里的只读摘要，例如：

```
1080p · 30fps · 6.8 Mbps · 画面 1920×1080
1080p · 30fps · 6.8 Mbps · 画面 1280×720 → 1920×1080     ← 窗口模式：源被放大
```

> 为什么不再有 480p/720p 档：平台只按"你推上去的分辨率"给画质档，推 720p 观众最高就只能看 720p。
> 放大到 1080p 虽然不增加细节，但能让平台给到 1080 档，在大屏/电视上观感明显更好；
> 代价是码率更高（约 2.4 倍）。真正需要小档位的场景（弱机、小水管）由下面两个自动兜底覆盖。

### 14.1 自动兜底

| 情况 | 行为 |
|---|---|
| 浏览器没有 **1080p 硬件编码器**（只剩软编） | 自动改用 **720p** 并在弹窗提示（软编 1080p 跟不上，会把流卡成幻灯片） |
| 编码队列持续堆积（`encodeQueueSize > 12`） | 主动丢帧并计数，避免延迟一路涨；诊断面板能看到「丢帧率」 |
| 上行发不出去（`WebSocket.bufferedAmount > 2MB` 连续两次） | 码率按 20% 步长下调，但不低于 1080p 官方区间下限 |

编码出问题不会打断整场直播：音频失败只关音频；视频编码器异常只影响画面。

### 14.1.1 码率为什么常常到不了目标（重要）

WebCodecs 的 `bitrate` 实际是**上限**，不是下限：Chrome/Edge 的 H.264 编码器按画面复杂度决定实际码率。
实测（探针页面，目标 6000 kbps）：

| 画面 | `bitrateMode: 'constant'` | `variable`（默认） |
|---|---|---|
| 静止黑画面 | **17 kbps** | 18 kbps |
| 有明显运动 | 1401 kbps | — |

也就是说 `isConfigSupported` 说支持 CBR，编码器并不真的做 CBR。所以：

- 静止/暗场景（挖矿、看物品栏）码率天然低，YouTube Studio 会提示「低于建议值」——那是**内容特性**，不是故障；
- 画面动起来码率就上去（实测 1080p 硬件编码 0 丢帧、约 4–5 Mbps / 19.7 KB 每帧）；
- 能真正压住的是**别自己丢帧**：早期阈值 `encodeQueueSize > 4` 太激进，1080p 软编常态排队 4–10 帧，
  出片率被压到个位数，码率跟着一起掉。

### 14.2 中途绝不改分辨率（会被平台花屏）

实测：1080p → 720p 中途切换后，YouTube 播放端直接变成彩条 + 灰块（解码器失步），整场废掉。
所以编码参数在整场内固定；源尺寸变化（进/退全屏）不影响编码参数——
帧会**等比缩放 + 黑边**画进固定尺寸的编码画布：

- 进全屏 → 画面变清楚（源像素变多），编码不变；
- Esc 退出全屏 → 画面缩小并留黑边，流不断、档位不变。

### 14.3 Esc 退出全屏 / 键盘焦点

- **Esc 无法拦截**（浏览器保留行为），所以按上面「固定画布 + 等比缩放」来处理，退出全屏不影响推流；
- **进/退全屏、开流、共享选择框都会抢焦点**，游戏会收不到按键。代码在 `fullscreenchange`、
  开流成功、点悬浮条按钮之后都会调 `focusGame()` 把焦点交回 iframe。

### 14.4 踩坑记录：VideoFrame 没有 width/height（2026-12-09）

`VideoFrame` 只有 `displayWidth/displayHeight/codedWidth/codedHeight`，**没有 `.width/.height`**。
早期代码用 `source.width !== width` 判断是否需要缩放，结果：

- `undefined !== 1920` 永远成立 → 每帧都走「缩放画布」分支；
- `fit = width / undefined` → `NaN` → `drawImage(source, NaN, NaN, NaN, NaN)` 什么都没画；
- 编码器收到的是一整块**黑画布**：码率只有 100~200 kbps，平台侧直接黑屏。

现象就是「1080p 推流却只有 200 kbps / YouTube 无画面」。修好后同一份冒烟录制从黑屏变成正常画面。
诊断面板为此加了 `画面亮度（源 / 编码画布，0 = 全黑）` 和 `帧大小（B/帧平均、最大、关键帧数）` 两行，
以后再出现类似问题一眼能定位。

另外顺手修掉一个关键帧间隔 bug：`rel - lastKeyTs >= 2000` 里的 `rel` 单位是**微秒**，
写成 2000 等于 2 ms → 每帧都是关键帧（码率全被吃掉）。已改为 `>= 2000000`（2 秒）。

### 14.5 Esc 冲突：聊天/菜单 vs 退出全屏（2026-12-09）

问题：游戏里 `T` 进聊天、`Esc` 退出聊天；但浏览器把 `Esc` 保留成"退出全屏"，
玩家一按 Esc 就掉出全屏（画面变小、档位/比例都不对了）。

解法：**Keyboard Lock**。全屏请求成功后调用

```js
navigator.keyboard.lock(['Escape']);   // 只锁 Esc，其它键照旧给浏览器
```

- 全屏期间 `Esc` 直接交给页面（= 游戏），不再退出全屏；
- 退出全屏时 `navigator.keyboard.unlock()`，`fullscreenchange` 里也补一次（F11 退出同样解锁）；
- 只锁 `Esc` 一个键：`F11` 等浏览器快捷键仍然有效。

因为 Esc 不再是"出口"，全屏/小窗统一由**播放壳顶部工具栏**的按钮处理：

| 位置 | 按钮 | 说明 |
|---|---|---|
| 顶部工具栏（中上） | `刷新` / `全屏`↔`小窗` / `直播` | `直播` 只在**未开播**时出现（开播后由右上角悬浮条的「停止」接管） |
| 右上角悬浮条 | `诊断` / `停止` | 推流中常显；不提供全屏切换，避免与工具栏重复 |
| 全屏时工具栏 | 自动隐藏 | 2.5 秒不动鼠标淡出，动一下回来（与是否推流无关；小窗时始终常显） |

### 14.6 全屏时的工具栏：顶部热区唤出（2026-12-09）

全屏时顶部工具栏 2.5 秒无操作就淡出，但**不是鼠标一动就出来**（否则玩起来转个视角工具栏就闪，
隐藏就白做了）。规则是：

| 鼠标位置 | 行为 |
|---|---|
| 屏幕顶部 **64px** 以内 | 唤出工具栏（并重新开始 2.5 秒计时） |
| 中间/底部（> 160px） | 立刻收起，不用等计时 |
| 之间（64~160px） | 保持现状 |

监听同时挂在**顶层页面**和**游戏 iframe** 上——全屏时鼠标几乎都在 iframe 里，
而 iframe 内的指针事件不会冒泡到父文档（这是最初「移动鼠标唤不回工具栏」的原因）。

## 16. 多平台同播（服务端扇出）

一条流同时推到 **B 站 + YouTube（+ X）**：客户端**只采集/编码一次、只发一条 WebSocket**，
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
---

## 16.5 长时间直播（7×24）能做到哪一步

目标：挂上去就不用管。现状做到了「网络抖一下不会结束直播」，平台侧的长时间保活仍是下一步。

### 16.5.1 已经自愈的三件事

| 情况 | 以前 | 现在 |
|---|---|---|
| 服务端发不出去（队列满） | **终止会话**：「推流缓冲已满，已停止推流」 | 丢积压 → **等到下一个关键帧重新对齐** → 重发 metadata/SPS/PPS → 继续推；诊断面板显示「重新对齐 N 次」 |
| 浏览器 WS 断开 | 终止：「推流连接已断开」 | **指数退避自动重连**（1s→2s→4s→8s→15s 封顶），带旧会话 id 走 `replace`；**复用原采集轨道**，不会弹第二次共享框 |
| 屏幕/系统休眠 | 直接断 | 推流期间申请 `navigator.wakeLock`（能拿到就阻止息屏） |

队列预算从 4 MB 提到 **8 MB**（≈6.8 Mbps 下 9 秒抖动容忍），可用 `WEBMC_STREAM_QUEUE_MB` 调整（1–64）。

为什么不是「随便丢字节」：FLV tag 边界一旦被切坏，平台解码器会失步（实测变彩条/灰块）。
所以只能**按 tag 丢、从关键帧接上**——代价是丢几秒画面，而不是整场直播结束。

### 16.5.7 发送端匀速（把关键帧突发摊平）

浏览器是「攒一批再发」，编码器的关键帧又是平均帧的 20 倍（1080p 实测 341 KB vs 14.7 KB）——
于是平台每 4 秒被**一次性灌进 341 KB**（≈1 秒的带宽）。YouTube 的接收端缓冲厚，能吃；X 缓冲薄，就卡。

服务端现在按 **token bucket** 匀速吐出（`LiveSession.pace()`）：

- 速率 = 最近实际发送速率的 **1.25 倍**（自适应，不会被单个关键帧带偏）；
- 令牌桶容量 = 速率的 **0.2 秒**，单次最多睡 300ms；
- 效果：341 KB 的关键帧从「瞬间倒完」变成 **~0.4-0.6 秒摊平**，平台侧不再看到突发；
- 代价：每次关键帧最多多 ~0.5 秒延迟（队列兜底，不受影响）；
- 关掉：`WEBMC_STREAM_PACE=0`（排查用）。

### 16.5.6 关键帧开销：为什么 GOP 从 2 秒改成 4 秒

真机实测（720p / 目标 2500 kbps）：

```
帧  入 3976 → 出 3752（29/s）· 7.9 KB/帧 · 关键帧 74 个/158 KB 最大（均值 7.9 KB，**比值 20×**）
```

关键帧是平均帧的 **20 倍**。2 秒一个 158 KB 的关键帧，而整条流只有 ~230 KB/s ——
等于 **约 1/3 的码率烧在关键帧上**，而且每 2 秒制造一次大突发：
弱缓冲的接收端（X）会在关键帧处卡顿，码率也没剩多少给真正的画面。

- 默认 `KEYFRAME_INTERVAL_US` 改为 **4 秒**（宿主可用 `window.__webmcLive.keyframeIntervalMs` 覆盖）；
- 关键帧开销减半、突发间隔翻倍；代价是观众加入/丢包恢复最多多等 4 秒；
- 诊断面板「帧」行现在会显示 `关键帧 N 个（间隔 4s）/XXX KB 最大`，比值（最大 ÷ 均值）本身就是判断依据。

### 16.5.5 「同一来源的推流数已达上限」怎么来的

会话是**先建再采集**的（`POST /live/api/sessions` → 采集/编码 → 连 WS 推流）。中间任何一步失败
（用户取消共享框、切换平台、浏览器不支持编码），会话已经建好却没有推流连接接进来，
但它仍占着「同 IP 会话数」的名额到 nonce 过期（60 秒）。这期间再点「开始直播」就只会看到 429。

两端都修了：

- 服务端判定限额前，先回收「状态 CONNECTING 且从未有过推流连接」的残留会话（真正在推的不动）；
- 前端在「建了会话但开播失败」的 catch 里立刻 `DELETE` 把名额还回去。

日志里能看到 `live session 回收未连接的残留会话: ip=… ids=…`。

### 16.5.4 为什么同一条流「YouTube 顺、X 卡」（2026-12-09 修复）

同一条流（同一份 FLV tag）扇出到两个平台，YouTube 播放流畅、X 却一顿一顿 —— 问题不在编码，在**封装细节**。
三个真因都已修（`RtmpChunk` / `live.js`）：

| 真因 | 后果 | 修法 |
|---|---|---|
| **音视频共用一个 chunk stream（csid）** | RTMP 时间戳是按 csid 维护的；音视频混在同一个 csid 上会来回跳（视频 0/33/66… 音频 0/21/43…），严格的平台判为失序并重新对齐 → 播放卡顿。YouTube 宽容所以看不出来 | 音频 csid=4、视频 csid=6（与 ffmpeg/OBS 一致） |
| **视频时间戳直接用采集 PTS** | `canvas.captureStream` 的 PTS 有抖动，帧间隔忽长忽短 | 吸附到 1/fps 网格并强制严格递增（只滤亚帧抖动，不改变真实节奏） |
| **音频时间戳用采集 PTS** | 抖动/重复会让平台重新对齐音画 | 用「已编码采样数 ÷ 采样率」推导，天生等距单调 |

还有一条更隐蔽的：**「同格子重帧」把时间戳往后推**（2026-12-09 二次修复）。
采集 PTS 抖动实测 ±38ms（> 一帧），两帧会落进同一个 `1/fps` 格子；旧实现把后一帧的时间戳
推到下一格（`+33ms`）。每发生一次，视频时间轴就比真实时间**多走 33ms** —— 实测一场 160 秒的直播
里几百次叠加，视频比音频慢了好几秒，平台为了让音画对齐就**丢视频帧**：
外部表现正是「我们发了 1.7 Mbps、平台只收到 0.9 Mbps，画面一顿一顿」。
现在改成**同一格子只保留第一帧、后一帧直接丢掉**（诊断面板显示 `重帧丢 N`）——
视频时间轴严格跟随真实时间，不膨胀、不漂移。

顺带修了一个只有长直播才会踩的 RTMP bug：**扩展时间戳的判定条件写错**
（`(ts and 0xFFFFFF) == 0xFFFFFF` 几乎永不成立），导致推流超过 **4.66 小时**后时间戳在 24 位里回绕到 0，
平台看到时间倒退 → 花屏/断流；另外 fmt=3 续块也必须重复扩展时间戳。
（`RtmpChunkWriterTest` 有 4 个用例守着这三条。）

### 16.5.2 Phase 2：平台侧保活（**已决定暂缓，2026-12-09**）

> 结论：Phase 1（上面 16.5.1 的三件自愈）已经让「网络抖一下」不再结束直播，先按这个用。
> 下面这些是**真正 7×24 无人值守**还缺的部分，**维护者决定先不做**，需要时按此清单推进。
> 触发条件：真的出现「挂着播了一夜，早上发现平台侧已经关播」。

#### P2-1 标签页进后台会断流（浏览器限制，需换运行形态）

- 现象：切到后台/最小化 → 游戏 `requestAnimationFrame` 停 → canvas 不产生帧 → 服务端 30 秒无数据 → `stop`。
- 已做：前台提示 + `wakeLock` 阻止息屏。
- 未做方案：**专用窗口/无头 Chromium + kiosk**（`--kiosk --disable-backgrounding-occluded-windows --disable-renderer-backgrounding`），
  或者用 `Page.setWebLifecycleState('active')`（CDP）强行保活。属于"运行方式"而非代码功能，写文档 + 启动脚本即可。

#### P2-2 YouTube 断流超时后自动重开播

- 现象：YouTube 对断流有容忍窗口（几十秒~几分钟），超时后 broadcast 结束，重连也接不回去。
- 需要一个 **YouTube Data API v3** 的小客户端：`liveBroadcasts.insert/list` + `liveStreams`（持久 stream key）+ `bind`，
  在检测到「推流恢复但平台侧已结束」时重新 `transition` 到 `live`。
- 成本：OAuth 凭据管理（refresh token）+ 配额；**不能把凭据放在浏览器**，只能服务端存。
- 风险：中（配额、凭据安全、API 变更）。取决于维护者愿不愿意给 Google 账号授权。

#### P2-3 B 站断流后自动重新开播

- 现象：B 站断流即关播，重连只建立 RTMP 连接但直播间已结束。
- 需要`开始直播`/`开播`相关的 B 站接口 + 登录态（cookie/access_key），本质是**模拟操作**。
- 风险：**高**（非公开接口、频控、账号安全）。建议只在维护者明确需要时做，并做成可选插件、默认关闭。

#### P2-4 长跑 soak（7 天）

- 目标：验证浏览器 JS 堆、编码器实例、服务端线程/队列在 7 天内不增长。
- 手段：`scripts/live-smoke/` 已有 e2e 与 resume，再补一个「重复掐断 N 次 + 每小时抓一次 `__webmcLiveDebug()` 与
  服务端 `/live/api/sessions`，把曲线写成 CSV」的脚本；配合上一轮的 resync 计数看趋势。
- 风险：低（纯测量），只是要占一台机器跑几天。

#### P2-5 服务端会话「长跑健康度」

- 现在有 30 秒健康日志（`alive: Ns Nkbps sent=… targets=[…]`）与 ping 探测，够用。
- 若要更稳：把「重连次数/重新对齐次数/最大队列深度」也写进日志，便于事后判断是网络还是编码问题。



### 16.5.3 冒烟：断线自愈

`scripts/live-smoke/resume.mjs` 会在推流中**从外面把会话掐掉**（`DELETE /live/api/sessions/{id}`），
然后检查前端是否自动建了新会话并回到 live：

```bash
node scripts/live-smoke/resume.mjs \
  --url 'http://127.0.0.1:8430/play?version=26.3&token=devtoken' \
  --key 'rtmp://127.0.0.1:19350/live/testkey' --token devtoken
# 期望：{"ok": true, "killedSession": "...", "newSession": "...", "autoReconnect": true}
```

### 16.5.8 10 小时双平台长跑验收（2026-12-10）

一次会话跑满 **10h19m**（YouTube + X），结论：**传输层与编码层稳定，自愈有效**。

| 项 | 结果 |
|---|---|
| 单场时长 | 37,133 s（10h19m），**0 次重新对齐、0 次浏览器断线** |
| 双目标均衡 | youtube 2911 MB / x 2910 MB（差 **0.03%**） |
| 丢帧 | 入 413,081 → 出 413,081（**0.000%**） |
| 关键帧 | 9,144 个 / 37,133 s = **1 个 / 4.06 s**（与 GOP 4 s 吻合） |
| 时间戳微调 | 10 小时累计 1,683 次（≈4%），累计偏差 **< 2 s** |
| X 断线 | **4 次**（03:45 / 05:07 / 05:52 / 05:55，均为 X 侧 `Connection or outbound has closed`），自动重连 **2.7–3.0 s** 全部恢复 |
| YouTube | **0 次**断开 |
| 资源 | 线程 30 → 26、堆 28 → 29 MB；会话结束后会话线程 / perIp / nonce 全部归零（**无泄漏**） |
| 码率 | 868 → 657 kbps（整夜挂机画面静止，VBR 自然下降；10 小时平均 ≈765 kbps，共 2.98 GB） |

**画质提示**：1080p 只有 ~765 kbps 是「静止画面 + VBR」的必然结果，不是故障；
同码率下 720p 的每像素密度是 1080p 的 2.25 倍，要更高观感可以考虑降分辨率。

## 16.6 断了之后怎么查（日志取证）

> 目的：**挂一晚上，早上发现断了，也能查出是在哪一步断的。**
> 这一节讲日志在哪、每行什么意思、常见症状对应哪一行。

### 16.6.1 日志在哪 · 怎么轮换（不会吃满磁盘）

| 场景 | 位置 |
|---|---|
| 本机 `./scripts/run-local.sh` | `webmc-data/logs/webmc.log` |
| Docker | `/data/logs/webmc.log`（compose 已设 `WEBMC_LOG_DIR=/data/logs`，落在卷里） |

**轮换**（logback `SizeAndTimeBasedRollingPolicy`，历史文件自动 gzip）：

- 每天切一个文件，当天超过上限再切成 `.1/.2…`；
- 超过保留天数 / 总量上限的**最老文件自动删除** —— 磁盘占用有硬上限，7×24 也不会涨。

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `WEBMC_LOG_DIR` | `logs` | 目录（本机脚本默认 `webmc-data/logs`，compose 默认 `/data/logs`） |
| `WEBMC_LOG_MAX_FILE` | `10MB` | 单个日志文件上限（超了就切下一个） |
| `WEBMC_LOG_MAX_DAYS` | `14` | 保留天数 |
| `WEBMC_LOG_TOTAL` | `100MB` | **所有历史日志的总量硬上限**（最关键的一条） |

按现在的量（30 秒一条健康日志 + 事件），一天大约 **几百 KB**，10MB 能覆盖很久；
真正兜底的是 `WEBMC_LOG_TOTAL`。

启动时会打一行生效配置 + 磁盘余量，方便确认：

```
logs: dir=webmc-data/logs rotate=10MB/day keep=14d cap=100MB free=213480MB
```

> ⚠️ Docker 用户注意：`docker logs` 那份由 **docker 自己的驱动**管，默认 `json-file` **没有上限**。
> compose 里已设 `max-size: 10m` / `max-file: "3"`；自己起容器的话记得加 `--log-opt max-size=10m`。

控制台与文件是同一份内容，文件的好处是**容器重建/终端滚屏也不会丢现场**。

### 16.6.2 关键日志行

```bash
grep "live" webmc.log                        # 这一个直播会话的全部痕迹
grep -E "client event|stopped|failed|idle timeout|重新对齐" webmc.log
```

| 日志行 | 含义 |
|---|---|
| `live session created: id=… targets=… ip=… urls=… 1080p30 8000kbps` | 会话建立（含钳制后的参数） |
| `live ingest connected: id=… ip=…` | 浏览器 WebSocket 连上 |
| `live client event: id=… event=live 1080p 6800kbps prefer-hardware mode=constant` | 浏览器上报的关键事件（见下） |
| `live session … live: targets=…` | 平台连接成功，开始出流 |
| 每 30 秒 `alive: 3600s 4821kbps sent=…KB resyncs=0 queue=0KB lastTagAgo=0s targets=[youtube:ok]` | 健康心跳。**看 resyncs / lastTagAgo / targets 三个数** |
| `发送队列满…丢到下一个关键帧重新对齐（第 N 次）` | 抖动：平台收不动，跳几秒画面，直播没断 |
| `重新对齐完成（丢 N 个 tag），从关键帧继续` | 已恢复 |
| `目标 youtube 已断开，尝试重连…` / `重连成功（已重发序列头）` | 单个平台断开 → 服务端自愈 |
| `idle timeout (30s 没收到画面) \| uptime=… lastTagAgo=…` | **最常见的长跑中断**：浏览器不再产帧（切后台/休眠/游戏崩了） |
| `stopped: 原因 \| uptime=7h3m… sent=… resyncs=… lastTagAgo=… queue=… clientClose=code=1006` | 会话结束的**完整摘要**，先看这一行 |
| `failed: 原因 \| …` | 硬失败（RTMP 建不起来等） |
| `live ingest closed: id=… \| …clientClose=server:session ended` | 服务端主动关的；如果是 `code=1006` 则是浏览器/网络断的 |

浏览器上报的事件（`client event … event=`）：

| event | 说明 |
|---|---|
| `live` | 开始出流（含分辨率/码率/编码器/码率模式） |
| `hidden` / `visible` | 标签页切后台/回前台（**切后台 30 秒必断**，这条能对上 idle timeout） |
| `ws-lost` | 浏览器发现推流连接断了（断线期间会缓存，重连后补报） |
| `reconnect-attempt` / `reconnect-ok` / `reconnect-fail` | 自动重连的每一次尝试与结果 |
| `resync` | 服务端跳帧对齐（与上面的 warn 行对应） |
| `stall` | 5 秒没有编码输出（游戏停止绘制/编码器异常） |
| `track-ended` | 采集轨道被结束（用户停止共享 / iframe 重载） |
| `stop` | 用户主动停止 |

### 16.6.2.1 双平台长跑怎么看（YouTube + X）

三个新增信号专为「跑一晚之后回看」准备：

| 日志行 | 含义 |
|---|---|
| `alive: 3600s 4821kbps sent=…KB resyncs=0 queue=0KB lastTagAgo=0s targets=[youtube:ok:412MB x:ok:398MB]` | **每个目标各自的累计字节数**（谁少收一眼看出） |
| `live client stats: id=… in=7300 out=7298 dropped=0 kbps=4820 keyframes=31 jitter=17ms tsNudged=12` | 前端每 **60 秒**报一次编码侧统计（帧率/丢帧/关键帧/抖动），长跑能看出「从几点开始变差」 |
| `发送卡死（积压 NKB，30s 没有新增发送量）` | 某个平台不读数据、写 socket 被堵死 → 关连接让前端自动重连（**双平台最怕这个**，一个目标卡住会拖住另一个） |

判读规则（正常 vs 异常）：

- `targets=[…:ok:…]` 两个都是 ok、字节数接近（同一份流，差 <2%）→ 两个平台都在正常收；
- `resyncs` 不涨、`queue` 常 0 → 上行没压力；
- `client stats` 里 `in ≈ out`（差 <1%）→ 客户端没有丢帧；
- `jitter` 稳定在十几 ms 属正常（已由时间戳吸附抹平）；`tsNudged` 增长缓慢（<10%/分钟）正常。

### 16.6.3 常见症状 → 先看哪一行

| 症状 | 大概率原因 | 对应日志 |
|---|---|---|
| 早上发现早就断了，没有任何报错 | 浏览器切后台 / 电脑休眠 | `hidden` 事件 + `idle timeout … lastTagAgo=` |
| 断了几秒又自己接上 | 网络抖动/代理掐断 | `发送队列满 … 重新对齐` + `ws-lost` + `reconnect-ok` |
| 平台侧显示离线，但我们日志像没断 | 平台侧 timeout / 密钥问题 | `targets=[youtube:down(code=…)]` + 重连循环 |
| 画面花了几秒又好 | 队列满跳帧 | `重新对齐完成（丢 N 个 tag）` |
| 一直在播但画面卡住 | 编码跟不上/游戏停绘 | `alive … lastTagAgo` 变大 + `stall` 事件 + 诊断面板 `出片 0/s` |
| 会话建不起来 | 限额/白名单/密钥 | `live session rejected: 4xx …` |

### 16.6.4 现场还能在页面上看

诊断面板（右上角悬浮条「诊断」）底部有 **`最近事件`**：最近 8 条浏览器侧事件带时间戳，
断线重连时不用翻日志也能看到刚才发生了什么。

## 16.7 长期运行的资源上限（每一项都封顶，不会越跑越吃）

> 目标：**跑 7 天和跑 7 分钟的占用应该差不多**。
> 下面每一条都写清「会怎么长 / 现在的上界 / 谁守着」，改动时别把上界拆掉。

| 资源 | 会怎么无限长 | 现在的上界 | 守护 |
|---|---|---|---|
| 服务端会话表 `sessions` | 建了会话但不连 WS（用户取消共享/关页面） | nonce TTL 60s，每 15s `sweepExpired()` 回收 | `SessionManagerChurnTest` |
| 同 IP 推流计数 `perIp` | 反复开/停，计数只加不减 → 名额被永久占满 | `remove()` 减到 0 即删 entry | `SessionManagerChurnTest`（40 轮仍能建） |
| 服务端待发队列 | 平台收不动 | `queueBytes` 8MB（`WEBMC_STREAM_QUEUE_MB`），满了跳关键帧 | `LiveSessionResyncTest` |
| FLV 解析缓冲 | 来一个大分片把缓冲撑大且不还 | 解析干净后缩回 64KB | 代码注释 |
| RTMP socket / 读线程 | 重连失败 → 半连接没人关（**最凶的一个**） | `connectAndPublish` 失败即 `close()`；`connect()` 之前就把 socket 挂到字段上 | 实测：60 次连死端口后线程数不变、无 `sink-*` 残留 |
| 重连频率 | 平台挂一整夜 → 每 15 秒一次 | 指数退避 15s→30s→60s→120s 封顶，成功即复位 | — |
| 服务端线程 | 每会话 2 个（worker + watchdog） | 会话结束 `interrupt`；实测结束后 0 个 `live-*` | 实测 |
| 日志文件 | 长跑一直写 | 单文件 10MB、保留 14 天、**总量硬顶 100MB**（`WEBMC_LOG_TOTAL`） | `LoggingRotationTest` |
| docker stdout 日志 | `json-file` 默认无上限 | `max-size: 10m` × `max-file: 3` | compose |
| 浏览器定时器 | 每次（重）连都 `setInterval(tick, 3000)` | `detachLive()` 里 `clearInterval` | 代码注释 |
| 浏览器事件缓冲 | 断线时事件排队 | `eventLog` 80 条 / `pendingReports` 40 条 | — |
| 浏览器采集轨道 | 重连永远失败 → 画布一直采着 | 连续 20 次（≈20 分钟）失败就放弃并释放轨道 | `reconnect-giveup` 事件 |
| 磁盘 patch 缓存 | 每个版本一份 ~78MB 的注入后客户端 | 文件名含版本+mtime+size，数量 = 版本数 | — |

### 16.7.1 为什么不做「会话最长时长」

平台侧本来就限制单场时长（YouTube 12 小时等），我们这一层再加一道会让「正好在 12 小时边界」的
直播莫名断掉。**会话不限时长**是有意的；真正的兜底是上面那些上界 + 空闲超时（30s 无画面才停）。

### 16.7.2 诊断面板里的「服务端资源」（不用 SSH）

点工具栏「直播」→ 弹窗左下「诊断」，面板里有一整段服务端指标（每 3 秒刷新，数据来自
`GET /live/api/metrics`，需令牌）：

```
视口      1920×1080 @1x 全屏 · 屏幕 1920×1080（可用 1920×1032）
canvas  1920×1080（CSS 1920×1080） · 采集轨道 1920×1080
编码      1920×1080 avc1.640028 · prefer-hardware · 缩放画布 否
码率      目标 6800 · 实测 4821 kbps · 模式 constant
帧       入 7200 → 出 7200（30/s） · 丢 0% · 编码队列 0 · 19.7 KB/帧
亮度      源 78 · 编码 78（0 = 全黑，画面/亮度都该 > 0）
上行      已发 23422 KB · 待发 0 KB · WS 0 KB · 连接 已连接
服务端     已运行 3:12:45 · 指标 17:48:00
JVM     堆 68/8172 MB · 线程 17 · 会话线程 2 · fd 41 · CPU 1 核
会话表     总数 1 · 活跃 1 · 同IP 1 · nonce 0（不播时应全 0）
队列      待发 0 KB · 重新对齐 0 次 · 重连失败 0 次
日志      3.2 MB / 6 个文件 · 磁盘剩 318 GB · /data/logs
事件      17:46:20 reconnect-attempt #1
         17:46:19 ws-lost 推流连接已断开
UA      Mozilla/5.0 … Chrome/158.0.0.0 Safari/537.36
```

面板还会在最需要的时候主动给一句判断（正常时不出现，避免制造焦虑）：

- `⚠ 按源` —— 实编码尺寸与「按当前画面应推的尺寸」不一致（中途改过窗口/分辨率）；
- `⚠ 可疑` —— 会话表没归零、会话线程多于活跃会话、线程数持续上涨（泄漏信号）。

怎么读：

| 字段 | 正常 | 异常信号 |
|---|---|---|
| `线程` 与「基线」 | 启动后稳定不变 | 持续上涨 → 有线程泄漏（看 `会话线程`） |
| `会话线程` | 直播中 ≈ 1–2，**没直播时 0** | 没直播还 > 0 → 会话线程没回收 |
| `会话表` 四个数 | 没直播时全 0 | `同IP条目` 不归零 → 名额泄漏（新直播会 429） |
| `队列/重连` | 待发接近 0、重新对齐偶发 | 待发常年占满 / 重连失败一直涨 → 上行或平台侧问题 |
| `日志/磁盘` | 稳定在 `WEBMC_LOG_TOTAL` 以内 | 一直涨 → 轮换没生效；剩余空间变小要警惕 |
| `fd` | 稳定（Linux 才有） | 持续上涨 → socket 泄漏（历史坑：重连失败） |

指标接口也可以直接查（脚本/告警用）：

```bash
curl -s -H 'X-Live-Token: <token>' http://127.0.0.1:8300/live/api/metrics | jq
```

### 16.7.3 自检：跑一段之后怎么看有没有异常增长

```bash
# 1) 线程数（每次会话 2 个；结束后应回落到基线）
jcmd $(jps -l | grep orzmc.webmc.MainKt | awk '{print $1}') Thread.print | grep -c '^"'

# 2) 只剩「不该有」的线程前缀
jcmd <pid> Thread.print | grep -E '^"(live-|sink-|reconnect-)' 

# 3) 会话表是否清空
curl -s -H 'X-Live-Token: <token>' http://127.0.0.1:8300/api/health

# 4) 日志目录占用（应稳定在 <100MB）
du -sh webmc-data/logs
```

## 17. 发版清单

**当前状态：`0.2.2` 已发布（2026-12-29）** —— 首页服务器预设与默认服务器、分享浮层、直播凭据前置校验、移动端适配、项目图标/branding；
tag `v0.2.2` → `image.yml` 推送 `ghcr.io/orzmc/orzmc-webmc:0.2.2`（同时覆盖 `latest`），
digest `sha256:ddf40317e1aa9daee12be29b298404501774ff2d5ddfda40ed9eb5af3e6fff52`。上一版 `0.2.1` 的 10 小时 19 分双平台长跑验收见 §16.5.8。

发版按顺序执行：

发版时按顺序执行：

```bash
# 1) 合并 PR #27（squash）
gh pr merge 27 --squash --delete-branch

# 2) 打 tag → 触发 image.yml 推 ghcr 镜像
git switch main && git pull --ff-only
git tag -a v0.2.0 -m "webmc 0.2.0: /play 直播推流（B 站 / YouTube）"
git push origin v0.2.0

# 3) 父仓库 OrzMC/OrzMC bump webmc 指针 + 更新 HANDOFF.md §1/§5
# 4) 回填镜像 digest（docs/client-hosting-service.md §5 + 本节的「当前状态」）
```

发版前建议再跑一次「干跑」：

```bash
./gradlew test                      # :live 45 + webmc 12
node scripts/live-smoke/e2e.mjs ... # 需要本地 ffmpeg + 无头浏览器
scripts/win/run.sh -c '...'         # 真机 Windows 复核（可选）
```

