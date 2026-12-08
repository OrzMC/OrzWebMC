package orzmc.webmc.live

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import orzmc.webmc.live.ktor.liveRoutes
import orzmc.webmc.live.provider.ProviderCatalog
import orzmc.webmc.live.session.SessionManager
import org.slf4j.LoggerFactory
import java.io.Closeable
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 直播能力的门面：宿主只需要 3 个调用 ——
 *
 * ```
 * val live = LiveRelay(config)        // 1. 配置（token 为空即关闭）
 * live.install(application)           // 2. 注册路由与 WebSocket
 * page.append(live.renderButtonHtml(), live.renderDialogHtml(), live.renderScript())  // 3. 前端片段
 * ```
 *
 * 依赖方向只有「宿主 → 本模块」，本模块不 import 宿主的任何类型，可作为独立组件复用到其它项目
 * （见 `live/README.md`；`./gradlew :live:publishToMavenLocal` 产出 `orzmc.webmc:webmc-live`）。
 */
class LiveRelay(
    val config: LiveRelayConfig,
    val catalog: ProviderCatalog = ProviderCatalog.default(config),
    val sessions: SessionManager = SessionManager(config, catalog),
) : Closeable {

    private val log = LoggerFactory.getLogger(LiveRelay::class.java)
    private val json = Json { encodeDefaults = true }

    val enabled: Boolean get() = config.enabled

    fun install(app: Application) {
        if (!enabled) {
            log.info("live disabled (no token configured)")
            return
        }
        if (app.pluginOrNull(WebSockets) == null) {
            app.install(WebSockets) {
                pingPeriodMillis = 15_000
                timeoutMillis = 30_000
                maxFrameSize = MAX_FRAME_BYTES
                masking = false
            }
        }
        app.routing { liveRoutes(this@LiveRelay) }
        // 回收「建了会但没有连 WS」的残留（用户取消屏幕共享、关闭页面等）。
        val watchdog = app.launch {
            while (isActive) {
                delay(15_000)
                sessions.sweepExpired()
            }
        }
        app.environment.monitor.subscribe(ApplicationStopped) {
            watchdog.cancel()
            close()
        }
        log.info(
            "live enabled: providers={} allowedHosts={} maxSessions={}",
            catalog.all().joinToString(",") { it.id },
            config.allowedHosts.joinToString(","),
            config.maxSessions,
        )
    }

    /** 供宿主健康检查使用。 */
    fun status(): Map<String, Any> = mapOf(
        "enabled" to enabled,
        "providers" to catalog.all().map { it.id },
        "sessions" to sessions.stats(),
    )

    fun renderButtonHtml(): String =
        if (!enabled) "" else read("live-button.html")

    fun renderDialogHtml(): String =
        if (!enabled) "" else read("live-dialog.html")

    fun renderStyles(): String =
        if (!enabled) "" else "<style>" + read("live.css") + "</style>"

    /** 前端脚本：先注入配置（平台清单/上限），再放采集与 FLV 封装实现。 */
    fun renderScript(): String {
        if (!enabled) return ""
        val clientConfig = LiveClientConfig(
            iframeSelector = config.iframeSelector,
            shellSelector = config.shellSelector,
            defaultProvider = config.defaultProvider,
            providers = catalog.all().map {
                LiveProviderDto(
                    id = it.id,
                    name = it.name,
                    keyLabel = it.keyLabel,
                    keyHint = it.keyHint,
                    helpUrl = it.helpUrl,
                    maxHeight = it.maxHeight,
                    maxFps = it.maxFps,
                    maxBitrateKbps = it.maxBitrateKbps,
                    note = it.note,
                )
            },
            maxSessions = config.maxSessions,
        )
        return buildString {
            append("<script>window.__webmcLive=")
            append(json.encodeToString(LiveClientConfig.serializer(), clientConfig))
            append(";</script>\n<script>")
            append(read("live.js"))
            append("</script>")
        }
    }

    override fun close() = sessions.close()

    private fun read(name: String): String =
        LiveRelay::class.java.getResourceAsStream("/orzmc/webmc/live/$name")
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: run {
                log.warn("live resource missing: {}", name)
                ""
            }

    private companion object {
        const val MAX_FRAME_BYTES = 16L * 1024 * 1024
    }
}

@Serializable
internal data class LiveClientConfig(
    val providers: List<LiveProviderDto>,
    val maxSessions: Int,
    val defaultProvider: String = "youtube",
    val iframeSelector: String = "#game",
    val shellSelector: String = "#shell",
)

@Serializable
internal data class LiveProviderDto(
    val id: String,
    val name: String,
    val keyLabel: String,
    val keyHint: String,
    val helpUrl: String,
    val maxHeight: Int,
    val maxFps: Int,
    val maxBitrateKbps: Int,
    val note: String,
)
