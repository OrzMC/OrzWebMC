# AGENTS.md — OrzWebMC（`webmc`）

> 本文件是 `webmc` 子模块的 AI 协作指引（单一事实源）。父仓库 `OrzMC/AGENTS.md` 的规则是**下限**，
> 这里是**上限**：冲突时以本文件为准（它更贴近代码）。
> 方案与细节看 `docs/`；接手状态看父仓库的 `HANDOFF.md`。

## 1. 这个仓库是什么

自托管的 **Eaglercraft Web 客户端托管服务**（Kotlin + Ktor）：

- 把官方单文件客户端（`webmc-data/versions/<ver>/client.html`）托起来，`/play` 给出播放壳（iframe + 工具栏）；
- 提供**可插拔的直播推流模块** `:live`：浏览器用 WebCodecs 编码 H.264/AAC 并自封 FLV，
  服务端只做 `FLV tag → RTMP message` 的字节泵（不转码、不装 ffmpeg）。

## 2. 直播模块 `:live` 的隔离红线（**不可破坏**）

> 背景：`live/` 必须能**整体搬走**、作为独立组件被其它项目复用（接入方式见 `live/HOST-INTEGRATION.md`）。
> 下面每一条都有测试或 review 把关；要改这些约束，先改本文档并说明理由，**不要绕过**。

### 2.1 服务端

1. **依赖方向只能是「宿主 → live」**：`live/src/main/kotlin` 不得 `import orzmc.webmc.*`（`orzmc.webmc.live.*` 除外）。
   守护者：`BoundaryTest.liveModuleDoesNotImportHostCode`。
2. **不读环境变量**：所有配置由宿主映射成 `LiveRelayConfig`（token / 白名单 / 上限 / 选择器 / 队列）。
3. **唯一绑定 Web 框架的地方是 `live/ktor/`**：`provider/`、`flv/`、`rtmp/`、`session/` 必须与框架无关，
   别的项目可以只依赖它们、自己写 HTTP/WebSocket 适配。
4. **对外 API 保持最小**：`LiveRelay(config)`、`install(app)`、`renderStyles/renderButtonHtml/renderDialogHtml/renderScript/renderAssetLinks`、
   `asset(name)`、`clientConfigJson()`、`status()`、`close()`。
   新增公共成员前先问：这是「组件能力」还是「webmc 专有逻辑」？专有的留在宿主（如 `PlayPage`）。
5. **新增平台要一次改四处**：`ProviderCatalog.builtin()` 加一条 → `LiveRelayConfig.DEFAULT_ALLOWED_HOSTS`
   放行它的推流主机（否则开箱即用会被 SSRF 白名单挡掉）→ 前端 `BITRATE_RANGES` 补码率区间 →
   `docs/live-streaming.md` 补「凭据怎么拿」。当前平台：B 站 / YouTube / X（Twitter）/ 自定义。
6. **前端资源必须能独立加载**：`GET /live/assets/{live.js,live.css,live-dialog.html,live-button.html,config.js,config.json}`
   常驻可用（未启用时 404）。新增前端文件要同时改四处：
   `LiveRelay.asset()` 白名单 → `BoundaryTest` 的资源清单 → `live/HOST-INTEGRATION.md` → `docs/live-streaming.md`。

### 2.2 前端

6. **不得依赖宿主的类名/全局**：
   - CSS 只允许两类选择器：`.live-*`（本模块自己的元素）与 `body.live-full` / `body.live-streaming`（本模块维护的状态类）；
     **禁止**出现 `.play-shell`、`.play-bar` 等宿主类名。守护者：`BoundaryTest.frontendCssDoesNotDependOnHostClasses`。
   - JS 取宿主元素一律走配置：`cfg.iframeSelector` / `cfg.shellSelector` / `cfg.barSelector`；
     **禁止** `document.querySelector('.play-…')` 这类硬编码。守护者：`BoundaryTest.frontendJsUsesConfiguredSelectors`。
   - 需要给宿主元素打标记时，只**加自己的类**（`.live-launch`、`.live-bar`），**不得改宿主既有类名**。
7. **全屏判断/请求按优先级退化**：`cfg.fullscreen.set/is` → `window.__webmcPlay` → Fullscreen API → 壳上的 `.full` 类。
   任何一层都不可写成"必须有某一层"。
8. **文案走 i18n**：HTML 用 `data-i18n` / `data-i18n-ph`，JS 用 `t('key')`；默认中文，宿主可用 `cfg.i18n` 覆盖。
9. **不注册键盘快捷键**（会和游戏抢输入）；所有入口都是按钮。诊断信息用 `诊断` 按钮打开。

### 2.3 行为红线（来自真实事故）

