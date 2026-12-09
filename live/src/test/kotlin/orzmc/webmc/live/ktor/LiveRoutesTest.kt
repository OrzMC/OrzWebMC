package orzmc.webmc.live.ktor

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.send
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import orzmc.webmc.live.LiveRelay
import orzmc.webmc.live.LiveRelayConfig
import orzmc.webmc.live.flv.FlvTag
import orzmc.webmc.live.provider.ProviderCatalog
import orzmc.webmc.live.provider.TargetUrl
import orzmc.webmc.live.rtmp.StreamSink
import orzmc.webmc.live.session.SessionManager
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class RecordingSink : StreamSink {
    val tags = mutableListOf<FlvTag>()

    override fun connectAndPublish() = Unit

    override fun sendTag(tag: FlvTag) {
        synchronized(tags) { tags += tag }
    }

    override fun close() = Unit
}

class LiveRoutesTest {

    private fun relay(token: String?, sink: RecordingSink): LiveRelay {
        val cfg = LiveRelayConfig(token = token)
        val catalog = ProviderCatalog.default(cfg)
        return LiveRelay(cfg, catalog, SessionManager(cfg, catalog) { sink })
    }

    @Test
    fun providersRequireToken() = testApplication {
        val relay = relay("secret", RecordingSink())
        application { relay.install(this) }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/live/api/providers").status)

        val ok = client.get("/live/api/providers") { header("X-Live-Token", "secret") }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertContains(ok.bodyAsText(), "bilibili")
        assertContains(ok.bodyAsText(), "youtube")
    }

    @Test
    fun replaceStopsPreviousSessionBeforeLimitCheck() = testApplication {
        // custom 平台要填完整 URL，所以得放行 127.0.0.1（否则会被 SSRF 白名单挡掉）
        val cfg = LiveRelayConfig(token = "secret", allowedHosts = setOf("127.0.0.1"))
        val catalog = ProviderCatalog.default(cfg)
        val relay = LiveRelay(cfg, catalog, SessionManager(cfg, catalog) { RecordingSink() })
        application { relay.install(this) }
        val body = """{"provider":"custom","key":"rtmp://127.0.0.1:19999/live/a","height":1080,"fps":30,"bitrateKbps":6000}"""

        val first = client.post("/live/api/sessions") {
            header("X-Live-Token", "secret")
            header("Content-Type", "application/json")
            setBody(body)
        }
        assertEquals(HttpStatusCode.Created, first.status)
        val firstJson = Json.parseToJsonElement(first.bodyAsText()).jsonObject
        val id = firstJson.getValue("id").jsonPrimitive.content
        // 第一路必须真的接上推流连接，才算占住同 IP 名额
        // （没接上的会话属于残留，会被 create() 直接回收 —— 见 SessionManagerChurnTest）
        relay.sessions.consumeNonce(firstJson.getValue("ingestPath").jsonPrimitive.content.substringAfterLast('/'))!!
            .start()
        kotlinx.coroutines.delay(200)

        // 不带 replace：同一 IP 第二路会被拒（maxSessionsPerIp = 1）
        val second = client.post("/live/api/sessions") {
            header("X-Live-Token", "secret")
            header("Content-Type", "application/json")
            setBody(body)
        }
        assertEquals(HttpStatusCode.TooManyRequests, second.status)

        // 带 replace：旧会话先被停掉，新会话能建起来（自动降档重开走这条路）
        val third = client.post("/live/api/sessions") {
            header("X-Live-Token", "secret")
            header("Content-Type", "application/json")
            setBody("""{"provider":"custom","key":"rtmp://127.0.0.1:19999/live/b","height":720,"fps":30,"bitrateKbps":2500,"replace":"$id"}""")
        }
        assertEquals(HttpStatusCode.Created, third.status)
        assertEquals(1, relay.sessions.all().size)
        assertNull(relay.sessions.byId(id))
    }

    @Test
    fun metricsRequireTokenAndReportResourceNumbers() = testApplication {
        val relay = relay("secret", RecordingSink())
        application { relay.install(this) }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/live/api/metrics").status)

        val ok = client.get("/live/api/metrics") { header("X-Live-Token", "secret") }
        assertEquals(HttpStatusCode.OK, ok.status)
        val body = ok.bodyAsText()
        // 诊断面板要用的三组数：JVM / 会话表 / 队列
        assertContains(body, "\"threads\"")
        assertContains(body, "\"sessionThreads\"")
        assertContains(body, "\"heapUsedMb\"")
        assertContains(body, "\"sessions\"")
        assertContains(body, "\"pendingNonces\"")
        assertContains(body, "\"perIpEntries\"")
        assertContains(body, "\"queuedBytes\"")
        assertContains(body, "\"uptimeMs\"")
        // JSON 必须能解析（指标是手拼的，别拼坏）
        val parsed = Json.parseToJsonElement(body).jsonObject
        assertEquals("0", parsed.getValue("sessionThreads").jsonPrimitive.content)
    }

