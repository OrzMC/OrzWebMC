package orzmc.webmc.live.provider

/**
 * 推流地址校验：只允许 rtmp/rtmps，且主机必须命中白名单（防 SSRF：不能让浏览器借服务端去连内网）。
 *
 * 白名单项支持精确主机或 `*.example.com` 后缀；匹配时要求点号边界，避免 `evilbilivideo.com` 命中。
 */
object TargetUrl {

    const val SCHEME_RTMP = "rtmp"
    const val SCHEME_RTMPS = "rtmps"
    const val DEFAULT_PORT = 1935
    const val DEFAULT_TLS_PORT = 443

    sealed interface Verdict {
        data class Ok(val url: String, val host: String) : Verdict
        data class Invalid(val reason: String) : Verdict
    }

    fun validate(raw: String, allowedHosts: Set<String>): Verdict {
        val url = raw.trim()
        if (url.isEmpty()) return Verdict.Invalid("推流地址为空")
        if (url.any { it.isWhitespace() }) return Verdict.Invalid("推流地址不能包含空白字符")

        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme != SCHEME_RTMP && scheme != SCHEME_RTMPS) {
            return Verdict.Invalid("只支持 rtmp:// 或 rtmps:// 推流地址")
        }
        val rest = url.substring(scheme.length + 3)
        if (rest.contains('@')) return Verdict.Invalid("推流地址不能包含用户信息")
        val authority = rest.substringBefore('/')
        val host = authority.substringBefore(':').lowercase()
        if (host.isEmpty()) return Verdict.Invalid("推流地址缺少主机名")
        val portPart = authority.substringAfter(':', "")
        if (portPart.isNotEmpty() && portPart.toIntOrNull()?.let { it in 1..65535 } != true) {
            return Verdict.Invalid("推流地址端口非法")
        }
        if (!hostAllowed(host, allowedHosts)) {
            return Verdict.Invalid(
                "该推流主机不在允许列表内：$host" +
                    "（如果你设置过 WEBMC_STREAM_ALLOWED_HOSTS，它会**覆盖**默认白名单，把该主机加进去即可）",
            )
        }
        if (rest.substringAfter('/', "").isBlank()) {
            return Verdict.Invalid("推流地址缺少应用名/串流密钥")
        }
        return Verdict.Ok(url, host)
    }

    fun hostAllowed(host: String, allowedHosts: Set<String>): Boolean {
        val h = host.lowercase().trimEnd('.')
        return allowedHosts.any { rule ->
            val r = rule.lowercase().trim().trimEnd('.')
            when {
                r.isEmpty() -> false
                r.startsWith("*.") -> h.length > r.length - 1 && h.endsWith(r.substring(1))
                else -> h == r
            }
        }
    }

    /** 日志/错误里使用的脱敏地址：保留 scheme://host[:port]，其余一律掩掉。 */
    fun redact(url: String): String {
        val scheme = url.substringBefore("://", "")
        if (scheme.isEmpty()) return "***"
        val rest = url.substringAfter("://")
        val authority = rest.substringBefore('/')
        return "$scheme://$authority/***"
    }

    /** 解析出连接所需的 scheme / host / port / app / 推流名（streamName 可能以 `?` 开头）。 */
    fun split(url: String): RtmpTarget {
        val scheme = url.substringBefore("://").lowercase()
        val rest = url.substringAfter("://")
        val authority = rest.substringBefore('/')
        val path = rest.substringAfter('/', "")
        val host = authority.substringBefore(':')
        val port = authority.substringAfter(':', "")
            .toIntOrNull()
            ?: if (scheme == SCHEME_RTMPS) DEFAULT_TLS_PORT else DEFAULT_PORT
        val app = path.substringBefore('/')
        val streamName = path.substringAfter('/', "")
        return RtmpTarget(
            tls = scheme == SCHEME_RTMPS,
            host = host,
            port = port,
            app = app,
            streamName = streamName,
        )
    }

    data class RtmpTarget(
        val tls: Boolean,
        val host: String,
        val port: Int,
        val app: String,
        val streamName: String,
    )
}
