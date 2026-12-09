package orzmc.webmc.live.rtmp

import orzmc.webmc.live.flv.FlvTag
import orzmc.webmc.live.provider.TargetUrl
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 纯 Kotlin 的 RTMP 推流客户端：登录（connect/createStream/publish）后，把 FLV tag 原样作为
 * RTMP 音视频消息发出去。**不解码、不转码、不重封装**，服务端 CPU 只花在拷贝字节上。
 *
 * 非线程安全的部分由 `writeLock` 串行化；读线程独立负责控制消息（Set Chunk Size / 心跳 / Ack）。
 */
class RtmpClient(
    private val target: TargetUrl.RtmpTarget,
    private val connectTimeout: Duration = 8.seconds,
): StreamSink {

    private val log = LoggerFactory.getLogger(RtmpClient::class.java)
    private val writeLock = Any()
    private val events = LinkedBlockingQueue<Event>()

    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var writer: RtmpChunkWriter? = null
    private var reader: RtmpChunkReader? = null
    private var readerThread: Thread? = null
    private var pingThread: Thread? = null

    /** 最近一次收到平台任何入站消息的时间（用于判断"平台还活着"）。 */
    @Volatile
    private var lastInboundAt: Long = System.currentTimeMillis()

    /** 最近一次 ping 往返成功的时间。 */
    @Volatile
    private var lastPongAt: Long = System.currentTimeMillis()

    @Volatile
    private var inboundMessages: Long = 0

    @Volatile
    private var closed = false

    /** 平台侧最近一次 onStatus/错误文案（连接失败时用于展示原因）。 */
    @Volatile
    var lastStatus: String = ""
        private set

    /** 完成握手并把推流流（publish）建立起来；失败抛 [RtmpException]。 */
    /**
     * 连接并发布。**失败时必须关掉半成品连接**：7×24 里目标会反复重连，
     * 每次失败漏一个 socket + 一个读线程，几天下来就是 fd/线程耗尽。
     */
    override fun connectAndPublish() {
        try {
            connectAndPublish0()
        } catch (t: Throwable) {
            runCatching { close() }
            throw t
        }
    }

    private fun connectAndPublish0() {
        val sock = Socket()
        // 先挂到字段上：connect 之前就可能抛（端口不通/被防火墙丢包），
        // 只有先赋值，close() 才能把它关掉。
        socket = sock
        sock.tcpNoDelay = true
        sock.connect(InetSocketAddress(target.host, target.port), connectTimeout.inWholeMilliseconds.toInt())
        val active: Socket = if (target.tls) {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(sock, target.host, target.port, true) as javax.net.ssl.SSLSocket
            ssl.soTimeout = connectTimeout.inWholeMilliseconds.toInt()
            ssl.startHandshake()
            ssl.soTimeout = 0
            ssl
        } else {
            sock
        }
        socket = active
        val input: InputStream = active.getInputStream()
        val out: OutputStream = active.getOutputStream()

        RtmpHandshake.simple(input, out)
        reader = RtmpChunkReader(input)
        writer = RtmpChunkWriter(out)
        startReader()

        writer!!.sendSetChunkSize(CHUNK_SIZE)
        writer!!.sendWindowAckSize(ACK_WINDOW)

        writer!!.sendCommand(0, Amf0Writer().command("connect", 1.0, connectObject()))
        awaitResult(1.0, "connect")

        writer!!.sendCommand(0, Amf0Writer().command("createStream", 2.0, null))
        val streamId = (awaitResult(2.0, "createStream") as? Number)?.toInt()
            ?: throw RtmpException("平台未返回有效的 stream id")

        writer!!.sendCommand(
            streamId,
            Amf0Writer().command("publish", 3.0, null, target.streamName, "live"),
        )
        awaitPublishStart()
        activeStreamId = streamId
        lastPongAt = System.currentTimeMillis()
        startPingProbe()
        log.info("rtmp publish started: host={} app={}", target.host, target.app)
    }

    @Volatile
    private var activeStreamId: Int = 1

    /** 发送一个 FLV tag（音视频/metadata）；时间戳沿用浏览器给的毫秒时间轴。 */
    override fun sendTag(tag: FlvTag) {
        val w = writer ?: throw RtmpException("推流连接尚未建立")
        // 音视频分属不同 chunk stream：同一个 csid 上混发会让时间戳非单调（严格平台会判失序）
        val csid = when (tag.type) {
            FlvTag.SCRIPT -> RtmpChunkWriter.CSID_COMMAND
            FlvTag.AUDIO -> RtmpChunkWriter.CSID_AUDIO
            else -> RtmpChunkWriter.CSID_VIDEO
        }
        synchronized(writeLock) {
            w.writeMessage(csid, tag.type, activeStreamId, tag.timestamp, tag.data, tag.offset, tag.size)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { socket?.close() }
        readerThread?.interrupt()
        readerThread = null
        pingThread?.interrupt()
        pingThread = null
    }

    private fun startReader() {
        val thread = Thread({
            var lastAck = 0L
            try {
                while (!closed) {
                    val message = reader!!.readMessage()
                    inboundMessages += 1
                    lastInboundAt = System.currentTimeMillis()
                    when (message.type) {
                        RtmpChunkWriter.TYPE_USER_CONTROL -> handleUserControl(message.payload)
                        RtmpChunkWriter.TYPE_COMMAND_AMF0, RtmpChunkWriter.TYPE_METADATA -> handleCommand(message.payload)
                        else -> Unit
                    }
                    val read = reader!!.bytesRead
                    if (read - lastAck >= ACK_WINDOW) {
                        lastAck = read
                        writer?.sendAck(read)
                    }
                }
            } catch (e: Exception) {
                if (!closed) {
                    log.debug("rtmp reader stopped: {}", e.message)
                    events.offer(Event.Failed(e.message ?: "连接中断"))
                }
            }
        }, "rtmp-reader-${target.host}")
        thread.isDaemon = true
        readerThread = thread
        thread.start()
    }

    /**
     * 每 10 秒主动发一次 RTMP User Control Ping Request；
     * 连续 30 秒既没收到 ping 响应、也没有任何入站消息 → 判定平台失联。
     * 走代理时（数据写进本地 TUN 就返回成功）只有这条路能发现"其实已经断了"。
     */
    private fun startPingProbe() {
        val thread = Thread({
            while (!closed) {
                try {
                    Thread.sleep(PING_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (closed) return@Thread
                val now = System.currentTimeMillis()
                val aliveAt = maxOf(lastPongAt, lastInboundAt)
                if (now - aliveAt > DEAD_AFTER_MS) {
                    val idle = (now - aliveAt) / 1000
                    log.warn("rtmp: 平台已 " + idle + " 秒无任何响应（host=" + target.host + "），判定连接已失效")
                    events.offer(Event.Failed("平台 " + idle + " 秒无响应（网络/代理可能已断开）"))
                    close()
                    return@Thread
                }
                runCatching {
                    synchronized(writeLock) {
                        val stamp = ByteArray(4)
                        stamp[0] = ((now shr 24) and 0xFF).toByte()
                        stamp[1] = ((now shr 16) and 0xFF).toByte()
                        stamp[2] = ((now shr 8) and 0xFF).toByte()
                        stamp[3] = (now and 0xFF).toByte()
                        writer?.sendUserControl(EVENT_PING_REQUEST, stamp)
                    }
                }
            }
        }, "rtmp-ping-${target.host}")
        thread.isDaemon = true
        pingThread = thread
        thread.start()
    }

    private fun handleUserControl(payload: ByteArray) {
        if (payload.size < 6) return
        val event = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (event == EVENT_PING_REQUEST) {
            writer?.sendUserControl(EVENT_PING_RESPONSE, payload.copyOfRange(2, 6))
            return
        }
        if (event == EVENT_PING_RESPONSE) {
            lastPongAt = System.currentTimeMillis()
        }
    }

    private fun handleCommand(payload: ByteArray) {
        val values = runCatching {
            val reader = Amf0Reader(payload)
            val list = ArrayList<Any?>()
            while (reader.remaining() > 0) list += reader.readValue()
            list
        }.getOrElse {
            log.debug("rtmp: failed to decode AMF0 command", it)
            return
        }
        val name = values.getOrNull(0) as? String ?: return
        val transactionId = (values.getOrNull(1) as? Number)?.toDouble()
        when (name) {
            "_result" -> events.offer(Event.Result(transactionId ?: -1.0, values.getOrNull(3)))
            "_error" -> events.offer(Event.Failure(transactionId ?: -1.0, describe(values.getOrNull(3))))
            "onStatus" -> {
                val status = values.getOrNull(3) as? Map<*, *>
                val code = status?.get("code") as? String ?: ""
                val description = status?.get("description") as? String ?: ""
                lastStatus = listOf(code, description).filter { it.isNotBlank() }.joinToString(" ")
                events.offer(Event.Status(code, description))
            }
            else -> log.debug("rtmp: unhandled command {}", name)
        }
    }

    private fun awaitResult(transactionId: Double, what: String): Any? {
        val deadline = System.nanoTime() + COMMAND_TIMEOUT.inWholeNanoseconds
        while (true) {
            val remain = deadline - System.nanoTime()
            if (remain <= 0) throw RtmpException("等待平台响应超时（$what）${if (lastStatus.isNotBlank()) "：$lastStatus" else ""}")
            when (val event = events.poll(remain, TimeUnit.NANOSECONDS)) {
                is Event.Result -> if (event.transactionId == transactionId) return event.value
                is Event.Failure -> if (event.transactionId == transactionId) throw RtmpException("平台拒绝握手（$what）：${event.reason}")
                is Event.Failed -> throw RtmpException("推流连接中断：${event.reason}")
                is Event.Status -> if (event.code.contains("Failed") || event.code.contains("Denied")) {
                    throw RtmpException("平台拒绝推流：${event.code} ${event.description}")
                }
                else -> Unit
            }
        }
    }

    private fun awaitPublishStart() {
        val deadline = System.nanoTime() + COMMAND_TIMEOUT.inWholeNanoseconds
        while (true) {
            val remain = deadline - System.nanoTime()
            if (remain <= 0) throw RtmpException("等待发布确认超时${if (lastStatus.isNotBlank()) "：$lastStatus" else ""}")
            when (val event = events.poll(remain, TimeUnit.NANOSECONDS)) {
                is Event.Status -> when {
                    event.code == "NetStream.Publish.Start" -> return
                    event.code.startsWith("NetStream.Publish.Failed") ||
                        event.code.startsWith("NetStream.Publish.Denied") ||
                        event.code.startsWith("NetStream.Publish.BadName") ->
                        throw RtmpException(friendlyPublishFailure(event.code, event.description))
                }
                is Event.Failed -> throw RtmpException(
                    // 平台（如 YouTube）遇到无效/过期密钥时，常在 publish 后直接断开而不是回 onStatus。
                    "平台在发布阶段关闭了连接，常见原因是串流密钥无效或已过期、或账号尚未开启直播" +
                        if (event.reason.isNotBlank()) "（${event.reason}）" else "",
                )
                is Event.Failure -> throw RtmpException("平台拒绝推流：${event.reason}")
                else -> Unit
            }
        }
    }

    private fun connectObject(): Map<String, Any?> = linkedMapOf(
        "app" to target.app,
        "type" to "nonprivate",
        "flashVer" to "FMLE/3.0 (compatible; FMSc/1.0)",
        "tcUrl" to buildString {
            append(if (target.tls) "rtmps://" else "rtmp://")
            append(target.host)
            if ((target.tls && target.port != 443) || (!target.tls && target.port != 1935)) append(':').append(target.port)
            append('/').append(target.app)
        },
        "fpad" to false,
        "capabilities" to 15.0,
        "audioCodecs" to 4071.0,
        "videoCodecs" to 252.0,
        "videoFunction" to 1.0,
        "objectEncoding" to 0.0,
    )

    private fun describe(value: Any?): String {
        val props = value as? Map<*, *> ?: return "未知错误"
        val code = props["code"] as? String ?: ""
        val description = props["description"] as? String ?: ""
        return listOf(code, description).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "未知错误" }
    }

    private fun friendlyPublishFailure(code: String, description: String): String = when {
        code.contains("BadName") -> "推流地址或密钥不正确，请重新复制平台「串流密钥」"
        code.contains("Denied") -> "平台拒绝推流（可能未开播/被限流）：$description"
        else -> "平台拒绝推流：$code $description"
    }

    private sealed interface Event {
        data class Result(val transactionId: Double, val value: Any?) : Event
        data class Failure(val transactionId: Double, val reason: String) : Event
        data class Status(val code: String, val description: String) : Event
        data class Failed(val reason: String) : Event
    }

    private companion object {
        const val CHUNK_SIZE = 4096
        const val ACK_WINDOW = 2_500_000
        const val EVENT_PING_REQUEST = 6
        const val EVENT_PING_RESPONSE = 7
        val COMMAND_TIMEOUT: Duration = 10.seconds

        /** 主动探测间隔。 */
        const val PING_INTERVAL_MS = 10_000L

        /** 30 秒内既无 ping 响应也无任何入站消息 → 认为平台已经不在了（代理半死时只能这样发现）。 */
        const val DEAD_AFTER_MS = 30_000L
    }
}

/**
 * 推流出口的最小抽象：默认实现是 [RtmpClient]（真实 RTMP），测试/复用方可替换成自己的实现
 * （例如把同一份 FLV tag 同时推到多个平台）。
 */
interface StreamSink : Closeable {
    fun connectAndPublish()
    fun sendTag(tag: FlvTag)
}
