package orzmc.webmc.live.rtmp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RtmpChunkTest {

    private fun roundTrip(payload: ByteArray, chunkSize: Int = 128): RtmpMessage {
        val out = ByteArrayOutputStream()
        val writer = RtmpChunkWriter(out)
        if (chunkSize != 128) writer.sendSetChunkSize(chunkSize)
        writer.writeMessage(RtmpChunkWriter.CSID_STREAM, 9, 1, 42, payload)

        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray()))
        var message: RtmpMessage? = null
        // 先吃掉可能的 Set Chunk Size 控制消息
        while (message == null) {
            val next = reader.readMessage()
            if (next.type != RtmpChunkWriter.TYPE_SET_CHUNK_SIZE) message = next
        }
        return message
    }

    @Test
    fun smallMessageFitsOneChunk() {
        val payload = ByteArray(100) { it.toByte() }
        val message = roundTrip(payload)
        assertEquals(9, message.type)
        assertEquals(42, message.timestamp)
        assertEquals(1, message.streamId)
        assertTrue(message.payload.contentEquals(payload))
    }

    @Test
    fun largeMessageIsSplitAndReassembled() {
        val payload = ByteArray(9000) { (it * 7 % 256).toByte() }
        val message = roundTrip(payload, chunkSize = 4096)
        assertEquals(9000, message.payload.size)
        assertTrue(message.payload.contentEquals(payload))
    }

    @Test
    fun readsTypicalControlMessages() {
        val out = ByteArrayOutputStream()
        val writer = RtmpChunkWriter(out)
        writer.sendWindowAckSize(2_500_000)
        writer.sendAck(1234)
        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray()))
        assertEquals(RtmpChunkWriter.TYPE_WINDOW_ACK_SIZE, reader.readMessage().type)
        assertEquals(RtmpChunkWriter.TYPE_ACK, reader.readMessage().type)
    }

    @Test
    fun serverSetChunkSizeIsAppliedByReader() {
        val out = ByteArrayOutputStream()
        val serverWriter = RtmpChunkWriter(out)
        serverWriter.sendSetChunkSize(64)
        // 之后的消息按 64 字节切块，reader 必须自动跟随
        serverWriter.writeMessage(RtmpChunkWriter.CSID_STREAM, 8, 1, 0, ByteArray(200) { 1 })

        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray()))
        assertEquals(RtmpChunkWriter.TYPE_SET_CHUNK_SIZE, reader.readMessage().type)
        val audio = reader.readMessage()
        assertEquals(200, audio.payload.size)
    }
}
