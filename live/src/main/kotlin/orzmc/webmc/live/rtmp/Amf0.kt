package orzmc.webmc.live.rtmp

import java.io.ByteArrayOutputStream

/**
 * AMF0 最小实现：只覆盖 RTMP 握手后 `connect` / `createStream` / `publish` / `onStatus` 用得到的类型。
 *
 * 支持：null、boolean、number(double)、string、object、ecma array、strict array。
 * 不支持 reference / xml / typed object / date —— 直播推流用不到，遇到按 null 处理。
 */
internal class Amf0Writer {
    private val out = ByteArrayOutputStream(128)

    fun value(v: Any?): Amf0Writer {
        when (v) {
            null -> out.write(TYPE_NULL)
            is Boolean -> {
                out.write(TYPE_BOOLEAN)
                out.write(if (v) 1 else 0)
            }
            is Number -> {
                out.write(TYPE_NUMBER)
                writeDouble(v.toDouble())
            }
            is String -> writeString(v)
            is Map<*, *> -> {
                out.write(TYPE_OBJECT)
                writeProperties(v)
                out.write(0); out.write(0); out.write(TYPE_OBJECT_END)
            }
            is Iterable<*> -> {
                out.write(TYPE_STRICT_ARRAY)
                val items = v.toList()
                writeInt(items.size)
                items.forEach { value(it) }
            }
            else -> writeString(v.toString())
        }
        return this
    }

    /** AMF0 命令数组：`[name, transactionId, ...args]`。 */
    fun command(name: String, transactionId: Double, vararg args: Any?): ByteArray {
        value(name)
        value(transactionId)
        args.forEach { value(it) }
        return out.toByteArray()
    }

    fun raw(): ByteArray = out.toByteArray()

    private fun writeString(s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        if (bytes.size > 0xFFFF) {
            out.write(TYPE_LONG_STRING)
            writeInt(bytes.size)
        } else {
            out.write(TYPE_STRING)
            out.write(bytes.size ushr 8)
            out.write(bytes.size and 0xFF)
        }
        out.write(bytes)
    }

    private fun writeProperties(map: Map<*, *>) {
        for ((k, v) in map) {
            val key = k?.toString() ?: continue
            if (key.length > 0xFFFF) continue
            val keyBytes = key.toByteArray(Charsets.UTF_8)
            out.write(keyBytes.size ushr 8)
            out.write(keyBytes.size and 0xFF)
            out.write(keyBytes)
            value(v)
        }
    }

    private fun writeDouble(d: Double) {
        val bits = java.lang.Double.doubleToLongBits(d)
        for (i in 7 downTo 0) out.write(((bits ushr (i * 8)) and 0xFF).toInt())
    }

    private fun writeInt(i: Int) {
        out.write((i ushr 24) and 0xFF)
        out.write((i ushr 16) and 0xFF)
        out.write((i ushr 8) and 0xFF)
        out.write(i and 0xFF)
    }

    companion object {
        const val TYPE_NUMBER = 0x00
        const val TYPE_BOOLEAN = 0x01
        const val TYPE_STRING = 0x02
        const val TYPE_OBJECT = 0x03
        const val TYPE_NULL = 0x05
        const val TYPE_UNDEFINED = 0x06
        const val TYPE_ECMA_ARRAY = 0x08
        const val TYPE_OBJECT_END = 0x09
        const val TYPE_STRICT_ARRAY = 0x0A
        const val TYPE_DATE = 0x0B
        const val TYPE_LONG_STRING = 0x0C
    }
}

/** AMF0 解析（够用即止：命令响应、onStatus）。 */
internal class Amf0Reader(private val buf: ByteArray, private var pos: Int = 0) {

    fun remaining(): Int = buf.size - pos

    fun readValue(): Any? {
        if (remaining() <= 0) return null
        return when (buf[pos++].toInt() and 0xFF) {
            Amf0Writer.TYPE_NUMBER -> readDouble()
            Amf0Writer.TYPE_BOOLEAN -> pos < buf.size && buf[pos++].toInt() != 0
            Amf0Writer.TYPE_STRING -> readUtf8(readUShort())
            Amf0Writer.TYPE_LONG_STRING -> readUtf8(readInt())
            Amf0Writer.TYPE_OBJECT -> readObject()
            Amf0Writer.TYPE_ECMA_ARRAY -> {
                readInt() // 声明长度不可靠，按对象读到 end marker
                readObject()
            }
            Amf0Writer.TYPE_STRICT_ARRAY -> {
                val n = readInt()
                val list = ArrayList<Any?>(n.coerceIn(0, 64))
                repeat(n) { list += readValue() }
                list
            }
            Amf0Writer.TYPE_NULL, Amf0Writer.TYPE_UNDEFINED -> null
            Amf0Writer.TYPE_DATE -> {
                readDouble(); pos += 2; null
            }
            else -> {
                // 未知类型：无法安全跳过，按空值收尾，避免解析器把后续命令读歪。
                pos = buf.size
                null
            }
        }
    }

    private fun readObject(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        while (pos + 2 < buf.size) {
            val keyLen = readUShort()
            if (keyLen == 0) {
                if (pos < buf.size && (buf[pos].toInt() and 0xFF) == Amf0Writer.TYPE_OBJECT_END) pos++
                break
            }
            val key = readUtf8(keyLen) ?: break
            map[key] = readValue()
        }
        return map
    }

    private fun readDouble(): Double {
        if (pos + 8 > buf.size) { pos = buf.size; return 0.0 }
        var bits = 0L
        for (i in 0 until 8) bits = (bits shl 8) or (buf[pos++].toLong() and 0xFF)
        return java.lang.Double.longBitsToDouble(bits)
    }

    private fun readUShort(): Int {
        if (pos + 2 > buf.size) { pos = buf.size; return 0 }
        val v = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
        return v
    }

    private fun readInt(): Int {
        if (pos + 4 > buf.size) { pos = buf.size; return 0 }
        var v = 0
        for (i in 0 until 4) v = (v shl 8) or (buf[pos++].toInt() and 0xFF)
        return v
    }

    private fun readUtf8(len: Int): String? {
        if (len < 0 || pos + len > buf.size) { pos = buf.size; return null }
        val s = String(buf, pos, len, Charsets.UTF_8)
        pos += len
        return s
    }
}
