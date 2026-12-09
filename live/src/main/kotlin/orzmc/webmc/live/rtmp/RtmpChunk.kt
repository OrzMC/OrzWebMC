package orzmc.webmc.live.rtmp

import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

/** RTMP 消息（chunk 流解出来的完整一条）。 */
internal data class RtmpMessage(
    val type: Int,
    val streamId: Int,
    val timestamp: Int,
    val payload: ByteArray,
)

/**
 * RTMP chunk 写出：一律用 fmt=0 的完整消息头 + fmt=3 续块。
 *
 * 直播推流每路带宽只有几 Mbps，12 字节头部开销可忽略；统一 fmt=0 能显著降低实现风险
 * （不需要维护 chunk stream 的 delta 状态）。
 */
internal class RtmpChunkWriter(private val out: OutputStream) {

    @Volatile
    var chunkSize: Int = 128
        private set

    @Synchronized
    fun writeMessage(csid: Int, type: Int, streamId: Int, timestamp: Int, payload: ByteArray) =
        writeMessage(csid, type, streamId, timestamp, payload, 0, payload.size)

    /** 从 [data] 的 [offset] 开始写 [size] 字节，避免为每个 tag 片段单独分配。 */
    @Synchronized
    fun writeMessage(
        csid: Int,
        type: Int,
        streamId: Int,
        timestamp: Int,
        data: ByteArray,
        offset: Int,
        size: Int,
    ) {
        // 规范：timestamp ≥ 0xFFFFFF 时，24 位字段必须写 0xFFFFFF，真正的值放扩展字段。
        // （旧代码写成 (ts and 0xFFFFFF) == 0xFFFFFF，几乎永远不成立 →
        //   直播超过 4.66 小时后时间戳在 24 位里回绕到 0，平台侧表现为卡顿/断流。）
        val extended = timestamp >= 0xFFFFFF
        writeBasicHeader(csid)
        writeU24(if (extended) 0xFFFFFF else timestamp)
        writeU24(size)
        out.write(type)
        writeLe32(streamId)
        if (extended) writeBe32(timestamp)

        var sent = 0
        var continuation = false
        if (size == 0) {
            out.flush()
            return
        }
        while (sent < size) {
            if (continuation) {
                writeBasicHeader(csid, fmt = 3)
                // 长直播（时间戳 ≥ 0xFFFFFF ≈ 4.66 小时）后，fmt=3 续块**必须**带上扩展时间戳，
                // 否则接收端解析错位（整场推流在 4.6 小时后开始花屏/断流）。
                if (extended) writeBe32(timestamp)
            }
            val n = minOf(chunkSize, size - sent)
            out.write(data, offset + sent, n)
            sent += n
            continuation = true
        }
        out.flush()
    }

    @Synchronized
    fun sendSetChunkSize(size: Int) {
        val payload = ByteArray(4)
        payload[0] = (size ushr 24).toByte()
        payload[1] = (size ushr 16).toByte()
        payload[2] = (size ushr 8).toByte()
        payload[3] = size.toByte()
        chunkSize = size
        writeMessage(CSID_CONTROL, TYPE_SET_CHUNK_SIZE, 0, 0, payload)
    }

    @Synchronized
    fun sendWindowAckSize(size: Int) {
        val payload = ByteArray(4)
        payload[0] = (size ushr 24).toByte()
        payload[1] = (size ushr 16).toByte()
        payload[2] = (size ushr 8).toByte()
        payload[3] = size.toByte()
        writeMessage(CSID_CONTROL, TYPE_WINDOW_ACK_SIZE, 0, 0, payload)
    }

    @Synchronized
    fun sendAck(sequence: Long) {
        val payload = ByteArray(4)
        for (i in 0 until 4) payload[i] = ((sequence ushr ((3 - i) * 8)) and 0xFF).toByte()
        writeMessage(CSID_CONTROL, TYPE_ACK, 0, 0, payload)
    }

    @Synchronized
    fun sendUserControl(event: Int, data: ByteArray = ByteArray(0)) {
        val payload = ByteArray(2 + data.size)
        payload[0] = (event ushr 8).toByte()
        payload[1] = event.toByte()
        data.copyInto(payload, 2)
        writeMessage(CSID_CONTROL, TYPE_USER_CONTROL, 0, 0, payload)
    }

    @Synchronized
    fun sendCommand(streamId: Int, payload: ByteArray) {
        writeMessage(CSID_COMMAND, TYPE_COMMAND_AMF0, streamId, 0, payload)
    }

    private fun writeBasicHeader(csid: Int, fmt: Int = 0) {
        val id = csid.coerceIn(2, 63)
        out.write((fmt shl 6) or id)
    }

