# 在别的项目里复用（宿主视角）

组件本身不假设宿主长什么样：**服务端只依赖 Ktor 的路由/WebSocket 层，前端只依赖你自己的配置**。
下面三种接入方式按需要挑一种。

## 方式 A：内联注入（webmc 用的就是这种）

```kotlin
val live = LiveRelay(config)                      // token 为空 = 关闭
live.install(application)                         // 1. 挂 /live/api/* + /live/ingest/*
html.append(live.renderStyles())                  // 2. <style>…</style>
html.append(live.renderButtonHtml())              //    工具栏按钮（#live）
html.append(live.renderDialogHtml())              //    弹窗/诊断浮层/悬浮条
html.append(live.renderScript())                  //    <script> 配置 + 实现
```

## 方式 B：静态资源（不内联，任何后端都能用）

```kotlin
live.install(application)                         // 提供 GET /live/assets/*
```

```html
<link rel="stylesheet" href="/live/assets/live.css">
<script src="/live/assets/config.js"></script>    <!-- 平台清单/上限/选择器 -->
<script src="/live/assets/live.js" defer></script>
<!-- 自己放一个挂载点，三个元素必须存在 -->
<button id="live"></button>
<dialog id="live-dialog"><form id="live-form"></form></dialog>
```

资源清单：

| 路径 | 类型 | 说明 |
|---|---|---|
| `/live/assets/live.js` | JS | 采集 + 编码 + FLV 封装 + UI 逻辑 |
| `/live/assets/live.css` | CSS | 全部样式（自带 `.live-` 前缀，不污染宿主） |
| `/live/assets/live-dialog.html` | HTML 片段 | 弹窗 / 诊断浮层 / 推流悬浮条 |
| `/live/assets/live-button.html` | HTML 片段 | 工具栏的「直播」按钮 |
| `/live/assets/config.js` | JS | `window.__webmcLive = {…}` |
| `/live/assets/config.json` | JSON | 同上，给需要 JSON 的宿主 |

## 方式 C：只要推流内核（不用前端、不用 Ktor）

```kotlin
val sessions = SessionManager(LiveRelayConfig(token = "…"))
val created = sessions.create(CreateSessionRequest("bilibili", "?streamname=…&key=…"), clientIp)
val session = sessions.consumeNonce((created as CreateSessionResult.Ok).nonce)!!
session.start()                 // 连接平台
session.feed(flvBytes)          // 你从浏览器/文件/别处拿到的 FLV tag 字节
session.stop()
```

换成别的框架：自己做「HTTP 建会话 + WebSocket 收字节」，剩下的 `provider/ flv/ rtmp/ session/`
与框架无关（`ktor/` 是唯一绑定层，可以整包删掉）。

## 前端配置项（`window.__webmcLive`）

| 字段 | 默认 | 说明 |
|---|---|---|
| `providers` / `maxSessions` | 服务端注入 | 平台清单与上限（**必填**） |
| `iframeSelector` | `#game` | 游戏 iframe（画面取它里面的 `<canvas>`） |
| `shellSelector` | `#shell` | 播放壳容器（判断全屏、切 `.full`） |
| `barSelector` | `.play-bar` | 顶部工具栏（全屏时自动隐藏用；找不到就跳过） |
| `apiBase` | `/live` | API 前缀（反代到子路径时改） |
| `assetBase` | `/live/assets` | 静态资源前缀 |
| `token` | URL `?token=` | 访问令牌（`requireToken=false` 时不需要） |
| `i18n` | `{}` | 覆盖文案，见下 |
| `fullscreen` | 无 | `{ set(bool), is(): boolean }`：宿主自己的全屏实现（CSS 全屏也能用） |

### 全屏钩子（可选，但推荐）

```js
window.__webmcLive.fullscreen = {
  set(on) { document.getElementById('shell').classList.toggle('full', on); /* 你自己的全屏逻辑 */ },
  is() { return document.getElementById('shell').classList.contains('full'); },
};
```

没有这个钩子时按顺序退化：`window.__webmcPlay.isFull()` → `document.fullscreenElement` → 壳上的 `.full` 类。

### 文案（i18n）

默认中文；宿主可覆盖任意键，没覆盖的回落默认：

```js
window.__webmcLive.i18n = { 'dialog.start': 'Go live', 'btn.stop': 'Stop' };
```

HTML 用 `data-i18n="key"` / `data-i18n-ph="key"` 标注；JS 用 `t('key')`。

### 宿主需要提供的 DOM

| 元素 | 必需 | 说明 |
|---|---|---|
| 按钮 `#live` | ✅ | 点它开播（本模块会加 `.live-launch`，推流中自动隐藏） |
| 弹窗 `#live-dialog` + 表单 `#live-form` | ✅ | 本模块填充内容 |
| 凭据弹窗 `#live-auth-dialog` + 表单 `#live-auth-form` | 推荐 | 点击直播按钮时若缺少/无效访问凭据，先在此输入并验证；缺省时退回到开播弹窗报错 |
| 顶部工具栏（`barSelector`） | 可选 | 全屏时本模块会加 `.live-bar` 并做自动隐藏 |
| 播放壳（`shellSelector`） | 可选 | 判断全屏状态 |

本模块只会给自己的元素加类（`.live-*`）和给 `<body>` 加状态类（`live-full` / `live-streaming`），
不会改动宿主元素的既有类名。
