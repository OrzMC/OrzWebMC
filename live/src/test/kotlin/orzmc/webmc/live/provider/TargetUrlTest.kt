package orzmc.webmc.live.provider

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TargetUrlTest {

    private val allowed = setOf("live-push.bilivideo.com", "*.youtube.com")

    @Test
    fun acceptsWhitelistedRtmp() {
        val v = TargetUrl.validate("rtmp://live-push.bilivideo.com/live-bvc/?streamname=x&key=y", allowed)
        assertIs<TargetUrl.Verdict.Ok>(v)
        assertEquals("live-push.bilivideo.com", v.host)
    }

    @Test
    fun acceptsRtmpsAndWildcardSuffix() {
        val v = TargetUrl.validate("rtmps://a.rtmps.youtube.com/live2/secret", allowed)
        assertIs<TargetUrl.Verdict.Ok>(v)
    }

    @Test
    fun rejectsUnknownHost() {
        val v = TargetUrl.validate("rtmp://127.0.0.1/live/x", allowed)
        assertIs<TargetUrl.Verdict.Invalid>(v)
        assertTrue(v.reason.contains("127.0.0.1"))
    }

    @Test
    fun wildcardDoesNotMatchLookalikeDomain() {
        assertFalse(TargetUrl.hostAllowed("evilyoutube.com", allowed))
        assertFalse(TargetUrl.hostAllowed("notyoutube.com.evil.io", allowed))
        assertTrue(TargetUrl.hostAllowed("sub.youtube.com", allowed))
    }

    @Test
    fun rejectsWrongSchemeAndWhitespace() {
        assertIs<TargetUrl.Verdict.Invalid>(TargetUrl.validate("http://live-push.bilivideo.com/x", allowed))
        assertIs<TargetUrl.Verdict.Invalid>(TargetUrl.validate("rtmp://live-push.bilivideo.com/a b", allowed))
        assertIs<TargetUrl.Verdict.Invalid>(TargetUrl.validate("rtmp://live-push.bilivideo.com", allowed))
    }

    @Test
    fun rejectsInvalidPort() {
        assertIs<TargetUrl.Verdict.Invalid>(TargetUrl.validate("rtmp://live-push.bilivideo.com:99999/a", allowed))
    }

    @Test
    fun redactKeepsOnlyHost() {
        val redacted = TargetUrl.redact("rtmps://a.rtmps.youtube.com:443/live2/super-secret-key")
        assertEquals("rtmps://a.rtmps.youtube.com:443/***", redacted)
        assertFalse(redacted.contains("super-secret"))
    }

    @Test
    fun splitsAppAndStreamNameWithQuery() {
        val target = TargetUrl.split("rtmp://live-push.bilivideo.com/live-bvc/?streamname=live_1&key=abc")
        assertEquals("live-push.bilivideo.com", target.host)
        assertEquals(1935, target.port)
        assertEquals("live-bvc", target.app)
        assertEquals("?streamname=live_1&key=abc", target.streamName)
        assertFalse(target.tls)
    }

    @Test
    fun splitsTlsDefaultsTo443() {
        val target = TargetUrl.split("rtmps://a.rtmps.youtube.com/live2/abc-123")
        assertEquals(443, target.port)
        assertEquals("live2", target.app)
        assertEquals("abc-123", target.streamName)
        assertTrue(target.tls)
    }
}
