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
    private val startedAt = System.currentTimeMillis()

    /**
     * 宿主可选注入的额外指标（例如日志目录大小、磁盘余量）。
     * 本模块不认识这些概念，但会把结果原样并进 [metrics]，给诊断面板显示。
     */
    @Volatile
    var metricsExtra: (() -> Map<String, Any?>)? = null

    /**
     * 前端资源的构建号（内容哈希）。
     *
     * 用途：服务端升级后，**还开着的旧页面**能自己发现「我加载的 JS 已经过时」并提示刷新。
     * 只做提示、不自动刷新 —— 正在推流时刷新会把直播打断。
     */
    val buildId: String by lazy {
        runCatching {
            val text = buildString {
                append(read("live.js"))
                append(read("live.css"))
                append(read("live-dialog.html")).append(read("live-button.html"))
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
            digest.take(6).joinToString("") { "%02x".format(it) }
        }.getOrElse { "unknown" }
    }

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

    /**
     * 运行时资源指标（诊断面板用）。回答一个问题：**服务是不是在漏资源**。
     *
     * - JVM：堆、线程总数、**会话线程数**（会话结束后应归零）、fd、CPU；
     * - 会话表：总数 / 活跃 / 同 IP 条目 / 待用 nonce（三项都该随会话回收归零）；
     * - 待发队列、重新对齐次数、重连失败次数（上行/网络是否吃紧）；
     * - 宿主注入的扩展指标（日志目录大小、磁盘余量）。
     */
    fun metrics(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        out.putAll(RuntimeMetrics.collect(System.currentTimeMillis() - startedAt))
        out["sessions"] = sessions.metrics()
        out["enabled"] = enabled
        metricsExtra?.let { extra -> runCatching { extra() }.getOrNull()?.let { out.putAll(it) } }
        return out
    }

    fun renderButtonHtml(): String =
        if (!enabled) "" else read("live-button.html")

    fun renderDialogHtml(): String =
        if (!enabled) "" else read("live-dialog.html")

    fun renderStyles(): String =
        if (!enabled) "" else "<style>" + read("live.css") + "</style>"

    /** 静态资源基路径（`GET /live/assets/{name}`）。 */
    val assetBase: String get() = "/live/assets"

    /** 静态资源内容与 Content-Type；不在白名单里返回 null。 */
    fun asset(name: String): Pair<String, String>? = when (name) {
        "live.js" -> read("live.js") to "application/javascript; charset=utf-8"
        "live.css" -> read("live.css") to "text/css; charset=utf-8"
        "live-dialog.html" -> read("live-dialog.html") to "text/html; charset=utf-8"
        "live-button.html" -> read("live-button.html") to "text/html; charset=utf-8"
        "config.json" -> clientConfigJson() to "application/json; charset=utf-8"
        // 不内联的宿主：<script src="/live/assets/config.js"></script> 即可拿到配置
        "config.js" -> ("window.__webmcLive=" + clientConfigJson() + ";") to "application/javascript; charset=utf-8"
        else -> null
    }

    /**
     * 客户端配置（平台清单 / 上限 / 选择器）。
     * 内联注入与 `GET /live/assets/config.json` 共用一份，方便别的项目不内联也能用。
     */
    fun clientConfigJson(): String {
        if (!enabled) return "{}"
        val clientConfig = LiveClientConfig(
            iframeSelector = config.iframeSelector,
            shellSelector = config.shellSelector,
            barSelector = config.barSelector,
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
            requireToken = true,
            build = buildId,
        )
        return json.encodeToString(LiveClientConfig.serializer(), clientConfig)
    }

    /** 前端脚本：先注入配置（平台清单/上限），再放采集与 FLV 封装实现。 */
    fun renderScript(): String {
        if (!enabled) return ""
        return buildString {
            append("<script>window.__webmcLive=")
            append(clientConfigJson())
            append(";</script>\n<script>")
            append(read("live.js"))
            append("</script>")
        }
    }

    /** 不内联时宿主可以直接引这几个标签（配合自己放按钮/弹窗的挂载点）。 */
    fun renderAssetLinks(): String =
        if (!enabled) "" else buildString {
            append("<link rel=\"stylesheet\" href=\"").append(assetBase).append("/live.css\">\n")
            append("<script src=\"").append(assetBase).append("/config.js\"></script>\n")
            append("<script src=\"").append(assetBase).append("/live.js\" defer></script>")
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
    /** 宿主工具栏选择器（自动隐藏用）。 */
    val barSelector: String = ".play-bar",
    /** 直播 API 前缀（反代到子路径时可改）。 */
    val apiBase: String = "/live",
    /** 静态资源前缀。 */
    val assetBase: String = "/live/assets",
    /** 前端是否需要带 X-Live-Token。 */
    val requireToken: Boolean = true,
    /** 前端资源构建号（内容哈希）；服务端升级后旧页面据此提示刷新。 */
    val build: String = "",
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
