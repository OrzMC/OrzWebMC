package orzmc.webmc.live.rtmp

import orzmc.webmc.live.flv.FlvTag
import org.slf4j.LoggerFactory

/** 单个推流目标的实时状态（供接口/前端展示）。 */
data class TargetStatus(
    val provider: String,
    val target: String,
    val connected: Boolean,
    val error: String? = null,
    /** 这个目标累计收到/发出的字节数（双平台长跑时能分清是谁在丢）。 */
    val bytesSent: Long = 0,
)

/**
 * 一条流推到多个平台：同一份 FLV tag 复制给多个 [StreamSink]。
 *
 * 语义（服务端扇出，客户端只编码一次、只发一条 WebSocket）：
 * - **connect 阶段**：逐个连接；全部失败才抛错（部分成功仍然开播，失败的记 error）；
 * - **发送阶段**：某个目标写失败只把它标记为断开，其它目标继续推；
 * - 状态通过 [statuses] 暴露给会话统计。
 */
class MultiSink(
    private val entries: List<Entry>,
    private val connectTimeoutMillis: Long = 8_000,
) : StreamSink {

    class Entry(
        val provider: String,
        val redactedTarget: String,
        @Volatile var sink: StreamSink,
    ) {
        @Volatile
        var connected: Boolean = false

        @Volatile
        var error: String? = null

        /** 该目标累计写入的字节数（不含 RTMP 头部开销）。 */
        val bytesSent = java.util.concurrent.atomic.AtomicLong()
    }

    private val log = LoggerFactory.getLogger(MultiSink::class.java)

    fun statuses(): List<TargetStatus> = entries.map {
        TargetStatus(it.provider, it.redactedTarget, it.connected, it.error, it.bytesSent.get())
    }

    fun connectedCount(): Int = entries.count { it.connected }

    /** 已经断开的目的小标（用于自动重连）。 */
    fun downIndexes(): List<Int> = entries.indices.filter { !entries[it].connected }

    /** 用新连接替换某个目标的 sink（自动重连成功时调用）。 */
    fun replace(index: Int, newSink: StreamSink) {
        val entry = entries.getOrNull(index) ?: return
        runCatching { entry.sink.close() }
        entry.sink = newSink
        entry.connected = true
        entry.error = null
    }

    /**
     * 并发连接所有目标：慢/失败的目标不会拖住其它目标（串行时一个超时会让整场开播变慢，
     * 而且用户在这期间取消会打断后面目标的连接）。
     */
    override fun connectAndPublish() {
        val threads = entries.map { entry ->
            Thread({
                try {
                    entry.sink.connectAndPublish()
                    entry.connected = true
                    entry.error = null
                    log.info("multi-sink connected: provider={} target={}", entry.provider, entry.redactedTarget)
                } catch (t: Throwable) {
                    if (entry.connected) return@Thread
                    entry.error = t.message ?: t.javaClass.simpleName
                    runCatching { entry.sink.close() }
                    log.warn("multi-sink connect failed: provider={} target={} error={}", entry.provider, entry.redactedTarget, entry.error)
                }
            }, "sink-${entry.provider}").apply { isDaemon = true; start() }
        }
        val deadline = System.currentTimeMillis() + connectTimeoutMillis
        for ((i, t) in threads.withIndex()) {
            val remain = deadline - System.currentTimeMillis()
            if (remain > 0) t.join(remain)
            if (t.isAlive) {
                val entry = entries[i]
                if (!entry.connected) {
                    entry.error = entry.error ?: "连接超时"
                    runCatching { entry.sink.close() }
                }
            }
        }
        val failures = entries.filter { !it.connected }.map { "${it.provider}: ${it.error ?: "连接失败"}" }
        if (entries.none { it.connected }) {
            throw RtmpException("所有推流目标都连接失败：${failures.joinToString("；")}")
        }
    }

    override fun sendTag(tag: FlvTag) {
        for (entry in entries) {
            if (!entry.connected) continue
            try {
                entry.sink.sendTag(tag)
                entry.bytesSent.addAndGet(tag.size.toLong())
            } catch (t: Throwable) {
                entry.connected = false
                entry.error = t.message ?: "发送失败"
                runCatching { entry.sink.close() }
                log.warn("multi-sink target dropped: provider={} error={}", entry.provider, entry.error)
            }
        }
    }

    override fun close() {
        entries.forEach { runCatching { it.sink.close() } }
    }
}
