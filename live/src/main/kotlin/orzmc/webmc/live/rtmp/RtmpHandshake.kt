package orzmc.webmc.live.rtmp

import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * RTMP 简单握手（C0/C1/C2 + S0/S1/S2）。
 *
 * 这是 nginx-rtmp（B 站、YouTube 的 RTMP 入口）支持的握手方式。
 * 部分 CDN 要求 FP9 digest 握手；若真机验收发现被拒，再在这里补 digest 分支（见 docs/live-streaming.md）。
 */
internal object RtmpHandshake {

    private const val VERSION = 3
    private const val HANDSHAKE_SIZE = 1536

    fun simple(input: InputStream, output: OutputStream, random: SecureRandom = SecureRandom()) {
        val c1 = ByteArray(HANDSHAKE_SIZE)
        random.nextBytes(c1)
        // 时间戳 4 字节 + 零 4 字节，其余随机。
        c1[0] = 0; c1[1] = 0; c1[2] = 0; c1[3] = 0
        c1[4] = 0; c1[5] = 0; c1[6] = 0; c1[7] = 0

        output.write(VERSION)
        output.write(c1)
        output.flush()

        val s0 = input.read()
        if (s0 != VERSION) throw RtmpException("RTMP 握手失败：服务端版本字节为 $s0")
        val s1 = input.readExactly(HANDSHAKE_SIZE)
        input.readExactly(HANDSHAKE_SIZE) // S2，简单握手不校验

        // C2 = S1 原样回送。
        output.write(s1)
        output.flush()
    }

    private fun InputStream.readExactly(n: Int): ByteArray {
        val out = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = read(out, read, n - read)
            if (r < 0) throw RtmpException("RTMP 握手失败：连接提前关闭")
            read += r
        }
        return out
    }
}

/** 推流链路里的可预期错误（握手/命令状态/连接中断），对外映射成用户可读文案。 */
class RtmpException(message: String, cause: Throwable? = null) : Exception(message, cause)
