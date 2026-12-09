# 变更日志

> 面向**部署/使用**的人。只写「你需要知道什么、需要做什么」，不复述提交历史。
> 版本号与镜像 tag 一致（`ghcr.io/orzmc/orzmc-webmc:<版本>`）。

## 0.2.0 — 2026-12-09

**新增：`/play` 直播推流（B 站 / YouTube）**

- 播放页工具栏出现「直播」按钮：填平台串流密钥即可开播，1080p30，画面取游戏 canvas，
  可选带上游戏声音（走浏览器标签页采集）。
- 同播多个平台：弹窗里「再推一个平台」可选第二个平台，服务端扇出（客户端只编码一次）。
- 计算全在浏览器（WebCodecs 硬编 + 自封 FLV），**服务端不转码、镜像里没有 ffmpeg**，
  2 路 1080p30 实测约占单核 11.6%。

**升级须知（部署时必须看）**

1. **直播默认关闭**。要启用得配推流令牌：
   `WEBMC_STREAM_TOKEN=<自定义>`（也可复用 `WEBMC_ACCESS_TOKEN`）。不配则 `/play` 上不会出现直播入口，
   所有 `/live/*` 路由不注册。
2. **日志落文件**：新增 `WEBMC_LOG_DIR`（默认 `logs`）。容器里请挂可写目录，
   compose 已改成 `/data/logs`；**如果你用自己的 compose，请确认该路径可写**，否则文件日志写不进去
   （控制台日志仍正常）。
3. **日志有轮换**：单文件 10MB、保留 14 天、**总量硬上限 100MB**（`WEBMC_LOG_MAX_FILE` /
   `WEBMC_LOG_MAX_DAYS` / `WEBMC_LOG_TOTAL` 可调）。另外 docker 自己那份 stdout 日志默认**没有上限**，
   自建容器请加 `--log-opt max-size=10m --log-opt max-file=3`（compose 已配）。
4. **镜像 0.2.0**：`ghcr.io/orzmc/orzmc-webmc:0.2.0`（`latest` 同步）。
   回滚到 0.1.x 只需改回 `WEBMC_IMAGE` —— 0.2.0 没有破坏性配置变更（新增项都有默认值）。

**可选环境变量（直播）**

| 变量 | 默认 | 说明 |
|---|---|---|
| `WEBMC_STREAM_TOKEN` | 空（= 关闭） | 推流控制令牌；未设置时回退 `WEBMC_ACCESS_TOKEN` |
| `WEBMC_LIVE_ENABLED` | `auto` | `0` 强制关、`1` 强制开（仍需令牌） |
| `WEBMC_LIVE_PROVIDERS` | 全部 | 只开某些平台，如 `bilibili,youtube` |
| `WEBMC_STREAM_ALLOWED_HOSTS` | B 站 + YouTube | 推流目标白名单（防 SSRF） |
| `WEBMC_STREAM_MAX_SESSIONS` / `_PER_IP` | `2` / `1` | 并发路数上限 |
| `WEBMC_STREAM_MAX_HEIGHT` / `_MAX_BITRATE` | `1080` / `8000` | 画质上限 |
| `WEBMC_STREAM_MAX_TARGETS` | `2` | 单场最多同时推到几个平台 |
| `WEBMC_STREAM_QUEUE_MB` | `8` | 服务端待发队列预算（满了跳关键帧，不会断流） |

**已知限制**

- 标签页切到后台/最小化会断流（游戏停止绘制 → 30 秒无画面即停）：长时间直播请保持窗口在前台。
- 断流自动重连已实现；但**平台侧**超时结束直播（YouTube broadcast 结束 / B 站关播）后，
  需要手动重新开播 —— 自动重开播属下一步，见 `docs/live-streaming.md` §16.5.2。

## 0.1.3 — 2026-11-24

- 修复：连上服务器后**开着中文输入法打不出字**（含 `/` 与 `/login`）。注入键盘 shim + 播放壳补
  `keyboard-map`/`keyboard-lock`，切全屏/刷新后归还焦点。
- 播放壳：默认窗口模式（1180×820）、工具栏「全屏/小窗」「刷新」「返回」、加载进度。

## 0.1.2 — 2026-11-22

- 播放壳 UI、`/play/raw`、`/embed`；按字节注入修 78MB 客户端 OOM。

## 0.2.1 — 2026-12-09

**修复：X 播放比 YouTube 卡顿（封装细节，不是编码问题）**

- RTMP：**音视频改用不同的 chunk stream**（音频 4 / 视频 6）。原来共用一个 csid，音视频时间戳交错导致
  非单调，严格的平台（X）会判失序并重新对齐 → 播放一顿一顿；YouTube 宽容所以看不出来。
- 视频时间戳吸附到 `1/fps` 网格并强制严格递增（滤掉 `captureStream` 的 PTS 抖动）；
  音频时间戳改由「已编码采样数 ÷ 采样率」推导（天生等距单调）。
- 发送节奏 120ms/32KB → **60ms/16KB**，到达更平滑。
- **长直播修复**：RTMP 扩展时间戳判定条件原来写错（几乎永不成立），推流超过 **4.66 小时**后时间戳会回绕到 0
  → 平台花屏/断流；同时补上 fmt=3 续块的扩展时间戳。7×24 必须这一条。

**新增：X（Twitter）直播**（按 2026-12 的 Live Studio 规则）

- 平台下拉新增「X（Twitter）直播」。X 的「编码器设置」给的是 **串流码 + `rtmps://b.live.x.com/x`** 两行，
  所以**只把串流码填进来**即可，服务端拼成 `rtmps://b.live.x.com/x/<串流码>`；
  也可整段粘完整地址（原样使用），或省略 scheme 粘 `b.live.x.com/x/<串流码>`（自动补 `rtmps://`）。
- X 只接受 **RTMPS（443）**，走 TLS；默认白名单放行 `*.live.x.com`（含 a/b 地区入口）
  与老入口 `*.twimg.com` / `live-api-s.twimg.com` / `*.pscp.tv`。
- ⚠️ **如果你显式设置过 `WEBMC_STREAM_ALLOWED_HOSTS`，它会覆盖（而不是追加）默认白名单** ——
  要用 X 就得把 `*.live.x.com` 也加进去，否则会报「该推流主机不在允许列表内」。
  报错信息里已带这句提示。
- 按 X 面板的推荐值出画：**1920×1080 / 30fps / 视频 9.0 Mbps / 音频 128 kbps**
  （1080p30 目标码率 9000，区间 4500–9000；全局 `WEBMC_STREAM_MAX_BITRATE` 默认相应从 8000 提到 9000）。
