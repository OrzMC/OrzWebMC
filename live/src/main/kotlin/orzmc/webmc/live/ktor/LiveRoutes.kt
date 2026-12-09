package orzmc.webmc.live.ktor

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import io.ktor.util.pipeline.PipelineContext
import kotlinx.coroutines.delay
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import orzmc.webmc.live.LiveRelay
import orzmc.webmc.live.provider.StreamProvider
import orzmc.webmc.live.session.CreateSessionRequest
import orzmc.webmc.live.session.CreateSessionResult
import orzmc.webmc.live.session.LiveSession
import orzmc.webmc.live.session.SessionState
import orzmc.webmc.live.session.StreamTarget
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Ktor 绑定层：只有这一层依赖 Web 框架，`rtmp/`、`session/`、`provider/` 都与框架无关。
 *
 * 路由（全部挂在 `/live` 下）：
 * - `GET  /live/api/providers`       平台目录与上限（需令牌）
 * - `POST /live/api/sessions`        创建会话，返回一次性 ingest 路径（需令牌）
 * - `DELETE /live/api/sessions/{id}` 主动停止（需令牌）
 * - `WS   /live/ingest/{nonce}`      推流数据入口（nonce 一次性，60 秒内有效）
 */
internal fun Route.liveRoutes(relay: LiveRelay) {
    val log = LoggerFactory.getLogger("orzmc.webmc.live")
    val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    route("/live") {
        // 静态资源：宿主可以直接 <link>/<script> 引用，不必内联。
        // config.json 是客户端配置（平台清单/选择器），与内联注入的内容一致。
        get("/assets/{name}") {
            val name = call.parameters["name"].orEmpty()
            val asset = relay.asset(name)
            if (asset == null) {
                call.respondText("not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
                return@get
            }
            // 必须每次回源校验：这些资源随服务端一起升级，缓存 5 分钟会让「刷新了还是旧代码」。
            // 文件很小（80 KB 左右），本地回源代价可以忽略。
            call.response.headers.append(HttpHeaders.CacheControl, "no-cache")
            call.respondText(asset.first, ContentType.parse(asset.second))
        }

        get("/api/providers") {
            if (!call.requireLiveToken(relay)) return@get
            call.respondJson(
                json.encodeToString(
                    ProvidersResponse.serializer(),
                    ProvidersResponse(
                        providers = relay.catalog.all().map { it.toDto() },
                        maxSessions = relay.config.maxSessions,
                        activeSessions = relay.sessions.activeCount(),
                        ingestPath = "/live/ingest/",
                    ),
                ),
            )
        }

        // 运行时资源指标（诊断面板用）：线程/fd/堆/会话表/队列/日志目录。
        // 只需要令牌，不含任何密钥或推流地址 —— 但也只给持有令牌的人看。
        get("/api/metrics") {
            if (!call.requireLiveToken(relay)) return@get
            val body = buildString {
                append('{')
                var first = true
                relay.metrics().forEach { (k, v) ->
                    if (!first) append(',')
                    first = false
                    append(quoteJson(k)).append(':').append(jsonValue(v))
                }
                append('}')
            }
            call.respondJson(body)
        }

        post("/api/sessions") {
            if (!call.requireLiveToken(relay)) return@post
            val body = runCatching { json.decodeFromString(CreateSessionBody.serializer(), call.receiveText()) }
                .getOrElse {
                    call.respondJson(json.encodeToString(ErrorResponse.serializer(), ErrorResponse("请求格式错误")), HttpStatusCode.BadRequest)
                    return@post
                }
            val result = relay.sessions.create(
                CreateSessionRequest(
                    provider = body.provider.orEmpty(),
                    key = body.key.orEmpty(),
                    targets = body.targets.orEmpty().map { StreamTarget(it.provider, it.key) },
                    height = body.height,
                    fps = body.fps,
                    bitrateKbps = body.bitrateKbps,
                    audio = body.audio,
                    replace = body.replace,
                ),
                call.clientIp(),
            )
            when (result) {
                is CreateSessionResult.Ok -> {
                    val session = result.session
                    call.respondJson(
                        json.encodeToString(
                            CreateSessionResponse.serializer(),
                            CreateSessionResponse(
                                id = session.id,
                                provider = session.providers.joinToString("+") { it.id },
                                ingestPath = "/live/ingest/${result.nonce}",
                                expiresInSec = relay.config.nonceTtl.inWholeSeconds.toInt(),
                                height = session.height,
                                fps = session.fps,
                                bitrateKbps = session.bitrateKbps,
                            ),
                        ),
                        HttpStatusCode.Created,
                    )
                }
                is CreateSessionResult.Rejected -> {
                    log.info("live session rejected: {} {}", result.status, result.message)
                    call.respondJson(
                        json.encodeToString(ErrorResponse.serializer(), ErrorResponse(result.message)),
                        HttpStatusCode.fromValue(result.status),
                    )
                }
            }
        }

        // 运维/排障用：当前所有会话的实时统计（含已收到多少字节）。
        get("/api/sessions") {
            if (!call.requireLiveToken(relay)) return@get
            call.respondJson(
                json.encodeToString(
                    SessionsResponse.serializer(),
                    SessionsResponse(relay.sessions.stats().map { it.toDto() }),
                ),
            )
        }

        delete("/api/sessions/{id}") {
            if (!call.requireLiveToken(relay)) return@delete
            val id = call.parameters["id"]
            val removed = relay.sessions.stop(id.orEmpty())
            call.respondJson(
                json.encodeToString(StoppedResponse.serializer(), StoppedResponse(removed)),
                if (removed) HttpStatusCode.OK else HttpStatusCode.NotFound,
            )
        }

        webSocket("/ingest/{nonce}") {
            val session = relay.sessions.consumeNonce(call.parameters["nonce"])
            if (session == null) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "invalid nonce"))
                return@webSocket
            }
            session.start()
            log.info("live ingest connected: id={} ip={} target={}", session.id, session.clientIp, session.redactedUrl)
            // 第一帧就把服务端构建号发过去：旧页面据它判断「我加载的前端已过时」。
            // 老前端不认识 type=build，会安全忽略。
            runCatching {
                send(Frame.Text(json.encodeToString(BuildMessage.serializer(), BuildMessage(build = relay.buildId))))
            }
            var clientEvents = 0

            val ticker = launch {
                while (isActive) {
                    send(Frame.Text(json.encodeToString(StatsMessage.serializer(), session.toStatsMessage())))
                    delay(1000)
                }
            }
            // 平台连接完成后再让前端开始发数据：避免连接期间把 WS 缓冲撑满（多目标时更容易）。
            val readySignal = launch {
                while (isActive) {
                    when (session.state) {
                        SessionState.LIVE -> {
                            send(Frame.Text("""{"type":"ready","id":"${session.id}"}"""))
                            break
                        }
                        SessionState.FAILED, SessionState.STOPPED -> break
                        else -> delay(150)
                    }
                }
            }
            try {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Binary -> session.feed(frame.data)
                        is Frame.Text -> {
                            val text = frame.readText()
                            if (text.contains("\"stats\"")) {
                                // 前端每 60 秒报一次编码侧统计：长跑后能回看「什么时候开始变差」，
                                // 而不是只有断开时的一句原因。
                                val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                                fun f(key: String) = obj?.get(key)?.jsonPrimitive?.contentOrNull ?: "-"
                                log.info(
                                    "live client stats: id={} in={} out={} dropped={} kbps={} keyframes={} jitter={}ms tsNudged={}",
                                    session.id, f("framesIn"), f("framesOut"), f("dropped"),
                                    f("kbps"), f("keyframes"), f("jitterMs"), f("tsNudged"),
                                )
                                continue
                            }
                            if (text.contains("\"log\"")) {
                                // 浏览器把「切到后台 / 断线 / 重连第几次 / 编码器错误」这类事件报上来，
                                // 落到服务端日志里 —— 否则推流断了一夜，事后完全没有现场。
                                val event = jsonField(text, "event").orEmpty().take(64)
                                val detail = jsonField(text, "detail").orEmpty().take(200)
                                clientEvents += 1
                                if (clientEvents <= MAX_CLIENT_EVENTS) {
                                    log.info("live client event: id={} event={} {}", session.id, event, detail)
                                } else if (clientEvents == MAX_CLIENT_EVENTS + 1) {
                                    log.warn("live client event 条数超上限（{}），后续只计数不再记录", MAX_CLIENT_EVENTS)
                                }
                                continue
                            }
                            if (text.contains("\"stop\"")) {
                                // 前端会把停止原因一起发来，直接写日志，方便排查「推流不工作」。
                                val reason = Regex("\"reason\"\\s*:\\s*\"([^\"]*)\"")
                                    .find(text)?.groupValues?.get(1)
                                    ?.takeIf { it.isNotBlank() } ?: "前端主动停止"
                                log.info("live ingest stop requested: id={} reason={}", session.id, reason)
                                session.stop(reason)
                            }
                        }
                        else -> Unit
                    }
                    if (session.state == SessionState.FAILED || session.state == SessionState.STOPPED) break
                }
            } finally {
                ticker.cancel()
                readySignal.cancel()
                // 注意：closeReason.await() 会一直挂到「对端」发来 close 帧。
                // 如果这里直接 await，服务端停掉会话后 WS 不会真的关闭 → 前端察觉不到断线，自愈也就不会触发。
                val cr = if (closeReason.isCompleted) runCatching { closeReason.await() }.getOrNull() else null
                if (cr != null) session.noteClientClose(cr.code.toInt(), cr.message)
                else session.noteServerClose("session ended")
                if (cr == null) runCatching { close(CloseReason(CloseReason.Codes.NORMAL, "session ended")) }
                if (session.state == SessionState.CONNECTING || session.state == SessionState.LIVE) {
                    session.stop("推流连接已关闭")
                }
                relay.sessions.remove(session)
                log.info("live ingest closed: id={} | {}", session.id, session.summary())
            }
        }
    }
}

