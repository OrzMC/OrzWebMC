package orzmc.webmc.live.flv

/**
 * FLV tag 解析：浏览器端用 WebCodecs 编出 H.264/AAC 后自封 FLV，服务端只把这些 tag 原样搬进 RTMP 消息。
 *
 * 不做任何解码/转封装，只切分「11 字节 tag 头 + payload」；容忍任意分片边界
 * （WebSocket 帧长度与 tag 边界无关），并忽略文件头的 `FLV\x01` 与 PreviousTagSize。
 */
class FlvTagParser(private val onTag: (FlvTag) -> Unit) {

    private var buf = ByteArray(INITIAL_CAPACITY)
    private var size = 0
    private var headerSkipped = false

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        if (length <= 0) return
        ensure(size + length)
        System.arraycopy(data, offset, buf, size, length)
        size += length
        parse()
    }

    /** 浏览器可能一次发了很多，解析完后释放多余内存。 */
    fun reset() {
        size = 0
        headerSkipped = false
        buf = ByteArray(INITIAL_CAPACITY)
    }

    private fun parse() {
        var pos = 0
        if (!headerSkipped) {
            if (size < 13) return
            headerSkipped = true
            if (buf[0] == 'F'.code.toByte() && buf[1] == 'L'.code.toByte() && buf[2] == 'V'.code.toByte()) {
                pos = 13 // 9 字节文件头 + 第一个 PreviousTagSize
            }
        }
        while (size - pos >= 11) {
            val type = buf[pos].toInt() and 0xFF
            val dataSize = readU24(pos + 1)
            val tsLow = readU24(pos + 4)
            val tsExt = buf[pos + 7].toInt() and 0xFF
            val total = 11 + dataSize + 4
            if (size - pos < total) break
            val payload = buf.copyOfRange(pos + 11, pos + 11 + dataSize)
            onTag(FlvTag(type, (tsExt shl 24) or tsLow, payload))
            pos += total
        }
        if (pos > 0) {
            val remain = size - pos
            System.arraycopy(buf, pos, buf, 0, remain)
            size = remain
            // 来过一个大分片会把缓冲撑大且再也不缩（长跑里每个会话常驻几十 MB）。
            // 解析干净后主动缩回初始大小。
            if (size == 0 && buf.size > INITIAL_CAPACITY) buf = ByteArray(INITIAL_CAPACITY)
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 64 * 1024
    }

    private fun ensure(capacity: Int) {
        if (capacity <= buf.size) return
        var next = buf.size
        while (next < capacity) next *= 2
        buf = buf.copyOf(next)
    }

    private fun readU24(at: Int): Int =
        ((buf[at].toInt() and 0xFF) shl 16) or
            ((buf[at + 1].toInt() and 0xFF) shl 8) or
            (buf[at + 2].toInt() and 0xFF)
}

/** FLV tag 类型：8=audio / 9=video / 18=script data（metadata）。 */
class FlvTag(
    val type: Int,
    val timestamp: Int,
    /** 承载数据的缓冲区（可能大于 payload）。 */
    val data: ByteArray,
    val offset: Int,
    val size: Int,
) {
    constructor(type: Int, timestamp: Int, payload: ByteArray) :
        this(type, timestamp, payload, 0, payload.size)

    /** 只在需要拷贝的场景（错误上报、测试）才用；推流路径直接写 [data] + [offset]/[size]。 */
    fun payloadCopy(): ByteArray = data.copyOfRange(offset, offset + size)

    companion object {
        const val AUDIO = 8
        const val VIDEO = 9
        const val SCRIPT = 18
        const val HEADER_SIZE = 11
    }

    val isMedia: Boolean get() = type == AUDIO || type == VIDEO
}
