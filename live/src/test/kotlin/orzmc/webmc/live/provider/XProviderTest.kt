package orzmc.webmc.live.provider

import orzmc.webmc.live.LiveRelayConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * X（Twitter）平台的地址拼装与白名单。
 *
 * 用户手上可能是「完整地址」也可能是「只要密钥」，也可能只给了「服务器地址 + 密钥」的拼接形态，
 * 三种都得能用；而拼出来的主机仍然必须过白名单（防 SSRF）。
 */
class XProviderTest {

    private val x = XProvider(maxHeight = 1080, maxFps = 60, maxBitrateKbps = 9000)
    private val allowed = LiveRelayConfig.DEFAULT_ALLOWED_HOSTS

    private fun validate(input: String): TargetUrl.Verdict =
        TargetUrl.validate(x.ingestUrl(input), allowed)

    @Test
    fun keepsFullUrlAsIs() {
        val url = "rtmps://ingest-a.twimg.com:443/live/abc123"
        assertEquals(url, x.ingestUrl(url))
        val ok = assertIs<TargetUrl.Verdict.Ok>(validate(url))
        assertEquals("ingest-a.twimg.com", ok.host)
        val target = TargetUrl.split(ok.url)
        assertTrue(target.tls)
        assertEquals(443, target.port)
        assertEquals("live", target.app)
        assertEquals("abc123", target.streamName)
    }

    @Test
    fun addsSchemeWhenHostPathPasted() {
        // 只把「服务器地址 + 密钥」拼起来粘进来（没写 rtmps://）
        val ok = assertIs<TargetUrl.Verdict.Ok>(validate("ingest-b.twimg.com:443/live/key789"))
        assertEquals("rtmps://ingest-b.twimg.com:443/live/key789", ok.url)
        assertEquals(443, TargetUrl.split(ok.url).port)
    }

    @Test
    fun buildsUrlFromKeyOnly() {
        val ok = assertIs<TargetUrl.Verdict.Ok>(validate("just-a-key"))
        assertEquals("rtmps://ingest-a.twimg.com:443/live/just-a-key", ok.url)
    }

    @Test
    fun rejectsHostsOutsideAllowList() {
        val bad = assertIs<TargetUrl.Verdict.Invalid>(validate("rtmps://evil.example.com/live/key"))
        assertTrue(bad.reason.contains("不在允许列表"))
    }

    @Test
    fun isRegisteredAndSelectable() {
        val catalog = ProviderCatalog.builtin(1080, 60, 8000)
        val provider = assertNotNull(catalog.firstOrNull { it.id == "x" })
        assertEquals("X（Twitter）直播", provider.name)
        assertEquals(1080, provider.maxHeight)
        // 只开 x 时，目录里应该只有它
        val only = ProviderCatalog(catalog).select(setOf("x")).all()
        assertEquals(listOf("x"), only.map { it.id })
    }

    @Test
    fun xHostsAreInDefaultAllowList() {
        // 默认白名单必须能覆盖 X 的入口，否则开箱即用会失败
        listOf("ingest-a.twimg.com", "ingest-b.twimg.com", "live-api-s.twimg.com").forEach { host ->
            assertTrue(TargetUrl.hostAllowed(host, allowed), "$host 应在默认白名单里")
        }
        assertTrue(!TargetUrl.hostAllowed("evil-twimg.com", allowed))
    }
}
