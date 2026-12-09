package orzmc.webmc.live.rtmp

import orzmc.webmc.live.flv.FlvTag
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 推流写出格式的两条硬要求（踩过坑，见 `docs/live-streaming.md`）：
 *
 * 1. **音频/视频各用一个 chunk stream**：RTMP 时间戳是按 chunk stream 维护的，
 *    同一个 csid 上混发音视频会让时间戳非单调（视频 0/33/66… 音频 0/21/43…），
 *    严格平台（X）会当成失序并重新对齐 → 播放一顿一顿；YouTube 宽容所以看不出来。
 * 2. **fmt=0 完整头**：不维护 delta 状态，实现简单、不会算错。
 */
class RtmpChunkWriterTest {

    private fun capture(block: (RtmpChunkWriter) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        val writer = RtmpChunkWriter(out)
        block(writer)
        return out.toByteArray()
    }

    /** basic header：高 2 位 fmt，低 6 位 csid（1..63 时单字节）。 */
    private fun firstCsid(bytes: ByteArray): Int = bytes[0].toInt() and 0x3F

    private fun firstFmt(bytes: ByteArray): Int = (bytes[0].toInt() and 0xFF) shr 6

    @Test
    fun audioAndVideoUseDifferentChunkStreams() {
        val video = FlvTag(FlvTag.VIDEO, 0, ByteArray(16) { 1 })
        val audio = FlvTag(FlvTag.AUDIO, 0, ByteArray(16) { 2 })

        val videoBytes = capture { w ->
            w.writeMessage(RtmpChunkWriter.CSID_VIDEO, video.type, 1, 0, video.data, 0, video.size)
        }
        val audioBytes = capture { w ->
            w.writeMessage(RtmpChunkWriter.CSID_AUDIO, audio.type, 1, 0, audio.data, 0, audio.size)
        }

        assertEquals(RtmpChunkWriter.CSID_VIDEO, firstCsid(videoBytes))
        assertEquals(RtmpChunkWriter.CSID_AUDIO, firstCsid(audioBytes))
        assertTrue(
            RtmpChunkWriter.CSID_AUDIO != RtmpChunkWriter.CSID_VIDEO,
            "音视频共用一个 csid 会让时间戳非单调（X 会卡顿）",
        )
    }

    @Test
    fun usesFullHeaderThenContinuationChunks() {
        // chunkSize 默认 128：写 300 字节 → 3 个 chunk（1 个 fmt0 头 + 2 个 fmt3 续块）
        val payload = ByteArray(300) { it.toByte() }
        val bytes = capture { w ->
            w.writeMessage(RtmpChunkWriter.CSID_VIDEO, 9, 1, 1000, payload, 0, payload.size)
        }
        // 头 12 字节 + 128 数据，随后每个续块是 1 字节 basic header + 128 数据
        val expected = 12 + 128 + (1 + 128) + (1 + 44)
        assertEquals(expected, bytes.size)
        // 第一个续块：fmt=3 → 低两位 11
        assertEquals(3, firstFmt(bytes.copyOfRange(12 + 128, 12 + 128 + 1)))
    }

    @Test
    fun controlAndCommandStreamsAreDistinct() {
        val csids = setOf(
            RtmpChunkWriter.CSID_CONTROL,
            RtmpChunkWriter.CSID_COMMAND,
            RtmpChunkWriter.CSID_AUDIO,
            RtmpChunkWriter.CSID_VIDEO,
        )
        assertEquals(4, csids.size, "控制/命令/音频/视频必须是 4 个不同的 csid")
    }
    @Test
    fun repeatsExtendedTimestampOnContinuationChunks() {
        // 时间戳 >= 0xFFFFFF（≈4.66 小时）后必须走扩展时间戳；fmt=3 续块也要重复它，
        // 否则长直播在 4.6 小时后解析错位（7×24 的硬要求）。
        val ts = 0xFFFFFF + 1234
        val payload = ByteArray(300) { it.toByte() }
        val bytes = capture { w ->
            w.writeMessage(RtmpChunkWriter.CSID_VIDEO, 9, 1, ts, payload, 0, payload.size)
        }
        // fmt0：头 12 字节（其中 timestamp24 必须是 0xFFFFFF）+ 扩展 4 字节 + 128 数据
        val firstChunkEnd = 12 + 4 + 128
        assertEquals(0xFFFFFF, readU24(bytes, 1), "超过 0xFFFFFF 时 24 位字段必须写 0xFFFFFF")
        assertEquals(ts, readBe32(bytes, 12), "fmt0 头要写扩展时间戳的真实值")
        // 第一个续块：basic header(1) + 扩展时间戳(4) + 128 数据
        assertEquals(3, (bytes[firstChunkEnd].toInt() and 0xFF) shr 6, "续块 fmt=3")
        assertEquals(ts, readBe32(bytes, firstChunkEnd + 1), "续块必须重复扩展时间戳")
    }

    private fun readU24(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 16) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            (b[at + 2].toInt() and 0xFF)

    private fun readBe32(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 24) or
            ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or
            (b[at + 3].toInt() and 0xFF)
}
