# OrzWebMC 文档索引

<img src="../src/main/resources/branding/icon.svg" width="72" height="72" alt="OrzWebMC 项目图标">

> 本仓现在的主线是 **Web 客户端托管服务**（自部署入口/深链/外嵌，不含客户端本体）；
> Eaglercraft 原理与「自研协议网关」调研保留为背景/暂缓方案。
> 服务端运维细节在 `OrzMCDeploy`，玩家入口在 `OrzMCSite`，不在这里重复。

| 文档 | 状态 | 读者 | 内容 |
|:--|:--|:--|:--|
| [branding.md](branding.md) | 生效 | 维护者 | 项目图标源、PNG、ICO 与 Web 接入 |
| [client-hosting-service.md](client-hosting-service.md) | **可运行（2026-11-22）** | 部署 / 集成 | **Web 客户端托管服务**：数据目录/版本发现、`/play` 深链、`/embed`、API、Docker、与 site/OrzMCDeploy 集成 |
| [live-streaming.md](live-streaming.md) | **可用（2026-12-08）** | 部署 / 开发者 | **直播推流**：客户端 WebCodecs 编码 + 服务端 RTMP 字节泵；平台配置（B 站/YouTube）、能力矩阵、开关与安全 |
| [eaglercraft-internals.md](eaglercraft-internals.md) | P0 完成（2026-11-22） | 所有人 | **原理拆解**：两代客户端、传输层、握手、登录时序、服务端参考实现、能力/皮肤/语音、限制与陷阱 |
| [protocol-spec.md](protocol-spec.md) | 草案（待真机补 v5 细节） | 实现者 | **网关协议规范**：状态机、字节级帧格式、版本差异、MC 登录处理、错误码、验收向量 |
| [gateway-design.md](gateway-design.md) | 草案（待维护者决策） | 决策者 / 实现者 | **方案与实施**：候选对比、推荐架构、路由/身份/安全、技术选型、里程碑、验收、风险 |
| [deployment.md](deployment.md) | 契约/预演（P1 前） | 部署 / 运维 | **部署手册**：两种拓扑、端口/防火墙、后端/Velocity/网关/Caddy 配置、上线顺序、验收、排障、回滚 |
| [self-hosted-client.md](self-hosted-client.md) | 已验证（2026-11-22） | 运维 / 决策者 | **自托管客户端兜底**：官方站不可用时的备用入口；官方 26.3 资产、patch joinServer、Caddy 托管、首次档案/用户名确认、版本策略、ARR/EULA 风险 |
| [references.md](references.md) | 持续更新 | 所有人 | 上游源码位置（`file:line`）、实测证据、复现命令、外部资料 |

## 阅读顺序

1. 只想「知道能不能做」→ 本页 + README §1/§4。
2. 要**评审方案**→ `gateway-design.md`（尤其 §3 与 §14 决策清单）。
3. 要**动手实现**→ `protocol-spec.md` → `eaglercraft-internals.md` §3–§6 → `references.md`。

## 文档约定

- 每条关键事实标注证据等级：
  - **[实测]**：我们自己在真机/无头浏览器/抓包上验证过（附脚本或日志位置）。
  - **[源码]**：上游开源代码可直接读到（附仓库 + 文件）。
  - **[推断]**：由协议/代码推导，尚未端到端验证——实现时必须补测。
- 日期一律写绝对日期（`2026-11-22`），不写「最近」。
