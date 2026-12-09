package orzmc.webmc.live.rtmp

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import orzmc.webmc.live.provider.TargetUrl
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * 本地假 RTMP 服务器：只实现握手 + connect/createStream/publish 三条命令，
 * 用来在没有外网的情况下验证 [RtmpClient] 的命令序列、chunk 编码与媒体消息透传。
 */
internal class FakeRtmpServer(
    private val publishStatusCode: String = "NetStream.Publish.Start",
    /** 模拟 YouTube 对无效密钥的处理：收到 publish 后直接断连，不回 onStatus。 */
    private val closeAfterPublish: Boolean = false,
) : Closeable {

    private val server = ServerSocket(0)
    private var thread: Thread? = null

    @Volatile
    private var running = true

    val port: Int get() = server.localPort

    /** 收到的音视频/metadata 消息（控制消息与命令不入队）。 */
    val media = LinkedBlockingQueue<RtmpMessage>()

    fun start() {
        val t = Thread({
            while (running) {
                val socket = try { server.accept() } catch (e: Exception) { return@Thread }
                try {
                    handle(socket)
                } catch (_: Exception) {
                    // 连接被客户端关闭，继续等下一个
                }
            }
        }, "fake-rtmp")
        t.isDaemon = true
        thread = t
        t.start()
    }

    private fun handle(socket: Socket) {
        socket.use {
            val input = it.getInputStream()
            val output = it.getOutputStream()
            handshake(input, output)
            val reader = RtmpChunkReader(input)
            val writer = RtmpChunkWriter(output)
            writer.sendWindowAckSize(2_500_000)
            while (running) {
                val message = reader.readMessage()
                when (message.type) {
                    RtmpChunkWriter.TYPE_COMMAND_AMF0 -> if (!onCommand(message.payload, writer)) return
                    8, FlvTagType.VIDEO, FlvTagType.SCRIPT -> media.offer(message)
                }
            }
        }
    }

    private fun onCommand(payload: ByteArray, writer: RtmpChunkWriter): Boolean {
        val reader = Amf0Reader(payload)
        val name = reader.readValue() as? String ?: return true
        val transactionId = (reader.readValue() as? Number)?.toDouble() ?: 0.0
        when (name) {
            "connect" -> writer.sendCommand(
                0,
                Amf0Writer().command(
                    "_result",
                    transactionId,
                    mapOf("fmsVer" to "FMS/3,5,7,7009", "capabilities" to 31.0),
                    mapOf(
                        "level" to "status",
                        "code" to "NetConnection.Connect.Success",
                        "description" to "Connection succeeded.",
                        "objectEncoding" to 0.0,
                    ),
                ),
            )
            "createStream" -> writer.sendCommand(
                0,
                Amf0Writer().command("_result", transactionId, null, 1.0),
            )
            "publish" -> {
                if (closeAfterPublish) return false
                writer.sendUserControl(0, byteArrayOf(0, 0, 0, 1))
                writer.sendCommand(
                    1,
                    Amf0Writer().command(
                        "onStatus",
                        0.0,
                        null,
                        mapOf("level" to "status", "code" to publishStatusCode, "description" to "Publishing."),
                    ),
                )
            }
        }
        return true
    }

    private fun handshake(input: InputStream, output: OutputStream) {
        check(input.read() == 3)
        val c1 = input.readNBytes(1536)
        output.write(3)
        output.write(ByteArray(1536))
        output.write(c1)
        output.flush()
        input.readNBytes(1536) // C2
    }

    override fun close() {
        running = false
        runCatching { server.close() }
        thread?.interrupt()
    }

    private object FlvTagType {
        const val VIDEO = 9
        const val SCRIPT = 18
    }
}

class RtmpClientTest {

    @Test
    fun publishesMediaAfterHandshake() {
        FakeRtmpServer().use { server ->
            server.start()
            val target = TargetUrl.split("rtmp://127.0.0.1:${server.port}/live2/test-key")
            RtmpClient(target, 5.seconds).use { client ->
                client.connectAndPublish()

                val payload = byteArrayOf(0x17, 0x00, 0x00, 0x00, 0x00, 1, 2, 3, 4)
                client.sendTag(orzmc.webmc.live.flv.FlvTag(9, 120, payload))

                val message = server.media.poll(5, TimeUnit.SECONDS)
                    ?: error("假服务器没有收到音视频消息")
                assertEquals(9, message.type)
                assertEquals(120, message.timestamp)
                assertContentEquals(payload, message.payload)
            }
        }
    }

    @Test
    fun surfacesBadStreamNameFromPlatform() {
        FakeRtmpServer(publishStatusCode = "NetStream.Publish.BadName").use { server ->
            server.start()
            val target = TargetUrl.split("rtmp://127.0.0.1:${server.port}/live2/bad-key")
            RtmpClient(target, 5.seconds).use { client ->
                val error = assertFailsWith<RtmpException> { client.connectAndPublish() }
                assertContains(error.message.orEmpty(), "密钥")
            }
        }
    }

    @Test
    fun reportsConnectionRefused() {
        val target = TargetUrl.split("rtmp://127.0.0.1:1/live2/key")
        RtmpClient(target, 1.seconds).use { client ->
            assertFailsWith<Exception> { client.connectAndPublish() }
        }
    }
}

/** YouTube 对无效密钥的典型行为：publish 之后直接断连，需要给出可读的提示。 */
class RtmpClientClosedConnectionTest {

    @org.junit.jupiter.api.Test
    fun explainsConnectionClosedRightAfterPublish() {
        FakeRtmpServer(closeAfterPublish = true).use { server ->
            server.start()
            val target = TargetUrl.split("rtmp://127.0.0.1:${server.port}/live2/invalid-key")
            RtmpClient(target, 5.seconds).use { client ->
                val error = kotlin.test.assertFailsWith<RtmpException> { client.connectAndPublish() }
                kotlin.test.assertContains(error.message.orEmpty(), "串流密钥")
            }
        }
    }
}
