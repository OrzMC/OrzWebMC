package orzmc.webmc.live.session

import orzmc.webmc.live.LiveRelayConfig
import orzmc.webmc.live.provider.ProviderCatalog
import orzmc.webmc.live.provider.StreamProvider
import orzmc.webmc.live.provider.TargetUrl
import orzmc.webmc.live.rtmp.RtmpClient
import orzmc.webmc.live.rtmp.StreamSink
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 单个推流目标（平台 + 该平台的串流密钥）。 */
data class StreamTarget(val provider: String, val key: String)

/** 创建会话的请求（由路由层从 JSON 反序列化而来）。 */
data class CreateSessionRequest(
    val provider: String = "",
    val key: String = "",
    /** 多目标（服务端扇出）；为空时回落到 provider/key 单目标。 */
    val targets: List<StreamTarget> = emptyList(),
    val height: Int? = null,
    val fps: Int? = null,
    val bitrateKbps: Int? = null,
    val audio: Boolean = true,
    /** 重开播时带上旧会话 id：先把它停掉再建，避免撞「同一来源的推流数已达上限」。 */
    val replace: String? = null,
)

/** 创建结果：成功带上「一次性推流地址」，失败带用户可读原因与 HTTP 状态。 */
sealed interface CreateSessionResult {
    data class Ok(val session: LiveSession, val nonce: String) : CreateSessionResult
    data class Rejected(val status: Int, val message: String) : CreateSessionResult
}

/**
 * 会话表：负责平台选择、参数钳制、地址校验（防 SSRF）、并发限制与一次性 nonce。
 *
 * 与 Ktor 无关，可被其它项目直接复用（CLI、别的 Web 框架）。
 */
