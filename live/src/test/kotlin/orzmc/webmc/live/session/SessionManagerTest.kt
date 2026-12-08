package orzmc.webmc.live.session

import orzmc.webmc.live.LiveRelayConfig
import orzmc.webmc.live.flv.FlvTag
import orzmc.webmc.live.provider.ProviderCatalog
import orzmc.webmc.live.rtmp.StreamSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private class RecordingSink : StreamSink {
    val tags = mutableListOf<FlvTag>()

    @Volatile
    var closed = false

    override fun connectAndPublish() = Unit

    override fun sendTag(tag: FlvTag) {
        synchronized(tags) { tags += tag }
    }

    override fun close() {
        closed = true
    }
}

class SessionManagerTest {

    private fun config(
        maxSessions: Int = 2,
        maxPerIp: Int = 1,
        allowedHosts: Set<String> = LiveRelayConfig.DEFAULT_ALLOWED_HOSTS,
    ) = LiveRelayConfig(
        token = "secret",
        maxSessions = maxSessions,
        maxSessionsPerIp = maxPerIp,
        allowedHosts = allowedHosts,
        idleTimeout = 5.seconds,
    )

    private fun manager(cfg: LiveRelayConfig, sink: RecordingSink): SessionManager =
        SessionManager(cfg, ProviderCatalog.default(cfg)) { sink }

    private fun flvStream(): ByteArray {
        val header = byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, 1, 0, 0, 0, 9, 0, 0, 0, 0)
        val payload = byteArrayOf(0x17, 0, 0, 0, 0, 9, 9)
        val tag = ByteArray(11 + payload.size + 4)
        tag[0] = 9
        tag[3] = payload.size.toByte()
        payload.copyInto(tag, 11)
        return header + tag
    }

    @Test
    fun createsSessionAndStreamsTagsToSink() {
        val sink = RecordingSink()
        val cfg = config()
        val sessions = manager(cfg, sink)
        val created = sessions.create(CreateSessionRequest("bilibili", "?streamname=live_1&key=abc"), "10.0.0.1")
        val ok = assertIs<CreateSessionResult.Ok>(created)
        assertEquals("bilibili", ok.session.provider.id)
        assertEquals(1080, ok.session.height) // 平台上限
        assertEquals(30, ok.session.fps)

        val session = assertNotNull(sessions.consumeNonce(ok.nonce))
        assertNull(sessions.consumeNonce(ok.nonce), "nonce 只能使用一次")

        session.start()
        awaitState(session, SessionState.LIVE)
        session.feed(flvStream())

        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && synchronized(sink.tags) { sink.tags.isEmpty() }) {
            Thread.sleep(20)
        }
        assertTrue(synchronized(sink.tags) { sink.tags.isNotEmpty() }, "sink 没有收到 tag")

        session.stop()
        assertEquals(SessionState.STOPPED, session.state)
        assertTrue(sink.closed)
        sessions.remove(session)
        assertEquals(0, sessions.activeCount())
        sessions.close()
    }

    @Test
    fun enforcesConcurrencyLimitPerIp() {
        val cfg = config(maxSessions = 2, maxPerIp = 1)
        val sessions = manager(cfg, RecordingSink())
        assertIs<CreateSessionResult.Ok>(sessions.create(CreateSessionRequest("bilibili", "?a=1"), "10.0.0.1"))
        val second = sessions.create(CreateSessionRequest("youtube", "abc"), "10.0.0.1")
        val rejected = assertIs<CreateSessionResult.Rejected>(second)
        assertEquals(429, rejected.status)
        sessions.close()
    }

    @Test
    fun rejectsUnknownProviderAndUnsafeTargets() {
        val sessions = manager(config(), RecordingSink())
        assertEquals(400, assertIs<CreateSessionResult.Rejected>(
            sessions.create(CreateSessionRequest("twitch", "key"), "1.1.1.1"),
        ).status)
        assertEquals(400, assertIs<CreateSessionResult.Rejected>(
            sessions.create(CreateSessionRequest("bilibili", "   "), "1.1.1.1"),
        ).status)
        // custom 平台默认白名单不含 127.0.0.1，防 SSRF
        assertEquals(400, assertIs<CreateSessionResult.Rejected>(
            sessions.create(CreateSessionRequest("custom", "rtmp://127.0.0.1:1935/live/x"), "1.1.1.1"),
        ).status)
        sessions.close()
    }

    @Test
    fun clampsRequestedQualityToLimits() {
        val sessions = manager(config(), RecordingSink())
        val created = sessions.create(
            CreateSessionRequest("bilibili", "?a=1", height = 4320, fps = 120, bitrateKbps = 50_000),
            "2.2.2.2",
        )
        val session = assertIs<CreateSessionResult.Ok>(created).session
        assertEquals(1080, session.height)
        assertEquals(30, session.fps)
        assertEquals(8000, session.bitrateKbps)
        sessions.close()
    }

    @Test
    fun disabledWhenTokenMissing() {
        val cfg = LiveRelayConfig(token = null)
        val sessions = SessionManager(cfg, ProviderCatalog.default(cfg)) { RecordingSink() }
        val rejected = sessions.create(CreateSessionRequest("bilibili", "?a=1"), "1.1.1.1")
        assertEquals(404, assertIs<CreateSessionResult.Rejected>(rejected).status)
        sessions.close()
    }

    private fun awaitState(session: LiveSession, expected: SessionState) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            if (session.state == expected) return
            Thread.sleep(20)
        }
        error("session 未进入 ${expected}，当前 ${session.state}（${session.error}）")
    }
}
