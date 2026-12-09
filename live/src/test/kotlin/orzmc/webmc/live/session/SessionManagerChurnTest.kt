package orzmc.webmc.live.session

import orzmc.webmc.live.LiveRelayConfig
import orzmc.webmc.live.flv.FlvTag
import orzmc.webmc.live.provider.ProviderCatalog
import orzmc.webmc.live.rtmp.StreamSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 长时间运行不能越跑越占资源。
 *
 * 这里守的是「会话表 / 同 IP 计数 / 一次性 nonce」不会因为反复建-停、只建不连而泄漏 ——
 * 这几处一旦泄漏，后果不是慢一点，而是**限额被永久占满、新直播全都 429**。
 */
class SessionManagerChurnTest {

    private class NoopSink : StreamSink {
        override fun connectAndPublish() = Unit
        override fun sendTag(tag: FlvTag) = Unit
        override fun close() = Unit
    }

    private fun config() = LiveRelayConfig(
        token = "secret",
        allowedHosts = setOf("127.0.0.1"),
        maxSessions = 2,
        maxSessionsPerIp = 1,
        idleTimeout = 5.seconds,
        nonceTtl = 1.seconds,
    )

    private fun manager(cfg: LiveRelayConfig) =
        SessionManager(cfg, ProviderCatalog.default(cfg)) { NoopSink() }

    private fun request() = CreateSessionRequest(
        provider = "custom",
        key = "rtmp://127.0.0.1:1935/live/x",
        height = 720,
        fps = 30,
        bitrateKbps = 2500,
    )

    @Test
    fun repeatedStartStopDoesNotLeakIpSlots() {
        val sessions = manager(config())
        // 同 IP 限额是 1：只要计数没回收，第二次就会 429。跑 40 轮仍然能建。
        repeat(40) { i ->
            val ok = assertIs<CreateSessionResult.Ok>(sessions.create(request(), "10.0.0.1"), "第 $i 轮")
            val session = sessions.consumeNonce(ok.nonce)!!
            session.start()
            session.stop("测试停止")
            sessions.remove(session)
        }
        assertEquals(0, sessions.all().size, "会话表必须清空")
        assertEquals(0, sessions.activeCount())
    }

    @Test
    fun sessionsCreatedButNeverConnectedAreSwept() {
        val cfg = config()
        val sessions = manager(cfg)
        // 只建会话、不连 WS（用户取消屏幕共享/关页面）：不能永久占着同 IP 名额
        repeat(3) { sessions.create(request(), "10.0.0.2") }
        assertTrue(sessions.all().isNotEmpty())

        Thread.sleep(1500)          // 超过 nonceTtl
        sessions.sweepExpired()

        assertEquals(0, sessions.all().size, "过期 nonce 对应的会话必须被回收")
        // 回收后同一个 IP 还能继续建
        assertIs<CreateSessionResult.Ok>(sessions.create(request(), "10.0.0.2"))
    }

    @Test
    fun closeReleasesEverything() {
        val sessions = manager(config())
        sessions.create(request(), "10.0.0.3")
        sessions.close()
        assertEquals(0, sessions.all().size)
        assertEquals(0, sessions.activeCount())
    }
}
