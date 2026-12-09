package orzmc.webmc.live.provider

/**
 * X（Twitter）直播。
 *
 * 现行规则（2026-12，X Live Studio → 管理源 → 编码器设置）：
 *
 * ```
 * 串流码：<key>
 * RTMPS：rtmps://b.live.x.com/x
 * 推荐：1920×1080 / 视频 9.0 Mbps / 30fps / 音频 128 kbps
 * ```
 *
 * X 给的是「服务器地址 + 串流码」两个字段（OBS 里填 URL + Stream Key，等价于
 * `rtmps://b.live.x.com/x/<key>`）。用户可能只拿到串流码，也可能连地址一起复制，
 * 所以同一个输入框接受三种写法：
 *
 * 1. 完整地址：`rtmps://b.live.x.com/x/<key>`（原样使用）
 * 2. 只有串流码：`<key>` → 拼 `rtmps://b.live.x.com/x/<key>`
 * 3. 省略 scheme 的 `b.live.x.com/x/<key>` → 补 `rtmps://`
 *
 * X **只接受 RTMPS**（TLS 443）。主机仍要过 [TargetUrl] 白名单（默认放行 `*.live.x.com`，
 * 以及历史入口 `*.twimg.com`）；换成别的主机时由运维加 `WEBMC_STREAM_ALLOWED_HOSTS`。
 */
class XProvider(
    override val maxHeight: Int,
    override val maxFps: Int,
    override val maxBitrateKbps: Int,
    private val defaultHost: String = DEFAULT_HOST,
    /** null = 不写端口（RTMPS 默认 443）；写出来也行，但要和用户复制的地址一致更好懂。 */
    private val defaultPort: Int? = null,
    private val defaultApp: String = "x",
) : StreamProvider {

    override val id = "x"
    override val name = "X（Twitter）直播"
    override val keyLabel = "串流码 / 推流地址"
    override val keyHint = "只填「串流码」即可；也可整段粘 rtmps://b.live.x.com/x/<key>"
    override val helpUrl = "https://x.com/i/live-studio/sources"
    override val note = "X 的 Live Studio →「管理源」→ 编码器设置里复制「串流码」（也可以整段粘 RTMPS 地址）。" +
        "X 只接受 RTMPS；推荐 1920×1080 / 30fps / 视频 9 Mbps / 音频 128 kbps。"

    /** 只有串流码时用的默认完整前缀，方便前端/文档展示。 */
    val defaultPrefix: String
        get() = "rtmps://$defaultHost" + (defaultPort?.let { ":$it" } ?: "") + "/$defaultApp/"

    override fun ingestUrl(key: String): String {
        val v = key.trim()
        if (v.isEmpty()) return ""
        val lower = v.lowercase()
        // 1) 完整地址：原样使用（白名单仍会校验主机）
        if (lower.startsWith("rtmp://") || lower.startsWith("rtmps://")) return v
        // 2) 省略了 scheme，但看起来是「host[:port]/app/key」
        if (!v.contains(' ') && v.contains('/') && looksLikeHostPath(v)) return "rtmps://$v"
        // 3) 只有串流码
        return defaultPrefix + v
    }

    /** `host[:port]/path...` 形态：第一段里有点号或冒号（`b.live.x.com` / `1.2.3.4:443`）。 */
    private fun looksLikeHostPath(v: String): Boolean {
        val first = v.substringBefore('/')
        if (first.isEmpty()) return false
        val host = first.substringBefore(':')
        return host.contains('.') && !host.startsWith('.') && !host.contains("..")
    }

    private companion object {
        /** 2026-12 起 X 的默认入口（地区变体形如 a/b.live.x.com，已由 `*.live.x.com` 白名单覆盖）。 */
        const val DEFAULT_HOST = "b.live.x.com"
    }
}
