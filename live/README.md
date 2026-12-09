# webmc-live — 浏览器推流到 RTMP 的独立组件

> 从 `OrzWebMC` 里独立出来的直播能力：**浏览器编码（WebCodecs）+ 服务端只做 `FLV tag → RTMP 消息` 的字节泵**。
> 不依赖宿主项目（边界由 `BoundaryTest` 守住），可作为独立组件被其它 Kotlin 项目复用。

## 组成

```
orzmc/webmc/live/
├── LiveRelay.kt        # 门面：install(application) / renderButton|Dialog|Script() / status() / close()
├── LiveRelayConfig.kt  # 纯配置（token / 白名单 / 上限 / 队列），不读环境变量
├── provider/           # 平台 SPI：StreamProvider / ProviderCatalog / TargetUrl(校验+脱敏)
├── flv/                # FLV tag 解析（输入）
├── rtmp/               # AMF0 / 握手 / chunk 编解码 / RtmpClient / StreamSink 接口
├── session/            # LiveSession（队列+看门狗）/ SessionManager（限额+nonce）
├── ktor/               # 唯一依赖 Ktor 的层：路由 + WebSocket
└── resources/orzmc/webmc/live/{live.js,live.css,live-dialog.html,live-button.html}
```

依赖方向只有 `宿主 → live`；`live` 不 import 任何宿主类型（`BoundaryTest` 会扫描源码）。

## 在 webmc 里怎么接（3 行）

```kotlin
val live = LiveRelay(cfg.live)        // 1. 配置（token 为空 = 关闭）
live.install(application)             // 2. 路由 + WebSocket
page.append(live.renderButtonHtml(), live.renderDialogHtml(), live.renderStyles(), live.renderScript())
```

## 在别的 Kotlin 项目里复用

```kotlin
// 只想要推流能力，不要 Ktor：
val sessions = SessionManager(LiveRelayConfig(token = "…"))
val created = sessions.create(CreateSessionRequest("bilibili", "?streamname=…&key=…"), clientIp)
val session = sessions.consumeNonce((created as CreateSessionResult.Ok).nonce)!!
session.start()
session.feed(flvChunk)   // 浏览器/其它来源给的 FLV tag 字节
session.stop()

// 想换出口（多平台同播、落盘、打到自己的中转）：实现 StreamSink 后注入 SessionManager
val sessions2 = SessionManager(cfg, ProviderCatalog.default(cfg)) { target -> MyMultiSink(target) }
```

```bash
./gradlew :live:publishToMavenLocal   # 产出 orzmc.webmc:webmc-live:0.2.0（仅本地，不发布中央仓库）
```

## 变更红线（别破坏「可独立复用」）

> 完整清单在仓库根目录 [`AGENTS.md`](../AGENTS.md) §2，几条最容易踩的：

1. **依赖方向只能「宿主 → live」**：`live/` 不得 import `orzmc.webmc.*`（`BoundaryTest` 守护）。
2. **唯一 Ktor 依赖点是 `ktor/`**：`provider/ flv/ rtmp/ session/` 必须与框架无关。
3. **前端不依赖宿主类名**：CSS 只用 `.live-*` 与 `body.live-full` / `body.live-streaming`；
   宿主元素一律通过配置选择器取（`iframeSelector/shellSelector/barSelector`）；
   给宿主元素只**加**自己的类（`.live-launch`/`.live-bar`），不改宿主既有类名。
   （`BoundaryTest` 会扫描 `live.css` / `live.js` 里的硬编码，命中即红。）
4. **对外 API 最小**：`LiveRelay(config|install|render*|asset|clientConfigJson|status|close)`；
   webmc 专有逻辑留宿主，别塞进组件。
5. **新增前端文件要同步四处**：`LiveRelay.asset()` 白名单 → `BoundaryTest` 资源清单 →
   `HOST-INTEGRATION.md` → `docs/live-streaming.md`。
6. **文案走 i18n**（`data-i18n` / `t()`），**不注册键盘快捷键**。

## 约定

- `StreamSink` 是唯一出口抽象；默认实现 `RtmpClient`（simple handshake + AMF0 + chunk）。
- 配置不读环境变量：宿主自己把 env/配置文件映射成 `LiveRelayConfig`。
- 队列满 = 判定上行不足并**终止会话**（不丢片，丢片会破坏 FLV 簇）；`idleTimeout` 收尾无数据会话。
- 密钥只驻内存，日志/错误统一走 `TargetUrl.redact()`。
- 前端只走 `getDisplayMedia` + WebCodecs；没有服务端转码兜底（见 `docs/live-streaming.md` §2）。

## 与宿主的约定

完整接入说明（三种方式 + 配置项 + 需要提供的 DOM）见 **[HOST-INTEGRATION.md](HOST-INTEGRATION.md)**。要点：

- 服务端：`live.install(app)` 之后额外提供 `GET /live/assets/{live.js,live.css,live-dialog.html,live-button.html,config.js,config.json}`，
  宿主可以不内联、直接 `<link>`/`<script>` 引用（`renderAssetLinks()` 会给出这三个标签）。
- 前端配置 `window.__webmcLive`：`iframeSelector / shellSelector / barSelector / apiBase / assetBase / token / i18n / fullscreen`。
- 全屏：优先用宿主提供的 `fullscreen.set/is`，其次 `window.__webmcPlay`，最后退化到 Fullscreen API + 壳上的 `.full`。
- 样式不再依赖宿主类名：本模块给自己的按钮/工具栏加 `.live-launch` / `.live-bar`，并给 `<body>` 加
  `live-full` / `live-streaming` 两个状态类。
- 文案默认中文，可用 `cfg.i18n` 覆盖任意键。

## 与宿主的约定（旧版备注）

- 配置里 `iframeSelector` 指定「游戏 iframe」，默认 `#game`：画面固定取同源 iframe 里的 canvas。
  （`shellSelector` 现在只用于播放壳整页全屏，不再参与采集。）
- 前端资源是内联注入的 `<style>/<script>`，宿主只需要在播放壳里放好按钮/弹窗的插入位置。
- 宿主可选提供 `window.__webmcPlay.setFull(true|false)`：直播间要用「整页全屏」时会优先调它
  （宿主自己管 `.full` 类与按钮文案），没有就走内部的退化实现。
- `window.__webmcLiveDebug()` 是排障钩子（推流中返回状态、字节数、编码器/序列头状态）。

## 冒烟脚本

`scripts/live-smoke/`（假客户端 + 无头浏览器 CDP + ffmpeg 收流）能复现「点直播 → 出流」全链路，
见该目录 README；CI 不跑它（需要浏览器与 ffmpeg）。