private suspend fun ApplicationCall.requireLiveToken(relay: LiveRelay): Boolean {
    if (!relay.enabled) {
        respondJson("""{"error":"live disabled"}""", HttpStatusCode.NotFound)
        return false
    }
    val provided = request.headers["X-Live-Token"]
        ?: request.queryParameters["token"]
        ?: request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.trim()
    val expected = relay.config.token ?: return false.also { respondUnauthorized() }
    val ok = provided != null && MessageDigest.isEqual(
        provided.toByteArray(StandardCharsets.UTF_8),
        expected.toByteArray(StandardCharsets.UTF_8),
    )
    if (!ok) {
        respondUnauthorized()
        return false
    }
    return true
}

private suspend fun ApplicationCall.respondUnauthorized() {
    respondJson("""{"error":"missing or invalid live token"}""", HttpStatusCode.Unauthorized)
}

private fun ApplicationCall.clientIp(): String {
    val forwarded = request.headers["X-Forwarded-For"]?.substringBefore(',')?.trim()
    return forwarded?.takeIf { it.isNotEmpty() } ?: request.origin.remoteAddress
}

private suspend fun ApplicationCall.respondJson(body: String, status: HttpStatusCode = HttpStatusCode.OK) {
    response.headers.append(HttpHeaders.CacheControl, "no-store")
    respondText(body, ContentType.Application.Json, status)
}

