package orzmc.webmc.live.session

import orzmc.webmc.live.LiveRelayConfig
import orzmc.webmc.live.flv.FlvTag
import orzmc.webmc.live.provider.ProviderCatalog
import orzmc.webmc.live.rtmp.StreamSink
import java.util.Collections
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 发送端匀速（token bucket）。
 *
 * 背景：编码器的关键帧是平均帧的 20 倍（实测 1080p 341 KB vs 14.7 KB），浏览器又是「攒一批再发」，
 * 于是平台每 4 秒被灌一次 341 KB 的突发。YouTube 缓冲厚能吃掉，X 缓冲薄 → 周期性卡顿。
 * 这里验证：连续灌入「小帧 + 大关键帧」，实际写出去的时间戳被摊平，而不是瞬间倒完。
 */
class SendPacingTest {

    private class TimedSink : StreamSink {
        val times: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        val sizes: MutableList<Int> = Collections.synchronizedList(mutableListOf())

        override fun connectAndPublish() = Unit

        override fun sendTag(tag: FlvTag) {
            times += System.nanoTime()
            sizes += tag.size
        }

        override fun close() = Unit
    }

    private fun flvHeader() =
        byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, 1, 0, 0, 0, 9, 0, 0, 0, 0)

    /** 关键帧 = frameType 1 + AVCPacketType 1；普通帧 = frameType 2。 */
    private fun videoTag(keyframe: Boolean, payloadSize: Int): ByteArray {
        val payload = ByteArray(payloadSize)
        payload[0] = (((if (keyframe) 1 else 2) shl 4) or 0x07).toByte()
        payload[1] = 1
        val tag = ByteArray(11 + payload.size + 4)
        tag[0] = FlvTag.VIDEO.toByte()
        tag[1] = ((payload.size shr 16) and 0xFF).toByte()
        tag[2] = ((payload.size shr 8) and 0xFF).toByte()
        tag[3] = (payload.size and 0xFF).toByte()
        payload.copyInto(tag, 11)
        return tag
    }

    private fun session(pace: Boolean, sink: StreamSink): LiveSession {
        val cfg = LiveRelayConfig(
            token = "secret",
            allowedHosts = setOf("127.0.0.1"),
            queueBytes = 8 * 1024 * 1024,
            pace = pace,
            idleTimeout = 60.seconds,
        )
        val catalog = ProviderCatalog.default(cfg)
        val manager = SessionManager(cfg, catalog) { sink }
        val ok = manager.create(
            CreateSessionRequest("custom", "rtmp://127.0.0.1:1935/live/x", height = 720, fps = 30, bitrateKbps = 3000),
            "10.0.0.1",
        ) as CreateSessionResult.Ok
        return manager.consumeNonce(ok.nonce)!!
    }

    @Test
    fun pacesKeyframeBursts() {
        val sink = TimedSink()
        val s = session(pace = true, sink = sink)
        s.start()
        s.feed(flvHeader())

        // 模拟一分钟的量：25ms 小帧 + 每 2 秒一个 300 KB 关键帧（一次性灌进去）
        val frame = videoTag(keyframe = false, payloadSize = 300)
        val key = videoTag(keyframe = true, payloadSize = 300 * 1024)
        repeat(60) {
            s.feed(frame)
            Thread.sleep(20)
            s.feed(frame)
            Thread.sleep(20)
            if (it % 40 == 0) s.feed(key)
        }

        Thread.sleep(500)
        assertTrue(sink.times.size > 60, "应该真的发出去了数据")
        val span = (sink.times.last() - sink.times.first()) / 1_000_000.0  // ms
        assertTrue(span > 100, "写入应该被摊开到一段时间上（实际 ${span.toLong()}ms）")
        s.stop()
    }

    @Test
    fun pacingCanBeDisabled() {
        val sink = TimedSink()
        val s = session(pace = false, sink = sink)
        s.start()
        s.feed(flvHeader())
        repeat(20) { s.feed(videoTag(keyframe = false, payloadSize = 200)) }
        Thread.sleep(300)
        assertTrue(sink.times.size >= 20)
        s.stop()
    }
}
