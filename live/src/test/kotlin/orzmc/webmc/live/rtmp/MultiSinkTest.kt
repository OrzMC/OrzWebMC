package orzmc.webmc.live.rtmp

import orzmc.webmc.live.flv.FlvTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class Sink(
    private val failConnect: Boolean = false,
    private val failSendAfter: Int = -1,
) : StreamSink {
    val tags = mutableListOf<FlvTag>()
    var closed = false
    var sent = 0

    override fun connectAndPublish() {
        if (failConnect) throw RtmpException("boom")
    }

    override fun sendTag(tag: FlvTag) {
        sent++
        if (failSendAfter >= 0 && sent > failSendAfter) throw RtmpException("send boom")
        tags += tag
    }

    override fun close() {
        closed = true
    }
}

class MultiSinkTest {

    private fun tag(ts: Int) = FlvTag(9, ts, byteArrayOf(0x27, 0x01, ts.toByte()))

    private fun multi(vararg sinks: Sink) = MultiSink(
        sinks.mapIndexed { i, s -> MultiSink.Entry("fake$i", "rtmp://host$i/***", s) },
    )

    @Test
    fun fansOutToEveryTarget() {
        val a = Sink()
        val b = Sink()
        val sink = multi(a, b)
        sink.connectAndPublish()

        sink.sendTag(tag(1))
        sink.sendTag(tag(2))

        assertEquals(2, a.tags.size)
        assertEquals(2, b.tags.size)
        assertTrue(sink.statuses().all { it.connected })
    }

    @Test
    fun keepsOtherTargetsWhenOneFailsToConnect() {
        val ok = Sink()
        val bad = Sink(failConnect = true)
        val sink = multi(ok, bad)

        sink.connectAndPublish() // 不应抛：还有一个连上了

        val statuses = sink.statuses()
        assertTrue(statuses[0].connected)
        assertFalse(statuses[1].connected)
        assertEquals("boom", statuses[1].error)

        sink.sendTag(tag(1))
        assertEquals(1, ok.tags.size, "失败的目标不应阻止其它目标继续推")
    }

    @Test
    fun marksTargetDeadAfterSendFailureButKeepsOthers() {
        val flaky = Sink(failSendAfter = 1)
        val healthy = Sink()
        val sink = multi(flaky, healthy)
        sink.connectAndPublish()

        sink.sendTag(tag(1))
        sink.sendTag(tag(2))
        sink.sendTag(tag(3))

        assertEquals(1, flaky.tags.size)
        assertEquals(3, healthy.tags.size)
        assertFalse(sink.statuses()[0].connected)
        assertTrue(sink.statuses()[1].connected)
    }

    @Test
    fun failsWhenAllTargetsFail() {
        val sink = multi(Sink(failConnect = true), Sink(failConnect = true))
        val error = assertFailsWith<RtmpException> { sink.connectAndPublish() }
        assertTrue(error.message.orEmpty().contains("所有推流目标"))
    }

    @Test
    fun tracksBytesPerTarget() {
        // 双平台长跑要能分清「是谁少收了」：每个目标单独累计字节数
        val a = Sink()
        val b = Sink()
        val m = multi(a, b)
        m.connectAndPublish()
        repeat(3) { m.sendTag(tag(it * 10)) }
        val statuses = m.statuses()
        assertEquals(2, statuses.size)
        statuses.forEach { t ->
            assertTrue(t.bytesSent > 0, "每个目标都要有自己的字节计数")
        }
        // 两个目标收到的是同一份数据 → 字节数应该相等
        assertEquals(statuses[0].bytesSent, statuses[1].bytesSent)
    }
}
