package orzmc.webmc.live.flv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlvTagParserTest {

    private fun tag(type: Int, timestamp: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(11 + payload.size + 4)
        out[0] = type.toByte()
        out[1] = ((payload.size ushr 16) and 0xFF).toByte()
        out[2] = ((payload.size ushr 8) and 0xFF).toByte()
        out[3] = (payload.size and 0xFF).toByte()
        out[4] = ((timestamp ushr 16) and 0xFF).toByte()
        out[5] = ((timestamp ushr 8) and 0xFF).toByte()
        out[6] = (timestamp and 0xFF).toByte()
        out[7] = ((timestamp ushr 24) and 0xFF).toByte()
        payload.copyInto(out, 11)
        return out
    }

    private fun header(withVideo: Boolean = true, withAudio: Boolean = true): ByteArray {
        val flags = (if (withAudio) 0x04 else 0) or (if (withVideo) 0x01 else 0)
        return byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, flags.toByte(), 0, 0, 0, 9, 0, 0, 0, 0)
    }

    @Test
    fun skipsFileHeaderAndReadsTags() {
        val tags = mutableListOf<FlvTag>()
        val parser = FlvTagParser { tags += it }
        val stream = header() + tag(9, 0, byteArrayOf(0x17, 0, 0)) + tag(8, 40, byteArrayOf(0xAF.toByte(), 0))
        parser.feed(stream)
        assertEquals(2, tags.size)
        assertEquals(FlvTag.VIDEO, tags[0].type)
        assertEquals(0, tags[0].timestamp)
        assertEquals(40, tags[1].timestamp)
        assertEquals(2, tags[1].payload.size)
    }

    @Test
    fun handlesArbitraryChunkBoundaries() {
        val tags = mutableListOf<FlvTag>()
        val parser = FlvTagParser { tags += it }
        val payload = ByteArray(5000) { (it % 251).toByte() }
        val stream = header() + tag(9, 1234, payload) + tag(9, 5678, payload)
        for (b in stream) parser.feed(byteArrayOf(b))
        assertEquals(2, tags.size)
        assertEquals(1234, tags[0].timestamp)
        assertEquals(5678, tags[1].timestamp)
        assertEquals(5000, tags[0].payload.size)
        assertTrue(tags[0].payload.contentEquals(payload))
    }

    @Test
    fun acceptsRawTagsWithoutHeader() {
        val tags = mutableListOf<FlvTag>()
        val parser = FlvTagParser { tags += it }
        parser.feed(tag(18, 0, byteArrayOf(1, 2, 3)))
        assertEquals(1, tags.size)
        assertEquals(FlvTag.SCRIPT, tags[0].type)
    }

    @Test
    fun handlesExtendedTimestamp() {
        val tags = mutableListOf<FlvTag>()
        val parser = FlvTagParser { tags += it }
        val ts = 0x01000005
        parser.feed(header() + tag(9, ts, byteArrayOf(9)))
        assertEquals(ts, tags[0].timestamp)
    }
}