| 红线 | 原因 |
|---|---|
| **编码参数整场固定**，不在推流中改分辨率 | 中途换 SPS/PPS 会让平台解码器失步 → 花屏/黑屏（实测 YouTube 变彩条） |
| 源尺寸与编码尺寸不一致时**等比缩放 + 黑边**，不拉伸 | 拉伸会让画面变形 |
| **编码尺寸固定 16:9**（1920×1080/1280×720/854×480），与源比例无关 | 按源比例算宽度会推出 1670×1080 这种怪尺寸，平台不给 1080 档还会补黑边 |
| 取 `VideoFrame` 尺寸只用 `displayWidth/codedWidth` | **没有** `.width/.height`；用错会画出全黑帧（码率掉到 100~200kbps、平台黑屏） |
| 关键帧间隔用微秒（`>= 2_000_000`） | 写成 `2000` 会变成每帧都是关键帧，码率全被吃掉 |
| 编码队列丢帧阈值不要低于 10 | 1080p 软编常态排队 4–10 帧，阈值太低会把出片率和码率一起压掉 |
| 队列满**不得终止会话**（只能是「丢积压 → 等关键帧重新对齐」） | 7×24 的前提；随机丢字节会把 FLV tag 边界切坏导致花屏 |
| 自动重连**不得 stop 采集轨道** | 轨道一 stop，浏览器就要求用户重新点「共享」，无人值守直接卡死 |
| `bitrate` 是**上限**不是下限（`bitrateMode:'constant'` 也不被真正执行） | 静止画面只有几百 kbps 是编码器行为，别去"修"成 CBR |
| 目标断开要能发现（RTMP ping 探测） | 走代理时本地 socket 仍 ESTABLISHED，写成功但平台收不到 |

## 2.4 直播的 7×24 现状（别重做已完成的，也别擅自做暂缓的）

- **已完成**（Phase 1，2026-12-09）：队列满 → 丢到关键帧重新对齐（不断流）、前端断线指数退避自动重连
  （复用采集轨道）、`wakeLock` 防息屏、前台提示。见 `docs/live-streaming.md` §16.5.1。
- **暂缓**（Phase 2，维护者决定先不做）：YouTube API 断流重开播、B 站自动开播、后台标签页保活、
  7 天 soak。做法清单在 `docs/live-streaming.md` §16.5.2，**推进前必须先问维护者**（涉及账号凭据与平台接口）。
- 冒烟：`node scripts/live-smoke/e2e.mjs …`（出流）、`node scripts/live-smoke/resume.mjs …`（断线自愈）。
- **日志必须可取证**（`docs/live-streaming.md` §16.6）：会话结束一定要打摘要
  （`uptime/sent/tags/resyncs/lastTagAgo/queue/clientClose`），浏览器侧的关键事件（切后台、断线、重连）
  要上报到服务端日志；文件日志按天+10MB 滚动（`WEBMC_LOG_DIR`）。改日志格式前先想清楚
  「挂一晚上断了，运维能不能只靠日志定位」。


## 2.5 长期运行：新增任何「会累积」的东西前先想清楚上界

判据很简单：**跑 7 天和跑 7 分钟的占用要差不多**。清单与守护测试见 `docs/live-streaming.md` §16.7。

- 容器/集合（map、list、queue）必须有回收点：会话结束、TTL 到期、容量上限，三者至少一个。
- 每条连接/每次重连创建的东西（socket、线程、定时器、采集轨道）必须在**失败路径**上也释放。
  （历史坑：`connectAndPublish` 抛异常时不 close socket → 重连一夜就漏几千个 fd。）
- 日志/缓存写入磁盘必须有上限（滚动 + 总量 cap）。
- 改动上述任何一处上界，必须同时更新 §16.7 的表。
- 新增「会累积」的状态时，顺手把它的计数加进 `SessionManager.metrics()` / `RuntimeMetrics`，
  这样诊断面板（`GET /live/api/metrics`）就能看见 —— 看不见的东西一定会漏。

## 3. 自测清单（改完必跑）

```bash
./gradlew test                        # :live 45 + webmc 12
./gradlew :live:publishToMavenLocal   # 验证组件能独立产出（orzmc.webmc:webmc-live）
node scripts/live-smoke/e2e.mjs …     # 端到端：假客户端 + 无头浏览器 + ffmpeg 收流（见该目录 README）
```

本地起服务：`./scripts/run-local.sh`（默认 `127.0.0.1:8300`，token `devtoken`）。

## 4. 发版

见 `docs/live-streaming.md` §17（合并 PR → 打 tag 触发镜像 → 父仓库 bump 指针 + 更新 `HANDOFF.md`）。
**发版前必须由维护者手动验收**，AI 不要自行合并/打 tag。
