package orzmc.webmc.live.rtmp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Amf0Test {

    @Test
    fun encodesCommandWithPrimitives() {
        val payload = Amf0Writer().command("connect", 1.0, mapOf("app" to "live2", "fpad" to false))
        val reader = Amf0Reader(payload)
        assertEquals("connect", reader.readValue())
        assertEquals(1.0, reader.readValue())
        val props = reader.readValue()
        assertIs<Map<*, *>>(props)
        assertEquals("live2", props["app"])
        assertEquals(false, props["fpad"])
        assertEquals(0, reader.remaining())
    }

    @Test
    fun decodesNestedObjectAndArrays() {
        val payload = Amf0Writer().command(
            "onStatus",
            0.0,
            null,
            mapOf("code" to "NetStream.Publish.Start", "level" to "status", "list" to listOf(1.0, "x")),
        )
        val reader = Amf0Reader(payload)
        assertEquals("onStatus", reader.readValue())
        reader.readValue()
        assertEquals(null, reader.readValue())
        val status = reader.readValue() as Map<*, *>
        assertEquals("NetStream.Publish.Start", status["code"])
        val list = status["list"] as List<*>
        assertEquals(2, list.size)
        assertEquals("x", list[1])
    }

    @Test
    fun longStringUsesLongForm() {
        val long = "x".repeat(70_000)
        val payload = Amf0Writer().value(long).raw()
        assertEquals(Amf0Writer.TYPE_LONG_STRING, payload[0].toInt())
        val reader = Amf0Reader(payload)
        assertEquals(long.length, (reader.readValue() as String).length)
    }

    @Test
    fun truncatedInputDoesNotThrow() {
        val payload = Amf0Writer().command("createStream", 2.0, null)
        val reader = Amf0Reader(payload.copyOfRange(0, payload.size - 1))
        assertTrue(reader.readValue() is String)
        // 剩下的被截断，只要求不抛异常、不越界
        while (reader.remaining() > 0) reader.readValue()
    }
}
