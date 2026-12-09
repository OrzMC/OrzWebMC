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
            lastTagAt = System.currentTimeMillis()
            // 队列溢出后进入「重新对齐」：丢掉非关键帧，等到关键帧再重发序列头继续。
            // 为什么不能随便丢字节：FLV tag 边界一旦被切坏，平台解码器会失步（花屏/彩条）。
            // 按 tag 丢 + 从关键帧接上，平台侧只是少了一段，不会损坏。
            if (resync) {
                if (!isKeyframeStart(tag)) {
                    skippedTags += 1
                    return@FlvTagParser
                }
                resync = false
                log.info(
                    "live session {} 重新对齐完成（丢 {} 个 tag），从关键帧继续",
                    id, skippedTags,
                )
                skippedTags = 0
                resendSequenceTags(c)
            }
            try {
                c.sendTag(tag)
                bytesSent += tag.size
                tagCount += 1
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

    /** 发送卡死检测的基准（见 runWatchdog）。 */
    @Volatile
    private var lastSentForStall: Long = -1

    @Volatile
    private var lastSentAt: Long = System.currentTimeMillis()

    /** 正在「丢到下一个关键帧」。队列溢出时置位，遇到关键帧后清掉。 */
    @Volatile
    private var resync = false

    /** 累计重新对齐次数（诊断面板显示）。 */
    @Volatile
    var resyncCount: Int = 0
        private set

    @Volatile
    private var skippedTags: Long = 0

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

    @Volatile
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

    /**
     * 塞入一个浏览器分片。
     *
     * 队列超预算 = 服务端发不出去（平台变慢/代理被掐/上行不足）。
     * **不再终止会话**：清空队列并进入「重新对齐」，等下一个关键帧再续推。
     * 这样网络抖一下的代价是「丢几秒画面」，而不是「直播结束」（7×24 的前提）。
     */
    fun feed(bytes: ByteArray) {
        if (state == SessionState.FAILED || state == SessionState.STOPPED) return
        paceBytes.addAndGet(bytes.size.toLong())   // 配速的参考速率：输入侧
        val total = queuedBytes.addAndGet(bytes.size)
        if (total > config.queueBytes || queue.remainingCapacity() == 0) {
            queuedBytes.updateAndGet { (it - bytes.size).coerceAtLeast(0) }
            requestResync()
            return
        }
        if (!queue.offer(bytes)) {
            queuedBytes.updateAndGet { (it - bytes.size).coerceAtLeast(0) }
            requestResync()
            return
        }
        lastFeedAt = System.currentTimeMillis()
        fedBytes += bytes.size
    }

    /** 丢弃积压并标记「等到下一个关键帧再续推」。可重复触发（每次都会重新对齐）。 */
    private fun requestResync() {
        queue.clear()
        queuedBytes.set(0)
        resync = false
        skippedTags = 0
        if (!resync) {
            resync = true
            resyncCount += 1
            log.warn(
                "live session {} 发送队列满（{} kbps 推不动），丢到下一个关键帧重新对齐（第 {} 次）",
                id, bitrateKbps, resyncCount,
            )
        }
    }

    /**
     * FLV 视频 tag：首字节高 4 位 = frameType（1 关键帧 / 2 中间帧），低 4 位 = codecId（7 = AVC）；
     * 第二字节 = AVCPacketType（0 表示序列头，不算可续推的点）。
     */
    private fun isKeyframeStart(tag: FlvTag): Boolean {
        if (tag.type != FlvTag.VIDEO || tag.size < 2) return false
        val b0 = tag.data[tag.offset].toInt() and 0xFF
        val b1 = tag.data[tag.offset + 1].toInt() and 0xFF
        val frameType = (b0 shr 4) and 0x0F
        return b1 != 0 && frameType == 1
    }

    /** 重新对齐后新连接需要 SPS/PPS/AAC 配置，否则平台解得出来一坨绿屏。 */
    private fun resendSequenceTags(sink: StreamSink) {
        metaTag?.let { runCatching { sink.sendTag(it) } }
        videoSeqTag?.let { runCatching { sink.sendTag(it) } }
        audioSeqTag?.let { runCatching { sink.sendTag(it) } }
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
        resyncs = resyncCount,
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
            log.info("live session {} stopped: {} | {}", id, reason, summary())
        }
        cleanup()
    }

    override fun close() = stop()

    private fun fail(message: String) {
        synchronized(this) {
            if (state == SessionState.FAILED || state == SessionState.STOPPED) return
            state = SessionState.FAILED
            error = message
            log.warn("live session {} failed: {} | {}", id, message, summary())
        }
        cleanup()
    }

    /**
     * 事后取证用的一行摘要。**退出时必须打**：跑了多久、推了多少、抖了几次、
     * 最后一次收到画面是多久以前、队列积压多少、浏览器是怎么断开 WS 的。
     */
    fun summary(): String {
        val now = System.currentTimeMillis()
        return "uptime=" + (now - startedAt) / 1000 + "s" +
            " sent=" + bytesSent / 1024 + "KB" +
            " tags=" + tagCount +
            " resyncs=" + resyncCount +
            " fed=" + fedBytes / 1024 + "KB" +
            " lastTagAgo=" + (now - lastTagAt) / 1000 + "s" +
            " queue=" + queuedBytes.get() / 1024 + "KB" +
            (closeNote?.let { " clientClose=" + it } ?: "")
    }

    /** 浏览器/代理关闭 WS 时由路由层记下来（CLOSE 帧的 code + reason）。 */
    @Volatile
    var closeNote: String? = null
        private set

    fun noteClientClose(code: Int?, text: String?) {
        closeNote = "code=" + (code ?: "?") + (text?.takeIf { it.isNotBlank() }?.let { " reason=" + it } ?: "")
    }

    /** 服务端主动关闭（例如运维停会话）：与「浏览器断开」区分开，便于事后判断是谁先动的手。 */
    fun noteServerClose(reason: String) {
        closeNote = "server:" + reason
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
                pace(chunk.size)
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
                        val size = (t.bytesSent / (1024 * 1024)).toString() + "MB"
                        if (t.connected) t.provider + ":ok:" + size
                        else t.provider + ":down(" + (t.error ?: "?") + "):" + size
                    }
                    log.info(
                        "live session {} alive: {}s {}kbps sent={}KB resyncs={} queue={}KB lastTagAgo={}s targets=[{}]",
                        id, st.uptimeMs / 1000, st.kbps, bytesSent / 1024, resyncCount,
                        queuedBytes.get() / 1024, (System.currentTimeMillis() - lastTagAt) / 1000, targets,
                    )
                }
                if (state == SessionState.LIVE && System.currentTimeMillis() - lastReconnectAt > reconnectBackoffMs()) {
                    val multi = client as? MultiSink
                    val down = multi?.downIndexes() ?: emptyList()
                    // 所有目标都断开时同样要重连（7×24 不能因为一次全掉就躺平）
                    if (multi != null && down.isNotEmpty()) {
                        lastReconnectAt = System.currentTimeMillis()
                        for (i in down) thread("reconnect-$i") { reconnect(multi, i) }
                    }
                }
                if (state == SessionState.LIVE && tagCount == 0L && fedBytes > 64 * 1024) {
                    log.warn("live session {} received {} bytes but parsed 0 FLV tags", id, fedBytes)
                    stop("收到的数据不是合法 FLV（封装不匹配），已停止")
                    return
                }
                // 发送卡死检测：写 socket 是阻塞的，某个平台不读数据时写会一直挂着，
                // 而 ping 探测也走同一把写锁 → 一起挂死（双平台长跑最怕这个）。
                // 判据：有积压 + 发送字节数 30 秒不涨 → 把连接关掉，让前端自动重连。
                if (state == SessionState.LIVE) {
                    val q = queuedBytes.get()
                    if (q > 512 * 1024) {
                        if (bytesSent != lastSentForStall) {
                            lastSentForStall = bytesSent
                            lastSentAt = System.currentTimeMillis()
                        } else if (System.currentTimeMillis() - lastSentAt > SEND_STALL_MS) {
                            log.warn(
                                "live session {} 发送卡死（积压 {}KB，{}s 没有新增发送量）——关闭连接让前端重连 | {}",
                                id, q / 1024, SEND_STALL_MS / 1000, summary(),
                            )
                            stop("发送端卡住（平台不读数据），已断开让前端重连")
                            return
                        }
                    } else {
                        lastSentAt = System.currentTimeMillis()
                        lastSentForStall = bytesSent
                    }
                }

                if (state == SessionState.LIVE && System.currentTimeMillis() - lastTagAt > config.idleTimeout.inWholeMilliseconds) {
                    // 7×24 最常见的「早上发现断了」就是这条：浏览器切后台/休眠 → 游戏不再绘制 → 没有帧。
                    log.warn(
                        "live session {} idle timeout ({}s 没收到画面) | {}",
                        id, config.idleTimeout.inWholeSeconds, summary(),
                    )
                    stop("长时间没有收到有效的画面数据，已自动停止（通常是标签页切到后台/电脑休眠）")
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

    /** 每个目标的重连失败次数：用来指数退避，避免「平台挂了 7 天 → 我们每 15 秒造一个线程/连接」。 */
    private val reconnectFailures = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    /* ---------------- 发送端匀速（token bucket） ---------------- */

    // 最近窗口「浏览器灌进来的」字节数（用于自适应配速）。
    // 必须用输入速率而不是发送速率：否则「我放慢 → 观测速率变低 → 放得更慢」会自我限速。
    private val paceBytes = java.util.concurrent.atomic.AtomicLong()
    private val paceLock = Any()

    @Volatile
    private var paceRate = 0.0        // 平滑后的速率（B/s）

    private var paceWindowAt = System.currentTimeMillis()
    private var paceTokens = 0.0
    private var paceRefillAt = System.currentTimeMillis()

    /**
     * 按「实际发送速率 × 1.25」匀速吐出，把浏览器的突发（尤其关键帧）摊平。
     *
     * - 令牌桶容量 = 速率的 0.2 秒，所以一次 341 KB 的关键帧要花 ~0.4-0.6 秒发完；
     * - 单次最多睡 300ms，避免长时间卡住 worker（队列会兜住）；
     * - 关掉（`LiveRelayConfig.pace=false`）时完全不做任何事。
     */
    private fun pace(bytes: Int) {
        if (!config.pace) return
        val now = System.currentTimeMillis()
        synchronized(paceLock) {
            val elapsed = now - paceWindowAt
            if (elapsed >= 1000) {
                val observed = paceBytes.getAndSet(0) * 1000.0 / elapsed
                // 指数平滑，避免被单个关键帧带偏
                paceRate = if (paceRate <= 0) observed else paceRate * 0.7 + observed * 0.3
                paceWindowAt = now
            }
        }
        // 还没有足够样本时按目标码率兜底（否则第一秒会被卡住）
        val rate = (if (paceRate > 0) paceRate else bitrateKbps * 1000.0 / 8.0) * 1.25
        val capacity = (rate * 0.2).coerceAtLeast(16 * 1024.0)
        synchronized(this) {
            val t = System.currentTimeMillis()
            paceTokens = minOf(capacity, paceTokens + (t - paceRefillAt) / 1000.0 * rate)
            paceRefillAt = t
            val deficit = bytes - paceTokens
            if (deficit > 0) {
                val sleepMs = (deficit / rate * 1000).toLong().coerceIn(1, 300)
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                paceTokens = 0.0
                paceRefillAt = System.currentTimeMillis()
            } else {
                paceTokens -= bytes
            }
        }
    }

    /** 有没有推流连接（WebSocket）接进来过：没接上过的会话不可能在推流，可以安全回收。 */
    fun hasIngest(): Boolean = worker != null

    /** 诊断面板用：待发字节数。 */
    fun queuedBytes(): Int = queuedBytes.get()

    /** 诊断面板用：各目标累计重连失败次数之和。 */
    fun reconnectFailureCount(): Int = reconnectFailures.values.sum()

    private fun reconnect(multi: MultiSink, index: Int) {
        val target = targets.getOrNull(index) ?: return
        val provider = providers.getOrElse(index) { providers.first() }
        val attempt = reconnectFailures.merge(index, 1, Int::plus) ?: 1
        val sink = RtmpClient(target, config.connectTimeout)
        try {
            log.warn("live session {} 目标 {} 已断开，尝试第 {} 次重连…", id, provider.id, attempt)
            sink.connectAndPublish()
            multi.replace(index, sink)
            resendSequenceTags(sink)
            reconnectFailures.remove(index)
            log.info("live session {} 目标 {} 重连成功（已重发序列头）", id, provider.id)
        } catch (e: Exception) {
            // 失败必须自己关：RtmpClient 内部也会关，这里是第二道保险（别指望单点）
            runCatching { sink.close() }
            log.warn("live session {} 目标 {} 重连失败（第 {} 次）：{}", id, provider.id, attempt, e.message)
        }
    }

    /** 重连退避：15s → 30s → 60s → 封顶 120s（成功一次就复位）。 */
    private fun reconnectBackoffMs(): Long {
        val worst = reconnectFailures.values.maxOrNull() ?: 0
        val base = RECONNECT_BACKOFF_MS shl minOf(worst, 3)
        return base.coerceAtMost(120_000L)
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
        // 分片数只是兜底：真正的预算是 config.queueBytes（字节）。
        // 客户端每 120ms 发一帧分片，256 片 ≈ 30 秒，远大于字节预算，不会先撞这个。
        const val QUEUE_CHUNKS = 256
        const val POLL_MS = 200L
        const val WATCHDOG_MS = 2_000L

        /** 每 30 秒一条健康日志（kbps + 各目标状态）。 */
        const val STATUS_LOG_MS = 30_000L

        /** 发送卡死判定窗口：积压 >512KB 且这么久没有任何新增发送量。 */
        const val SEND_STALL_MS = 30_000L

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
    /** 累计「重新对齐」次数（队列满导致的跳帧恢复）。 */
    val resyncs: Int = 0,
    val targets: List<TargetStatus> = emptyList(),
)