    private fun writeU24(v: Int) {
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeLe32(v: Int) {
        for (i in 0 until 4) out.write((v ushr (i * 8)) and 0xFF)
    }

    private fun writeBe32(v: Int) {
        for (i in 3 downTo 0) out.write((v ushr (i * 8)) and 0xFF)
    }

    companion object {
        const val CSID_CONTROL = 2
        const val CSID_COMMAND = 3

        /**
         * **音频与视频必须走不同的 chunk stream**。
         *
         * 同一个 csid 上混发音视频会让时间戳来回跳（视频 0/33/66… 音频 0/21/43…），
         * 而 RTMP 的时间戳是「按 chunk stream」维护的；严格的接收端（如 X）会把它当成
         * 失序并重新对齐，表现就是播放一顿一顿。ffmpeg/OBS 也都是音视频各用一个 csid。
         */
        const val CSID_AUDIO = 4
        const val CSID_VIDEO = 6
        const val CSID_STREAM = 6 // 兼容旧调用方（视频默认）

        const val TYPE_SET_CHUNK_SIZE = 1
        const val TYPE_ABORT = 2
        const val TYPE_ACK = 3
        const val TYPE_WINDOW_ACK_SIZE = 5
        const val TYPE_SET_PEER_BANDWIDTH = 6
        const val TYPE_USER_CONTROL = 4
        const val TYPE_METADATA = 18
        const val TYPE_COMMAND_AMF0 = 20
    }
}

/**
 * RTMP chunk 读入：只用于读平台回来的控制消息与命令响应（量很小）。
 *
 * 支持 fmt 0–3、扩展时间戳与服务端 `Set Chunk Size`；换块大小在这里就地生效，
 * 调用方不需要关心。
 */
internal class RtmpChunkReader(input: InputStream) {

    private val stream = CountingInputStream(input)
    private val states = HashMap<Int, ChunkState>()
    private var chunkSize = 128

    val bytesRead: Long get() = stream.count

    fun readMessage(): RtmpMessage {
        while (true) {
            val b0 = stream.read()
            if (b0 < 0) throw RtmpException("RTMP 连接已被对端关闭")
            val fmt = b0 ushr 6
            var csid = b0 and 0x3F
            if (csid == 0) {
                csid = 64 + stream.read()
            } else if (csid == 1) {
                csid = 64 + stream.read() + stream.read() * 256
            }
            val st = states.getOrPut(csid) { ChunkState() }

            var started = true
            when (fmt) {
                0 -> {
                    val ts = readU24()
                    st.length = readU24()
                    st.type = stream.read()
                    st.streamId = readLe32()
                    st.timestamp = if (ts == 0xFFFFFF) readBe32() else ts
                    st.delta = 0
                    st.buffer = ByteArray(st.length)
                    st.received = 0
                }
                1 -> {
                    val delta = readU24()
                    st.length = readU24()
                    st.type = stream.read()
                    st.delta = if (delta == 0xFFFFFF) readBe32() else delta
                    st.timestamp += st.delta
                    st.buffer = ByteArray(st.length)
                    st.received = 0
                }
                2 -> {
                    val delta = readU24()
                    st.delta = if (delta == 0xFFFFFF) readBe32() else delta
                    st.timestamp += st.delta
                    st.buffer = ByteArray(st.length)
                    st.received = 0
                }
                else -> {
                    // fmt=3：上一条消息的续块；若上一条已完整，则视为同参数的新消息。
                    if (st.received >= st.length) {
                        st.timestamp += st.delta
                        st.buffer = ByteArray(st.length)
                        st.received = 0
                    } else {
                        started = false
                    }
                }
            }
            if (started && st.length == 0) return message(st)

            val want = minOf(chunkSize, st.length - st.received)
            if (want > 0) {
                var read = 0
                while (read < want) {
                    val r = stream.read(st.buffer, st.received + read, want - read)
                    if (r < 0) throw RtmpException("RTMP 连接已被对端关闭")
                    read += r
                }
                st.received += want
            }
            if (st.received >= st.length) return message(st)
        }
    }

    private fun message(st: ChunkState): RtmpMessage {
        if (st.type == RtmpChunkWriter.TYPE_SET_CHUNK_SIZE && st.buffer.size >= 4) {
            var v = 0
            for (i in 0 until 4) v = (v shl 8) or (st.buffer[i].toInt() and 0xFF)
            if (v > 0) chunkSize = v
        }
        return RtmpMessage(st.type, st.streamId, st.timestamp, st.buffer)
    }

    private fun readU24(): Int = (stream.read() shl 16) or (stream.read() shl 8) or stream.read()

    private fun readBe32(): Int {
        var v = 0
        for (i in 0 until 4) v = (v shl 8) or stream.read()
        return v
    }

    private fun readLe32(): Int {
        var v = 0
        for (i in 0 until 4) v = v or (stream.read() shl (i * 8))
        return v
    }

    private class ChunkState {
        var length = 0
        var type = 0
        var streamId = 0
        var timestamp = 0
        var delta = 0
        var buffer: ByteArray = ByteArray(0)
        var received = 0
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var count: Long = 0
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) count++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) count += n
            return n
        }
    }
}
