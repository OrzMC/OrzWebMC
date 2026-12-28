package orzmc.webmc

import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RoutesTest {

    private fun makeData(): Path {
        val root = Files.createTempDirectory("webmc-routes")
        val dir = Files.createDirectories(root.resolve("26.3"))
        Files.writeString(
            dir.resolve("client.html"),
            """<html><head><meta charset="utf-8"></head><body>""" +
                """<script>window.eaglercraftXOpts = { container: "x" };</script></body></html>""",
        )
        Files.writeString(dir.resolve("meta.json"), """{"id":"26.3","name":"Test Client","protocol":777,"runtime":"wasm-gc"}""")
        Files.createDirectories(dir.resolve("assets"))
        Files.writeString(dir.resolve("assets/test.js"), "console.log('ok');")
        return root
    }

    private fun cfg(
        data: Path,
        token: String? = null,
        frameAncestors: String = "*",
        serverPresets: List<String> = emptyList(),
        defaultServer: String? = null,
    ) = Config(
        host = "127.0.0.1",
        port = 0,
        dataDir = data,
        cacheDir = data.resolve(".cache"),
        defaultVersion = null,
        frameAncestors = frameAncestors,
        accessToken = token,
        corsOrigin = "*",
        publicBaseUrl = null,
        serverPresets = serverPresets,
        defaultServer = defaultServer,
    )

    @Test
    fun listsVersionsAndServesPatchedPlay() = testApplication {
        val data = makeData()
        application { module(cfg(data)) }

        val api = client.get("/api/versions")
        assertEquals(HttpStatusCode.OK, api.status)
        assertContains(api.bodyAsText(), "26.3")
        assertContains(api.bodyAsText(), "/play?version=26.3")

        val play = client.get("/play?version=26.3")
        assertEquals(HttpStatusCode.OK, play.status)
        assertContains(play.bodyAsText(), "<iframe")
        assertContains(play.bodyAsText(), "/play/raw?version=26.3")
        assertContains(play.bodyAsText(), "全屏")
        assertContains(play.bodyAsText(), "keyboard-map")
        assertContains(play.bodyAsText(), "id=\"share\"")
        assertContains(play.bodyAsText(), "id=\"share-popover\"")
        assertContains(play.bodyAsText(), "share-copy-link")
        assertContains(play.bodyAsText(), "/embed?version=26.3")
        assertContains(play.bodyAsText(), "嵌入代码已复制到剪贴板")

        val raw = client.get("/play/raw?version=26.3&server=wss%3A%2F%2Fexample.com")
        assertEquals(HttpStatusCode.OK, raw.status)
        assertContains(raw.bodyAsText(), "joinServer")
        assertContains(raw.bodyAsText(), "OrzWebMC keyboard shim")
        assertContains(raw.headers["Content-Security-Policy"].orEmpty(), "frame-ancestors *")

        val embed = client.get("/embed?version=26.3&server=wss%3A%2F%2Fexample.com")
        assertEquals(HttpStatusCode.OK, embed.status)
        assertContains(embed.bodyAsText(), "<iframe")
        assertContains(embed.bodyAsText(), "/play/raw?")

        val root = client.get("/")
        assertEquals(HttpStatusCode.OK, root.status)
        assertContains(root.bodyAsText(), "Test Client")
        assertFalse(root.bodyAsText().contains("外嵌"))
        assertFalse(root.bodyAsText().contains("已安装版本"))

        val health = client.get("/api/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertContains(health.bodyAsText(), "\"versions\"")

        val asset = client.get("/client/26.3/assets/test.js")
        assertEquals(HttpStatusCode.OK, asset.status)
        assertContains(asset.bodyAsText(), "console.log")
    }

    @Test
    fun packagedBrandingIsPublicAndPresentInHostPagesOnly() = testApplication {
        val data = makeData()
        application { module(cfg(data, token = "secret")) }

        val assets = listOf(
            Triple(Branding.SVG_PATH, "image/svg+xml", Branding.svg),
            Triple(Branding.PNG_PATH, "image/png", Branding.png),
            Triple(Branding.ICO_PATH, "image/x-icon", Branding.ico),
        )
        for ((path, mime, expected) in assets) {
            val response = client.get(path)
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(mime, response.headers[HttpHeaders.ContentType]?.substringBefore(';'))
            assertEquals("public, max-age=86400", response.headers[HttpHeaders.CacheControl])
            assertEquals("nosniff", response.headers["X-Content-Type-Options"])
            assertContentEquals(expected, response.body<ByteArray>())
        }
        assertContains(Branding.svg.decodeToString(), "viewBox=\"0 0 512 512\"")
        assertContentEquals(byteArrayOf(0, 0, 1, 0, 3, 0), Branding.ico.copyOf(6))

        for (path in listOf("/", "/play?version=26.3&token=secret", "/embed?version=26.3&token=secret")) {
            val response = client.get(path)
            assertEquals(HttpStatusCode.OK, response.status)
            val html = response.bodyAsText()
            assertContains(html, Branding.FAVICON_LINKS)
            assertContains(html, "<img")
            assertContains(html, "src=\"${Branding.SVG_PATH}\"")
        }
        val raw = client.get("/play/raw?version=26.3&token=secret")
        assertEquals(HttpStatusCode.OK, raw.status)
        assertFalse(raw.bodyAsText().contains(Branding.SVG_PATH))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/play?version=26.3").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/embed?version=26.3").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/branding/missing.svg").status)
    }

    @Test
    fun rawClientAllowsSameOriginFramingWhenAncestorsConfigured() = testApplication {
        val data = makeData()
        application { module(cfg(data, frameAncestors = "https://example.com")) }

        val raw = client.get("/play/raw?version=26.3")
        assertEquals(HttpStatusCode.OK, raw.status)
        assertContains(raw.headers["Content-Security-Policy"].orEmpty(), "'self' https://example.com")
    }

    @Test
    fun rejectsPathTraversal() = testApplication {
        val data = makeData()
        application { module(cfg(data)) }

        val resp = client.get("/client/26.3/../../etc/passwd")
        assertEquals(HttpStatusCode.NotFound, resp.status)
    }

    @Test
    fun tokenProtectsClientRoutes() = testApplication {
        val data = makeData()
        application { module(cfg(data, token = "secret")) }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/play?version=26.3").status)
        assertEquals(HttpStatusCode.OK, client.get("/play?version=26.3&token=secret").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/play/raw?version=26.3").status)
        assertEquals(HttpStatusCode.OK, client.get("/play/raw?version=26.3&token=secret").status)
        assertEquals(HttpStatusCode.OK, client.get("/api/versions").status)
    }

    @Test
    fun homepageShowsServerPresetsAndDefault() = testApplication {
        val data = makeData()
        application {
            module(
                cfg(
                    data,
                    serverPresets = listOf("wss://dev.jokerhub.cn:18443", "wss://example.com:443"),
                    defaultServer = "wss://dev.jokerhub.cn:18443",
                ),
            )
        }

        val root = client.get("/")
        assertEquals(HttpStatusCode.OK, root.status)
        val body = root.bodyAsText()
        assertContains(body, "id=\"server-menu\"")
        assertContains(body, "data-value=\"wss://dev.jokerhub.cn:18443\"")
        assertContains(body, "data-value=\"wss://example.com:443\"")
        assertContains(body, "value=\"wss://dev.jokerhub.cn:18443\"")
        assertContains(body, "id=\"server-toggle\"")

        val other = client.get("/?server=wss%3A%2F%2Fother.example%3A443")
        assertContains(other.bodyAsText(), "value=\"wss://other.example:443\"")
    }

    @Test
    fun liveButtonAppearsOnlyWhenEnabled() = testApplication {
        val data = makeData()
        val live = orzmc.webmc.live.LiveRelayConfig(token = "secret")
        application { module(cfg(data, token = "secret").copy(live = live)) }

        val play = client.get("/play?version=26.3&token=secret")
        assertEquals(HttpStatusCode.OK, play.status)
        assertContains(play.bodyAsText(), "id=\"live\"")
        assertContains(play.bodyAsText(), "直播")
        assertContains(play.bodyAsText(), "id=\"live-auth-dialog\"")
        assertContains(play.bodyAsText(), "window.__webmcLive")
        assertContains(play.headers["Permissions-Policy"].orEmpty(), "display-capture")

        val health = client.get("/api/health")
        assertContains(health.bodyAsText(), "\"live\"")
    }

    @Test
    fun liveButtonHiddenWhenNotConfigured() = testApplication {
        val data = makeData()
        application { module(cfg(data)) }

        val play = client.get("/play?version=26.3")
        assertEquals(HttpStatusCode.OK, play.status)
        assertFalse(play.bodyAsText().contains("id=\"live\""))
        assertFalse(play.bodyAsText().contains("__webmcLive"))
    }
}
