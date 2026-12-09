package orzmc.webmc.live.session

import orzmc.webmc.live.LiveRelayConfig
import orzmc.webmc.live.flv.FlvTag
import orzmc.webmc.live.flv.FlvTagParser
import orzmc.webmc.live.provider.StreamProvider
import orzmc.webmc.live.provider.TargetUrl
import orzmc.webmc.live.rtmp.MultiSink
import orzmc.webmc.live.rtmp.RtmpClient
import orzmc.webmc.live.rtmp.RtmpException
import orzmc.webmc.live.rtmp.StreamSink
import orzmc.webmc.live.rtmp.TargetStatus
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class SessionState { CONNECTING, LIVE, STOPPED, FAILED }

/**
 * 一路推流会话：一个 WebSocket 分片队列 + 一个 RTMP 连接。
 *
 * 设计目标是最小化服务端开销：分片**不做任何解析之外的加工**，由 [FlvTagParser] 切出 tag 后
 * 直接写进 RTMP 消息；解码、编码、封装都在浏览器里完成。
 */
class LiveSession internal constructor(
    val id: String,
    val providers: List<StreamProvider>,
    val targets: List<TargetUrl.RtmpTarget>,
    val targetUrls: List<String>,
    private val config: LiveRelayConfig,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val audio: Boolean,
    val clientIp: String,
    /** 测试可注入；默认按目标列表构建 [MultiSink]（服务端扇出）。 */
    private val sinkFactory: ((List<TargetUrl.RtmpTarget>) -> StreamSink)? = null,
) : Closeable {

    /** 主平台（兼容旧字段/日志）。 */
    val provider: StreamProvider get() = providers.first()

    private val log = LoggerFactory.getLogger(LiveSession::class.java)
    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_CHUNKS)
    private val queuedBytes = AtomicInteger()
    private val startedAt = System.currentTimeMillis()
    private val parser = FlvTagParser(onTag = { tag ->
        val c = client
        if (c != null) {
            rememberSequenceTag(tag)
            try {
                c.sendTag(tag)
                bytesSent += tag.size
                tagCount += 1
                lastTagAt = System.currentTimeMillis()
            } catch (e: Exception) {
                fail("推流中断：${e.message ?: "连接已断开"}")
            }
        }
    })

    @Volatile
    private var client: StreamSink? = null

    /** 重连后要重发的「初始化 tag」：metadata / AVC 序列头 / AAC 序列头。 */
    @Volatile
    private var metaTag: FlvTag? = null

    @Volatile
    private var videoSeqTag: FlvTag? = null

    @Volatile
    private var audioSeqTag: FlvTag? = null

    @Volatile
    private var lastReconnectAt: Long = 0

    @Volatile
    var state: SessionState = SessionState.CONNECTING
        private set

    @Volatile
    var error: String? = null
        private set

    @Volatile
    var bytesSent: Long = 0
        private set

    @Volatile
    private var lastFeedAt = startedAt

    /** 真正解析出 tag 的时间：WS 有数据但切不出 tag，说明前端封装有问题。 */
    @Volatile
    private var lastTagAt = startedAt

    @Volatile
    private var fedBytes = 0L

    @Volatile
    private var tagCount = 0L

    private var worker: Thread? = null
    private var watchdog: Thread? = null

    /** 日志用的脱敏推流地址（多目标时用逗号分隔）。 */
    val redactedUrl: String
        get() = targets.mapIndexed { i, t ->
            "${providers.getOrElse(i) { providers.first() }.id}@${t.host}"
        }.joinToString(",")

    /** WS 连上后调用：开始连接平台并准备把分片转发出去。幂等。 */
    fun start() {
        synchronized(this) {
            if (worker != null) return
            worker = thread("live-$id") { runWorker() }
            watchdog = thread("live-watchdog-$id") { runWatchdog() }
        }
    }

    /** 塞入一个浏览器分片；超出队列预算视为上行不足，直接终止会话而不是丢帧破坏 FLV。 */
    fun feed(bytes: ByteArray) {
        if (state == SessionState.FAILED || state == SessionState.STOPPED) return
        val total = queuedBytes.addAndGet(bytes.size)
        if (total > config.queueBytes) {
            queuedBytes.addAndGet(-bytes.size)
            fail("上行带宽不足或客户端卡顿，已停止推流")
            return
        }
        if (!queue.offer(bytes)) {
            queuedBytes.addAndGet(-bytes.size)
            fail("推流缓冲已满，已停止推流")
            return
        }
        lastFeedAt = System.currentTimeMillis()
        fedBytes += bytes.size
    }

    fun stats(): SessionStats = SessionStats(
        id = id,
        provider = providers.joinToString("+") { it.id },
        state = state.name.lowercase(),
        error = error,
        uptimeMs = System.currentTimeMillis() - startedAt,
        bytesSent = bytesSent,
        kbps = run {
            val seconds = ((System.currentTimeMillis() - startedAt) / 1000.0).coerceAtLeast(1.0)
            ((bytesSent * 8) / 1000.0 / seconds).toInt()
        },
        height = height,
        fps = fps,
        bitrateKbps = bitrateKbps,
        targets = targetStatuses(),
    )

    /** 每个目标的连接状态（多平台扇出时用于前端展示）。 */
    fun targetStatuses(): List<TargetStatus> {
        val multi = client as? MultiSink
        if (multi != null) return multi.statuses()
        val connected = state == SessionState.LIVE
        return targets.mapIndexed { i, _ ->
            TargetStatus(
                provider = providers.getOrElse(i) { providers.first() }.id,
                target = targetUrls.getOrElse(i) { "" },
                connected = connected,
                error = error,
            )
        }
    }

    fun stop(reason: String = "已停止推流") {
        if (state == SessionState.STOPPED) return
        synchronized(this) {
            if (state == SessionState.STOPPED) return
            state = SessionState.STOPPED
            log.info("live session {} stopped: {}", id, reason)
        }
        cleanup()
    }

    override fun close() = stop()

    private fun fail(message: String) {
        synchronized(this) {
            if (state == SessionState.FAILED || state == SessionState.STOPPED) return
            state = SessionState.FAILED
            error = message
            log.warn("live session {} failed: {}", id, message)
        }
        cleanup()
    }

    private fun cleanup() {
        runCatching { client?.close() }
        client = null
        queue.clear()
        queuedBytes.set(0)
        worker?.interrupt()
        watchdog?.interrupt()
    }

    private fun runWorker() {
        try {
            val c = sinkFactory?.invoke(targets) ?: defaultSink()
            client = c
            c.connectAndPublish()
            synchronized(this) {
                if (state == SessionState.FAILED || state == SessionState.STOPPED) {
                    runCatching { c.close() }
                    return
                }
                state = SessionState.LIVE
            }
            log.info(
                "live session {} live: targets={} {}p{} {}kbps",
                id,
                providers.joinToString("+") { it.id },
                height,
                fps,
                bitrateKbps,
            )
            while (state == SessionState.LIVE || state == SessionState.CONNECTING) {
                val chunk = queue.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                queuedBytes.addAndGet(-chunk.size)
                parser.feed(chunk)
            }
        } catch (e: RtmpException) {
            fail(e.message ?: "连接直播平台失败")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            fail("连接直播平台失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun runWatchdog() {
        var lastLogAt = startedAt
        try {
            while (state != SessionState.STOPPED && state != SessionState.FAILED) {
                Thread.sleep(WATCHDOG_MS)
                if (state == SessionState.LIVE && System.currentTimeMillis() - lastLogAt >= STATUS_LOG_MS) {
                    lastLogAt = System.currentTimeMillis()
                    val st = stats()
                    val targets = st.targets.joinToString(" ") { t ->
                        if (t.connected) t.provider + ":ok" else t.provider + ":down(" + (t.error ?: "?") + ")"
                    }
                    log.info(
                        "live session {} alive: {}s {}kbps sent={}KB targets=[{}]",
                        id, st.uptimeMs / 1000, st.kbps, bytesSent / 1024, targets,
                    )
                }
                if (state == SessionState.LIVE && System.currentTimeMillis() - lastReconnectAt > RECONNECT_BACKOFF_MS) {
                    val multi = client as? MultiSink
                    val down = multi?.downIndexes() ?: emptyList()
                    if (multi != null && down.isNotEmpty() && multi.connectedCount() > 0) {
                        lastReconnectAt = System.currentTimeMillis()
                        for (i in down) thread("reconnect-$i") { reconnect(multi, i) }
                    }
                }
                if (state == SessionState.LIVE && tagCount == 0L && fedBytes > 64 * 1024) {
                    log.warn("live session {} received {} bytes but parsed 0 FLV tags", id, fedBytes)
                    stop("收到的数据不是合法 FLV（封装不匹配），已停止")
                    return
                }
                if (state == SessionState.LIVE && System.currentTimeMillis() - lastTagAt > config.idleTimeout.inWholeMilliseconds) {
                    stop("长时间没有收到有效的画面数据，已自动停止")
                    return
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 缓存「初始化 tag」，重连后先重发它们，新连接才有 SPS/PPS/AAC 配置。 */
    private fun rememberSequenceTag(tag: FlvTag) {
        try {
            if (tag.type == FlvTag.SCRIPT) {
                metaTag = tag
                return
            }
            val b0 = tag.data[tag.offset].toInt() and 0xFF
            val b1 = tag.data[tag.offset + 1].toInt() and 0xFF
            if (tag.type == FlvTag.VIDEO && (b0 and 0x0F) == 7 && b1 == 0) videoSeqTag = tag
            if (tag.type == FlvTag.AUDIO && (b0 ushr 4) == 10 && b1 == 0) audioSeqTag = tag
        } catch (_: Exception) {
            // 太短/格式不认识：忽略
        }
    }

    private fun reconnect(multi: MultiSink, index: Int) {
        val target = targets.getOrNull(index) ?: return
        val provider = providers.getOrElse(index) { providers.first() }
        try {
            log.warn("live session {} 目标 {} 已断开，尝试重连…", id, provider.id)
            val sink = RtmpClient(target, config.connectTimeout)
            sink.connectAndPublish()
            multi.replace(index, sink)
            metaTag?.let { runCatching { sink.sendTag(it) } }
            videoSeqTag?.let { runCatching { sink.sendTag(it) } }
            audioSeqTag?.let { runCatching { sink.sendTag(it) } }
            log.info("live session {} 目标 {} 重连成功（已重发序列头）", id, provider.id)
        } catch (e: Exception) {
            log.warn("live session {} 目标 {} 重连失败：{}", id, provider.id, e.message)
        }
    }

    private fun defaultSink(): StreamSink = MultiSink(
        targets.mapIndexed { i, target ->
            val provider = providers.getOrElse(i) { providers.first() }
            MultiSink.Entry(
                provider = provider.id,
                redactedTarget = "${if (target.tls) "rtmps" else "rtmp"}://${target.host}:${target.port}/***",
                sink = RtmpClient(target, config.connectTimeout),
            )
        },
    )

    private fun thread(name: String, body: () -> Unit): Thread =
        Thread(body, name).apply { isDaemon = true; start() }

    private companion object {
        const val QUEUE_CHUNKS = 64
        const val POLL_MS = 200L
        const val WATCHDOG_MS = 2_000L

        /** 每 30 秒一条健康日志（kbps + 各目标状态）。 */
        const val STATUS_LOG_MS = 30_000L

        /** 重连退避：失败后至少等 15 秒再试。 */
        const val RECONNECT_BACKOFF_MS = 15_000L
    }
}

/** 会话统计（前端每秒钟拉一次，显示在工具栏）。 */
data class SessionStats(
    val id: String,
    val provider: String,
    val state: String,
    val error: String?,
    val uptimeMs: Long,
    val bytesSent: Long,
    val kbps: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val targets: List<TargetStatus> = emptyList(),
)
