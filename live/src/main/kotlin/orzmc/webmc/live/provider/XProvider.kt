package orzmc.webmc.live.provider

/**
 * X（Twitter）直播。
 *
 * X Live Producer 给的是「服务器地址 + 串流密钥」，但不同版本/地区给的形态不完全一致，
 * 用户手上可能只有其中一种，所以这里**同一个输入框接受三种写法**：
 *
 * 1. 完整地址（推荐，复制粘贴即可）：`rtmps://ingest-a.twimg.com:443/live/<key>`
 * 2. 只有「服务器地址 + 密钥」拼在一起：`ingest-a.twimg.com:443/live/<key>`（自动补 `rtmps://`）
 * 3. 只有密钥：自动拼成 `rtmps://<默认主机>:443/live/<key>`
 *
 * 主机仍要过 [TargetUrl] 的白名单（默认放行 `*.twimg.com` / `live-api-s.twimg.com` / `*.pscp.tv`），
 * 换成别的主机时由运维加 `WEBMC_STREAM_ALLOWED_HOSTS`。
 */
class XProvider(
    override val maxHeight: Int,
    override val maxFps: Int,
    override val maxBitrateKbps: Int,
    private val defaultHost: String = DEFAULT_HOST,
    private val defaultPort: Int = 443,
    private val defaultApp: String = "live",
) : StreamProvider {

    override val id = "x"
    override val name = "X（Twitter）直播"
    override val keyLabel = "推流地址 / 串流密钥"
    override val keyHint = "整段粘贴 rtmps://ingest-….twimg.com:443/live/<key>，或只填 <key>"
    override val helpUrl = "https://studio.x.com/"
    override val note = "X 只接受 RTMPS（443）。在 X 的直播后台复制「串流地址」和「串流密钥」：" +
        "两种都能直接粘进来（完整地址原样使用，只填密钥则自动拼默认地址）。"

    /** 只有密钥时用的默认完整前缀，方便前端/文档展示。 */
    val defaultPrefix: String get() = "rtmps://$defaultHost:$defaultPort/$defaultApp/"

    override fun ingestUrl(key: String): String {
        val v = key.trim()
        if (v.isEmpty()) return ""
        val lower = v.lowercase()
        // 1) 完整地址：原样使用（白名单仍会校验主机）
        if (lower.startsWith("rtmp://") || lower.startsWith("rtmps://")) return v
        // 2) 省略了 scheme，但看起来是「host[:port]/app/key」
        if (!v.contains(' ') && v.contains('/') && v.contains('.')) {
            // 只有一段路径（形如 "abc/def"）时不像 host，交给下面按密钥处理
            if (looksLikeHostPath(v)) return "rtmps://$v"
        }
        // 3) 只有密钥
        return defaultPrefix + v
    }

    /** `host[:port]/path...` 形态：第一段里有点号或冒号（`ingest-a.twimg.com` / `1.2.3.4:443`）。 */
    private fun looksLikeHostPath(v: String): Boolean {
        val first = v.substringBefore('/')
        if (first.isEmpty()) return false
        val host = first.substringBefore(':')
        return host.contains('.') && !host.startsWith('.') && !host.contains("..")
    }

    private companion object {
        const val DEFAULT_HOST = "ingest-a.twimg.com"
    }
}
