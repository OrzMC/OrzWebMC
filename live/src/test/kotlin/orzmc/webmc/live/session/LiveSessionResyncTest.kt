package orzmc.webmc.live.session

import orzmc.webmc.live.LiveRelayConfig
import orzmc.webmc.live.flv.FlvTag
import orzmc.webmc.live.provider.ProviderCatalog
import orzmc.webmc.live.rtmp.StreamSink
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 7×24 的关键行为：**发送队列满不再终止会话**，而是丢掉积压、等下一个关键帧再续推。
 *
 * 为什么不能随便丢字节：FLV tag 边界被切坏 → 平台解码器失步 → 花屏/彩条。
 * 所以按 tag 丢、从关键帧接上，并重发 metadata / AVC / AAC 序列头。
 */
class LiveSessionResyncTest {

    /** 可以让工作线程卡在 sendTag 上的 sink（模拟「平台收不动」）。 */
    private class GatedSink : StreamSink {
        val tags: MutableList<FlvTag> = Collections.synchronizedList(mutableListOf())

        @Volatile
        var hold = false
        private val gate = CountDownLatch(1)

        fun release() = gate.countDown()

        override fun connectAndPublish() = Unit

        override fun sendTag(tag: FlvTag) {
            if (hold) gate.await(5, TimeUnit.SECONDS)
            tags += tag
        }

        override fun close() = Unit
    }

    private fun flvHeader() =
        byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, 1, 0, 0, 0, 9, 0, 0, 0, 0)

    /** 造一个 FLV 视频 tag：keyframe=true → frameType 1；seqHeader=true → AVCPacketType 0。 */
    private fun videoTag(keyframe: Boolean, seqHeader: Boolean = false, payloadSize: Int = 16): ByteArray {
        val payload = ByteArray(payloadSize)
        payload[0] = (((if (keyframe) 1 else 2) shl 4) or 0x07).toByte()
        payload[1] = if (seqHeader) 0 else 1
        val tag = ByteArray(11 + payload.size + 4)
        tag[0] = FlvTag.VIDEO.toByte()
        tag[1] = ((payload.size shr 16) and 0xFF).toByte()
        tag[2] = ((payload.size shr 8) and 0xFF).toByte()
        tag[3] = (payload.size and 0xFF).toByte()
        payload.copyInto(tag, 11)
        return tag
    }

    private fun session(sink: StreamSink, queueBytes: Int): LiveSession {
        val cfg = LiveRelayConfig(
            token = "secret",
            allowedHosts = setOf("127.0.0.1"),
            queueBytes = queueBytes,
            idleTimeout = 60.seconds,
        )
        val catalog = ProviderCatalog.default(cfg)
        val manager = SessionManager(cfg, catalog) { sink }
        val ok = manager.create(
            CreateSessionRequest("custom", "rtmp://127.0.0.1:1935/live/x", height = 1080, fps = 30, bitrateKbps = 6000),
            "10.0.0.1",
        ) as CreateSessionResult.Ok
        return manager.consumeNonce(ok.nonce)!!
    }

    @Test
    fun queueOverflowResumesAtNextKeyframeInsteadOfFailing() {
        val sink = GatedSink()
        sink.hold = true
        val session = session(sink, queueBytes = 8 * 1024)
        session.start()

        // 先喂一个 AVC 序列头：工作线程会卡在 sendTag 上，队列从此开始积压
        session.feed(flvHeader() + videoTag(keyframe = false, seqHeader = true))
        Thread.sleep(400)
        assertEquals(SessionState.LIVE, session.state)

        // 一个超过字节预算的分片 → 触发「重新对齐」，会话必须还在
        session.feed(ByteArray(16 * 1024))
        Thread.sleep(150)
        assertEquals(SessionState.LIVE, session.state, "队列满不应终止会话")
        assertEquals(1, session.resyncCount)

        // 放行后，从关键帧续推：应重发序列头再发关键帧
        sink.release()
        Thread.sleep(200)
        sink.tags.clear()
        session.feed(videoTag(keyframe = true))
        Thread.sleep(400)

        val seqHeaders = sink.tags.count { it.type == FlvTag.VIDEO && (it.data[1].toInt() and 0xFF) == 0 }
        val keyframes = sink.tags.count { it.type == FlvTag.VIDEO && ((it.data[0].toInt() shr 4) and 0x0F) == 1 }
        assertTrue(seqHeaders >= 1, "重新对齐后必须重发 SPS/PPS（否则平台解不出来）")
        assertEquals(1, keyframes, "必须从关键帧续推")
        assertEquals(SessionState.LIVE, session.state)
        session.stop()
    }

    @Test
    fun dropsNonKeyframeTagsWhileResyncing() {
        val sink = GatedSink()
        sink.hold = true
        val session = session(sink, queueBytes = 8 * 1024)
        session.start()
        session.feed(flvHeader() + videoTag(keyframe = false, seqHeader = true))
        Thread.sleep(300)

        session.feed(ByteArray(16 * 1024)) // 触发重新对齐
        Thread.sleep(100)
        sink.release()
        Thread.sleep(150)

        sink.tags.clear()
        repeat(5) { session.feed(videoTag(keyframe = false)) } // 非关键帧：全部丢弃
        Thread.sleep(300)
        assertEquals(0, sink.tags.size, "重新对齐期间的非关键帧必须丢弃（否则平台解码失步）")

        session.feed(videoTag(keyframe = true))
        Thread.sleep(300)
        assertTrue(sink.tags.isNotEmpty(), "遇到关键帧后恢复推送")
        session.stop()
    }
}
