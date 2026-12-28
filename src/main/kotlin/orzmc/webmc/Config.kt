package orzmc.webmc

import orzmc.webmc.live.LiveRelayConfig
import java.nio.file.Path

/** 运行配置：优先环境变量；容器镜像只需挂载 /data 与少量环境变量。 */
data class Config(
    val host: String,
    val port: Int,
    val dataDir: Path,
    val cacheDir: Path,
    val defaultVersion: String?,
    val frameAncestors: String,
    val accessToken: String?,
    val corsOrigin: String,
    val publicBaseUrl: String?,
    /** 首页「服务器地址」下拉可选项（常用地址，允许直接输入其它地址）。 */
    val serverPresets: List<String> = emptyList(),
    /** 首页「服务器地址」默认值；为空则不预填。 */
    val defaultServer: String? = null,
    /** 直播配置；null = 未启用（不注册路由、不渲染入口）。 */
    val live: LiveRelayConfig? = null,
) {
    companion object {
        fun fromEnv(): Config {
            val port = env("WEBMC_PORT")?.toIntOrNull() ?: 8300
            val accessToken = env("WEBMC_ACCESS_TOKEN")?.takeIf { it.isNotBlank() }
            val defaultServer = env("WEBMC_DEFAULT_SERVER")?.trim()?.takeIf { it.isNotBlank() }
            val serverPresets = buildList {
                if (defaultServer != null) add(defaultServer)
                csv("WEBMC_SERVER_PRESETS")?.let { addAll(it) }
            }.distinct()
            return Config(
                host = env("WEBMC_HOST") ?: "0.0.0.0",
                port = port,
                dataDir = Path.of(env("WEBMC_DATA_DIR") ?: "/data/versions"),
                cacheDir = Path.of(env("WEBMC_CACHE_DIR") ?: (System.getProperty("java.io.tmpdir") + "/webmc-cache")),
                defaultVersion = env("WEBMC_DEFAULT_VERSION")?.takeIf { it.isNotBlank() },
                frameAncestors = env("WEBMC_FRAME_ANCESTORS")?.takeIf { it.isNotBlank() } ?: "*",
                accessToken = accessToken,
                corsOrigin = env("WEBMC_CORS_ORIGIN")?.takeIf { it.isNotBlank() } ?: "*",
                publicBaseUrl = env("WEBMC_PUBLIC_BASE_URL")?.trimEnd('/')?.takeIf { it.isNotBlank() },
                serverPresets = serverPresets,
                defaultServer = defaultServer,
                live = liveFromEnv(accessToken),
            )
        }

        /**
         * 直播开关（三层里的「运行期」一层）：
         * - `WEBMC_LIVE_ENABLED=0` 强制关闭；`=1` 强制开启（仍需令牌，否则内部会自行关闭）；
         * - 不设置时 auto：配了 `WEBMC_STREAM_TOKEN`（或复用 `WEBMC_ACCESS_TOKEN`）才启用。
         */
        private fun liveFromEnv(accessToken: String?): LiveRelayConfig? {
            val streamToken = env("WEBMC_STREAM_TOKEN")?.takeIf { it.isNotBlank() } ?: accessToken
            val toggle = env("WEBMC_LIVE_ENABLED")?.trim()?.lowercase()
            val enabled = when (toggle) {
                "0", "false", "no", "off" -> false
                null, "" -> streamToken != null
                else -> true
            }
            if (!enabled) return null
            return LiveRelayConfig(
                token = streamToken,
                allowedHosts = csv("WEBMC_STREAM_ALLOWED_HOSTS")
                    ?.map { it.lowercase() }
                    ?.takeIf { it.isNotEmpty() }
                    ?.toSet()
                    ?: LiveRelayConfig.DEFAULT_ALLOWED_HOSTS,
                providers = csv("WEBMC_LIVE_PROVIDERS")?.toSet() ?: emptySet(),
                maxSessions = env("WEBMC_STREAM_MAX_SESSIONS")?.toIntOrNull()?.coerceIn(1, 8) ?: 2,
                maxSessionsPerIp = env("WEBMC_STREAM_MAX_SESSIONS_PER_IP")?.toIntOrNull()?.coerceIn(1, 8) ?: 1,
                maxHeight = env("WEBMC_STREAM_MAX_HEIGHT")?.toIntOrNull()?.coerceIn(360, 2160) ?: 1080,
                maxBitrateKbps = env("WEBMC_STREAM_MAX_BITRATE")?.toIntOrNull()?.coerceIn(500, 20_000) ?: 9000,
                // 抖动容忍：队列满不再断流，只会丢到下一个关键帧（默认 8 MB ≈ 9 秒）
                queueBytes = (env("WEBMC_STREAM_QUEUE_MB")?.toIntOrNull()?.coerceIn(1, 64) ?: 8) * 1024 * 1024,
                // 把浏览器的突发摊平再发给平台（关键帧是平均帧的 20 倍，X 缓冲薄会被灌卡）
                pace = env("WEBMC_STREAM_PACE")?.trim() != "0",
            )
        }

        private fun csv(name: String): List<String>? =
            env(name)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }
    }
}

private fun env(name: String): String? = System.getenv(name)
