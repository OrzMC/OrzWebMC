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
        val first = assertIs<CreateSessionResult.Ok>(
            sessions.create(CreateSessionRequest("bilibili", "?a=1"), "10.0.0.1"),
        )
        // 「建了但没连上」的会话会被视为残留并回收，所以这里必须真的接上推流连接才算占名额
        val live = assertNotNull(sessions.consumeNonce(first.nonce))
        live.start()
        Thread.sleep(200)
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

class MultiTargetSessionTest {

    private fun config() = LiveRelayConfig(
        token = "secret",
        maxSessions = 4,
        maxSessionsPerIp = 4,
        maxTargetsPerSession = 2,
        allowedHosts = LiveRelayConfig.DEFAULT_ALLOWED_HOSTS,
    )

    @Test
    fun createsSessionWithTwoPlatforms() {
        val sink = RecordingSink2()
        val cfg = config()
        val sessions = SessionManager(cfg, ProviderCatalog.default(cfg)) { _ -> sink }
        val created = sessions.create(
            CreateSessionRequest(
                targets = listOf(
                    StreamTarget("youtube", "yt-key"),
                    StreamTarget("bilibili", "?streamname=live_1&key=abc"),
                ),
                height = 720,
                fps = 30,
                bitrateKbps = 2500,
            ),
            "10.0.0.1",
        )
        val ok = assertIs<CreateSessionResult.Ok>(created)
        assertEquals("youtube+bilibili", ok.session.stats().provider)
        assertEquals(2, ok.session.targets.size)
        assertEquals(2, ok.session.stats().targets.size)
        sessions.close()
    }

    @Test
    fun rejectsTooManyTargets() {
        val cfg = config()
        val sessions = SessionManager(cfg, ProviderCatalog.default(cfg)) { _ -> RecordingSink2() }
        val rejected = sessions.create(
            CreateSessionRequest(
                targets = listOf(
                    StreamTarget("youtube", "a"),
                    StreamTarget("bilibili", "?b=1"),
                    StreamTarget("youtube", "c"),
                ),
            ),
            "10.0.0.2",
        )
        val r = assertIs<CreateSessionResult.Rejected>(rejected)
        assertEquals(400, r.status)
        assertTrue(r.message.contains("最多同时推到"))
        sessions.close()
    }

    @Test
    fun dedupesIdenticalTargets() {
        val cfg = config()
        val sessions = SessionManager(cfg, ProviderCatalog.default(cfg)) { _ -> RecordingSink2() }
        val created = sessions.create(
            CreateSessionRequest(
                targets = listOf(
                    StreamTarget("youtube", "same-key"),
                    StreamTarget("youtube", "same-key"),
                ),
            ),
            "10.0.0.3",
        )
        val ok = assertIs<CreateSessionResult.Ok>(created)
        assertEquals(1, ok.session.targets.size)
        sessions.close()
    }

    @Test
    fun keepsBackwardCompatibleSingleTarget() {
        val cfg = config()
        val sessions = SessionManager(cfg, ProviderCatalog.default(cfg)) { _ -> RecordingSink2() }
        val created = sessions.create(CreateSessionRequest(provider = "bilibili", key = "?a=1"), "10.0.0.4")
        val ok = assertIs<CreateSessionResult.Ok>(created)
        assertEquals(1, ok.session.targets.size)
        sessions.close()
    }

    private class RecordingSink2 : orzmc.webmc.live.rtmp.StreamSink {
        override fun connectAndPublish() = Unit
        override fun sendTag(tag: orzmc.webmc.live.flv.FlvTag) = Unit
        override fun close() = Unit
    }
}