/** 指标里可能出现的简单值 → JSON 文本（不引序列化器，避免给 Map<String, Any?> 造 DTO）。 */
private fun jsonValue(v: Any?): String = when (v) {
    null -> "null"
    is Number, is Boolean -> v.toString()
    is Map<*, *> -> v.entries.joinToString(",", "{", "}") { (k, value) ->
        quoteJson(k.toString()) + ":" + jsonValue(value)
    }
    else -> quoteJson(v.toString())
}

private fun quoteJson(s: String): String {
    val sb = StringBuilder(s.length + 2)
    sb.append('"')
    for (c in s) {
        when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append(String.format("\\u%04x", c.code))
            else -> sb.append(c)
        }
    }
    sb.append('"')
    return sb.toString()
}

/** 每个会话最多记录多少条客户端事件（防止刷日志）。 */
private const val MAX_CLIENT_EVENTS = 200

/** 从简单 JSON 文本里取字符串字段（客户端事件上报用；取不到返回 null）。 */
private val JSON_FIELD = Regex(""""([A-Za-z_]+)"\s*:\s*("(?:[^"\\]|\\.)*"|[^,}\s]+)"""")

private fun jsonField(text: String, key: String): String? =
    JSON_FIELD.findAll(text).firstOrNull { it.groupValues[1] == key }
        ?.groupValues?.get(2)?.trim()?.trim('"')

private fun StreamProvider.toDto() = ProviderDto(
    id = id,
    name = name,
    keyLabel = keyLabel,
    keyHint = keyHint,
    helpUrl = helpUrl,
    maxHeight = maxHeight,
    maxFps = maxFps,
    maxBitrateKbps = maxBitrateKbps,
    note = note,
)

private fun LiveSession.toStatsMessage() = StatsMessage(
    type = "stats",
    id = id,
    provider = provider.id,
    state = state.name.lowercase(),
    error = error,
    uptimeMs = stats().uptimeMs,
    kbps = stats().kbps,
    bytesSent = stats().bytesSent,
    height = height,
    fps = fps,
    resyncs = stats().resyncs,
    targets = targetStatuses().map { it.toDto() },
)

@Serializable
internal data class CreateSessionBody(
    val provider: String? = null,
    val key: String? = null,
    /** 多目标（服务端扇出）；为空时用上面的 provider/key。 */
    val targets: List<CreateSessionTargetBody>? = null,
    val height: Int? = null,
    val fps: Int? = null,
    val bitrateKbps: Int? = null,
    val audio: Boolean = true,
    /** 重开播：先顶掉这个旧会话（否则会撞「同一来源的推流数已达上限」）。 */
    val replace: String? = null,
)

@Serializable
internal data class CreateSessionTargetBody(
    val provider: String = "",
    val key: String = "",
)

@Serializable
internal data class CreateSessionResponse(
    val id: String,
    val provider: String,
    val ingestPath: String,
    val expiresInSec: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
)

@Serializable
internal data class ProvidersResponse(
    val providers: List<ProviderDto>,
    val maxSessions: Int,
    val activeSessions: Int,
    val ingestPath: String,
)

@Serializable
internal data class ProviderDto(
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

@Serializable
internal data class ErrorResponse(val error: String)

@Serializable
internal data class SessionsResponse(val sessions: List<SessionStatsDto>)

@Serializable
internal data class SessionStatsDto(
    val id: String,
    val provider: String,
    val state: String,
    val error: String? = null,
    val uptimeMs: Long,
    val bytesSent: Long,
    val kbps: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val resyncs: Int = 0,
    val targets: List<TargetStatusDto> = emptyList(),
)

@Serializable
internal data class TargetStatusDto(
    val provider: String,
    val target: String,
    val connected: Boolean,
    val error: String? = null,
)

private fun orzmc.webmc.live.rtmp.TargetStatus.toDto() = TargetStatusDto(
    provider = provider,
    target = target,
    connected = connected,
    error = error,
)

private fun orzmc.webmc.live.session.SessionStats.toDto() = SessionStatsDto(
    id = id,
    provider = provider,
    state = state,
    error = error,
    uptimeMs = uptimeMs,
    bytesSent = bytesSent,
    kbps = kbps,
    height = height,
    fps = fps,
    bitrateKbps = bitrateKbps,
    resyncs = resyncs,
    targets = targets.map { it.toDto() },
)

@Serializable
internal data class StoppedResponse(val stopped: Boolean)

@Serializable
internal data class BuildMessage(val type: String = "build", val build: String)

@Serializable
internal data class StatsMessage(
    val type: String,
    val id: String,
    val provider: String,
    val state: String,
    val error: String? = null,
    val uptimeMs: Long,
    val kbps: Int,
    val bytesSent: Long,
    val height: Int,
    val fps: Int,
    /** 累计「队列满 → 丢到关键帧重新对齐」次数（0 表示一直顺畅）。 */
    val resyncs: Int = 0,
    val targets: List<TargetStatusDto> = emptyList(),
)