class SessionManager(
    private val config: LiveRelayConfig,
    private val catalog: ProviderCatalog = ProviderCatalog.default(config),
    private val sinkFactory: ((List<TargetUrl.RtmpTarget>) -> StreamSink)? = null,
) : Closeable {

    private data class ResolvedTarget(
        val provider: StreamProvider,
        val target: TargetUrl.RtmpTarget,
        val url: String,
    )

    private val log = LoggerFactory.getLogger(SessionManager::class.java)
    private val random = SecureRandom()
    private val sessions = ConcurrentHashMap<String, LiveSession>()
    private val nonces = ConcurrentHashMap<String, NonceEntry>()
    private val perIp = ConcurrentHashMap<String, AtomicInteger>()

    private class NonceEntry(val session: LiveSession, val expiresAt: Long)

    fun providers(): List<StreamProvider> = catalog.all()

    fun create(request: CreateSessionRequest, clientIp: String): CreateSessionResult {
        if (!config.enabled) return CreateSessionResult.Rejected(404, "直播功能未启用")

        val requested = if (request.targets.isNotEmpty()) {
            request.targets
        } else {
            listOf(StreamTarget(request.provider, request.key))
        }
        if (requested.size > config.maxTargetsPerSession) {
            return CreateSessionResult.Rejected(400, "最多同时推到 ${config.maxTargetsPerSession} 个平台")
        }

            // 重开：先把上一次的会话收掉（同 IP 限额默认是 1，否则会直接被拒）
        request.replace?.trim()?.takeIf { it.isNotEmpty() }?.let { stop(it) }

        val resolved = mutableListOf<ResolvedTarget>()
        for (item in requested) {
            val provider = catalog.byId(item.provider.trim())
                ?: return CreateSessionResult.Rejected(400, "未知直播平台：${item.provider}")
            val key = item.key.trim()
            if (key.isEmpty()) return CreateSessionResult.Rejected(400, "${provider.keyLabel}不能为空")
            if (key.length > MAX_KEY_LENGTH) return CreateSessionResult.Rejected(400, "${provider.keyLabel}过长")

            val url = provider.ingestUrl(key)
            val verdict = TargetUrl.validate(url, config.allowedHosts)
            if (verdict is TargetUrl.Verdict.Invalid) return CreateSessionResult.Rejected(400, verdict.reason)
            val ok = verdict as TargetUrl.Verdict.Ok
            resolved += ResolvedTarget(provider, TargetUrl.split(ok.url), ok.url)
        }
        // 同一个地址填两次就去重（例如两个目标都选了同一平台的同一个密钥）
        val targets = resolved.distinctBy { it.url }
        if (targets.isEmpty()) return CreateSessionResult.Rejected(400, "没有有效的推流目标")

        val providers = targets.map { it.provider }
        val height = clamp(request.height, providers.minOf { it.maxHeight }, config.maxHeight)
        val fps = clamp(request.fps, providers.minOf { it.maxFps }, config.maxFps)
        val bitrate = clamp(request.bitrateKbps, providers.minOf { it.maxBitrateKbps }, config.maxBitrateKbps)

        synchronized(this) {
            if (sessions.size >= config.maxSessions) {
                return CreateSessionResult.Rejected(429, "同时推流数已达上限（${config.maxSessions} 路）")
            }
            val ipCount = perIp.getOrPut(clientIp) { AtomicInteger() }
            if (ipCount.get() >= config.maxSessionsPerIp) {
                // 先回收「建了会话但一直没连上推流连接」的残留：用户取消共享框、切换平台、
                // 浏览器编码不支持等都会留下这种会话，它们占着名额却永远不可能在推流。
                // 不回收的话，用户 60 秒内再点一次「开始直播」就只会看到 429。
                val stale = sessions.values.filter {
                    it.clientIp == clientIp && it.state == SessionState.CONNECTING && !it.hasIngest()
                }
                if (stale.isNotEmpty()) {
                    log.info(
                        "live session 回收未连接的残留会话: ip={} ids={}",
                        clientIp, stale.joinToString(",") { it.id },
                    )
                    stale.forEach { stop(it.id) }
                }
                if (ipCount.get() >= config.maxSessionsPerIp) {
                    return CreateSessionResult.Rejected(
                        429,
                        "同一来源的推流数已达上限（正在推流中；先停掉当前这场再开新的）",
                    )
                }
            }
            ipCount.incrementAndGet()

            val session = LiveSession(
                id = randomToken(8),
                providers = providers,
                targets = targets.map { it.target },
                targetUrls = targets.map { it.url },
                config = config,
                height = height,
                fps = fps,
                bitrateKbps = bitrate,
                audio = request.audio,
                clientIp = clientIp,
                sinkFactory = sinkFactory,
            )
            sessions[session.id] = session
            val nonce = randomToken(16)
            nonces[nonce] = NonceEntry(session, System.currentTimeMillis() + config.nonceTtl.inWholeMilliseconds)
            log.info(
                "live session created: id={} targets={} ip={} urls={} {}p{} {}kbps",
                session.id,
                providers.joinToString("+") { it.id },
                clientIp,
                targets.joinToString(",") { TargetUrl.redact(it.url) },
                height,
                fps,
                bitrate,
            )
            return CreateSessionResult.Ok(session, nonce)
        }
    }

    /** 一次性 nonce：换取会话后立即失效（避免长期令牌出现在 WebSocket URL / 代理日志里）。 */
    fun consumeNonce(nonce: String?): LiveSession? {
        if (nonce.isNullOrBlank()) return null
        val entry = nonces.remove(nonce) ?: return null
        if (entry.expiresAt < System.currentTimeMillis()) {
            entry.session.stop("推流连接超时未建立")
            remove(entry.session)
            return null
        }
        return entry.session
    }

    fun byId(id: String?): LiveSession? = id?.let { sessions[it] }

    fun stop(id: String): Boolean {
        val session = sessions[id] ?: return false
        session.stop()
        remove(session)
        return true
    }

    fun all(): List<LiveSession> = sessions.values.toList()

    fun activeCount(): Int = sessions.count { it.value.state == SessionState.LIVE || it.value.state == SessionState.CONNECTING }

    /** 回收已结束的会话（WS 断开时调用；失败/停止都会经过这里）。 */
    fun remove(session: LiveSession) {
        if (sessions.remove(session.id, session)) {
            perIp[session.clientIp]?.let { counter ->
                if (counter.decrementAndGet() <= 0) perIp.remove(session.clientIp, counter)
            }
            nonces.entries.removeIf { it.value.session === session }
        }
    }

    /** 清理过期 nonce（防止只建会话不连 WS 的堆积）。 */
    fun sweepExpired() {
        val now = System.currentTimeMillis()
        nonces.entries.removeIf { entry ->
            if (entry.value.expiresAt < now) {
                entry.value.session.stop("推流连接超时未建立")
                remove(entry.value.session)
                true
            } else {
                false
            }
        }
    }

    fun stats(): List<SessionStats> = sessions.values.map { it.stats() }

    /**
     * 会话侧的可疑增长点：没有直播时这些计数都应该归零。
     * 诊断面板会显示出来，配合 `docs/live-streaming.md` §16.7 判断是否泄漏。
     */
    fun metrics(): Map<String, Any?> = mapOf(
        "total" to sessions.size,
        "active" to activeCount(),
        "perIpEntries" to perIp.size,
        "pendingNonces" to nonces.size,
        "queuedBytes" to sessions.values.sumOf { it.queuedBytes() },
        "resyncs" to sessions.values.sumOf { it.resyncCount },
        "reconnectFailures" to sessions.values.sumOf { it.reconnectFailureCount() },
    )

    override fun close() {
        sessions.values.forEach { it.stop("服务停止") }
        sessions.clear()
        nonces.clear()
        perIp.clear()
    }

    private fun clamp(value: Int?, providerLimit: Int, globalLimit: Int): Int {
        val limit = minOf(providerLimit, globalLimit)
        val v = value ?: limit
        return v.coerceIn(1, limit)
    }

    private fun randomToken(bytes: Int): String {
        val raw = ByteArray(bytes)
        random.nextBytes(raw)
        return raw.toHex()
    }

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (b in this@toHex) {
            append(HEX[(b.toInt() shr 4) and 0x0F])
            append(HEX[b.toInt() and 0x0F])
        }
    }

    /** 常量时间比较令牌（避免计时侧信道泄露）。 */
    fun tokenMatches(provided: String?): Boolean {
        val expected = config.token ?: return false
        if (provided.isNullOrEmpty()) return false
        return MessageDigest.isEqual(provided.toByteArray(), expected.toByteArray())
    }

    private companion object {
        const val MAX_KEY_LENGTH = 512
        val HEX = "0123456789abcdef".toCharArray()
    }
}