    @Test
    fun staticAssetsAreServedWithoutToken() = testApplication {
        val relay = relay("secret", RecordingSink())
        application { relay.install(this) }

        // 前端资源本身不需要令牌（就是公开的 JS/CSS）
        val js = client.get("/live/assets/live.js")
        assertEquals(HttpStatusCode.OK, js.status)
        assertContains(js.bodyAsText(), "window.__webmcLive")

        val css = client.get("/live/assets/live.css")
        assertEquals(HttpStatusCode.OK, css.status)
        assertContains(css.bodyAsText(), ".live-dialog")

        val config = client.get("/live/assets/config.json")
        assertEquals(HttpStatusCode.OK, config.status)
        assertContains(config.bodyAsText(), "providers")

        // config.js 是给不内联的宿主直接 <script src> 用的
        val configJs = client.get("/live/assets/config.js")
        assertEquals(HttpStatusCode.OK, configJs.status)
        assertContains(configJs.bodyAsText(), "window.__webmcLive=")

        assertEquals(HttpStatusCode.NotFound, client.get("/live/assets/nope.js").status)
        // 禁用时资源也不暴露
        val off = relay(null, RecordingSink())
        val offApp = testApplication {
            application { off.install(this) }
            assertEquals(HttpStatusCode.NotFound, client.get("/live/assets/live.js").status)
        }
    }

    @Test
    fun disabledRelayIsInvisible() = testApplication {
        val relay = relay(null, RecordingSink())
        application { relay.install(this) }
        assertEquals(HttpStatusCode.NotFound, client.get("/live/api/providers").status)
    }

    @Test
    fun rejectsUnsafeCustomTargetAndUnknownProvider() = testApplication {
        val relay = relay("secret", RecordingSink())
        application { relay.install(this) }

        val unsafe = client.post("/live/api/sessions") {
            header("X-Live-Token", "secret")
            contentType(ContentType.Application.Json)
            setBody("""{"provider":"custom","key":"rtmp://127.0.0.1:1935/live/x"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, unsafe.status)

        val unknown = client.post("/live/api/sessions") {
            header("X-Live-Token", "secret")
            contentType(ContentType.Application.Json)
            setBody("""{"provider":"twitch","key":"x"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
    }

    @Test
    fun streamsBrowserChunksIntoRtmpSink() = testApplication {
        val sink = RecordingSink()
        val relay = relay("secret", sink)
        application { relay.install(this) }

        val created = client.post("/live/api/sessions") {
            header("X-Live-Token", "secret")
            contentType(ContentType.Application.Json)
            setBody("""{"provider":"bilibili","key":"?streamname=live_1&key=abc","height":720,"fps":30,"bitrateKbps":2500}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val body = Json.parseToJsonElement(created.bodyAsText()).jsonObject
        val ingestPath = body["ingestPath"]!!.jsonPrimitive.content
        assertTrue(ingestPath.startsWith("/live/ingest/"))

        val wsClient = createClient { install(WebSockets) }
        wsClient.webSocket(ingestPath) {
            send(Frame.Binary(true, flvVideo()))
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && synchronized(sink.tags) { sink.tags.isEmpty() }) {
                delay(50)
            }
        }

        val tags = synchronized(sink.tags) { sink.tags.toList() }
        assertTrue(tags.isNotEmpty(), "服务端没有把分片转成 RTMP 消息")
        assertEquals(9, tags.first().type)

        // 会话在 WS 关闭后应被回收
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && relay.sessions.all().isNotEmpty()) {
            delay(50)
        }
        assertTrue(relay.sessions.all().isEmpty())
    }

    @Test
    fun nonceIsSingleUse() = testApplication {
        val relay = relay("secret", RecordingSink())
        application { relay.install(this) }

        val created = client.post("/live/api/sessions") {
            header("X-Live-Token", "secret")
            contentType(ContentType.Application.Json)
            setBody("""{"provider":"bilibili","key":"?streamname=live_1&key=abc"}""")
        }
        val ingestPath = Json.parseToJsonElement(created.bodyAsText()).jsonObject["ingestPath"]!!.jsonPrimitive.content

        val wsClient = createClient { install(WebSockets) }
        wsClient.webSocket(ingestPath) { /* 用掉 nonce */ }

        var rejected = false
        var closeCode = -1
        try {
            wsClient.webSocket(ingestPath) {
                try {
                    for (frame in incoming) { /* 期望服务端立即关闭 */ }
                } catch (_: Exception) {
                    // 连接被异常关闭也算拒绝
                }
                closeCode = closeReason.await()?.code?.toInt() ?: -1
            }
        } catch (_: Exception) {
            rejected = true
        }
        assertTrue(
            rejected || closeCode == CloseReason.Codes.VIOLATED_POLICY.code.toInt(),
            "同一个 nonce 不应能建立第二次推流（closeCode=$closeCode）",
        )
    }

    private fun flvVideo(): ByteArray {
        val payload = byteArrayOf(0x17, 0, 0, 0, 0, 1, 2, 3)
        val tag = ByteArray(11 + payload.size + 4)
        tag[0] = 9
        tag[3] = payload.size.toByte()
        payload.copyInto(tag, 11)
        val header = byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, 1, 0, 0, 0, 9, 0, 0, 0, 0)
        return header + tag
    }
}
