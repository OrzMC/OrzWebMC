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
 * 现行规则（2026-12，X Live Studio →「管理源」→ 编码器设置）：
 * `串流码 = <key>`，`RTMPS = rtmps://b.live.x.com/x` → 实际推流地址 `rtmps://b.live.x.com/x/<key>`，
 * 推荐 1920×1080 / 30fps / 视频 9.0 Mbps / 音频 128 kbps，只接受 RTMPS。
 */
class XProviderTest {

    private val x = XProvider(maxHeight = 1080, maxFps = 60, maxBitrateKbps = 9000)
    private val allowed = LiveRelayConfig.DEFAULT_ALLOWED_HOSTS

    private fun validate(input: String): TargetUrl.Verdict =
        TargetUrl.validate(x.ingestUrl(input), allowed)

    @Test
    fun buildsUrlFromKeyOnly() {
        // 最常见路径：用户只从 X 复制「串流码」
        val ok = assertIs<TargetUrl.Verdict.Ok>(validate("just-a-key"))
        assertEquals("rtmps://b.live.x.com/x/just-a-key", ok.url)
        val target = TargetUrl.split(ok.url)
        assertTrue(target.tls, "X 只接受 RTMPS")
        assertEquals(443, target.port)
        assertEquals("b.live.x.com", target.host)
        assertEquals("x", target.app)
        assertEquals("just-a-key", target.streamName)
    }

    @Test
    fun keepsFullUrlAsIs() {
        val url = "rtmps://b.live.x.com/x/abc123"
        assertEquals(url, x.ingestUrl(url))
        val ok = assertIs<TargetUrl.Verdict.Ok>(validate(url))
        assertEquals("b.live.x.com", ok.host)
    }

    @Test
    fun addsSchemeWhenHostPathPasted() {
        val ok = assertIs<TargetUrl.Verdict.Ok>(validate("b.live.x.com/x/key789"))
        assertEquals("rtmps://b.live.x.com/x/key789", ok.url)
    }

    @Test
    fun acceptsRegionHostVariants() {
        // a./b./… 都可能是地区入口，白名单用 *.live.x.com 覆盖
        assertIs<TargetUrl.Verdict.Ok>(validate("rtmps://a.live.x.com/x/key"))
        assertIs<TargetUrl.Verdict.Ok>(validate("rtmps://b.live.x.com/x/key"))
    }

    @Test
    fun rejectsHostsOutsideAllowList() {
        val bad = assertIs<TargetUrl.Verdict.Invalid>(validate("rtmps://evil.example.com/x/key"))
        assertTrue(bad.reason.contains("不在允许列表"))
    }

    @Test
    fun isRegisteredAndSelectable() {
        val catalog = ProviderCatalog.builtin(1080, 60, 9000)
        val provider = assertNotNull(catalog.firstOrNull { it.id == "x" })
        assertEquals("X（Twitter）直播", provider.name)
        assertEquals(1080, provider.maxHeight)
        assertEquals(9000, provider.maxBitrateKbps, "X 推荐 9.0 Mbps，不能被全局上限卡到 8000")
        assertEquals(listOf("x"), ProviderCatalog(catalog).select(setOf("x")).all().map { it.id })
    }

    @Test
    fun defaultAllowListCoversCurrentAndLegacyHosts() {
        listOf("b.live.x.com", "a.live.x.com", "ingest-a.twimg.com", "live-api-s.twimg.com").forEach { host ->
            assertTrue(TargetUrl.hostAllowed(host, allowed), "$host 应在默认白名单里")
        }
        // 不能误放仿冒域名
        assertTrue(!TargetUrl.hostAllowed("evil-twimg.com", allowed))
        assertTrue(!TargetUrl.hostAllowed("live.x.com.evil.com", allowed))
    }
}
