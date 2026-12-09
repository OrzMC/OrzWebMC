package orzmc.webmc.live

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 架构边界：直播组件必须可以整体搬走复用，因此**不允许**依赖宿主 webmc 的代码。
 *
 * 这条测试就是「独立可插拔」的守护者：以后谁在 `live/` 里 import 了 `orzmc.webmc.Config` 之类，CI 会直接红。
 */
class BoundaryTest {

    private val forbidden = Regex("""^\s*import\s+orzmc\.webmc\.(?!live\b)""")

    @Test
    fun liveModuleDoesNotImportHostCode() {
        val root = File("src/main/kotlin")
        assertTrue(root.isDirectory, "找不到源码目录：${root.absolutePath}")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().withIndex()
                    .filter { (_, line) -> forbidden.containsMatchIn(line) }
                    .map { (index, line) -> "${file.path}:${index + 1}: ${line.trim()}" }
            }
            .toList()
        assertTrue(offenders.isEmpty(), "live 模块不得依赖宿主代码：\n" + offenders.joinToString("\n"))
    }

    /**
     * 前端样式不得依赖宿主类名：只允许 `.live-*` 与 `body.live-full` / `body.live-streaming`。
     * 这条守护「组件能整体搬走」——否则换个宿主，工具栏自动隐藏就全失效了。
     */
    @Test
    fun frontendCssDoesNotDependOnHostClasses() {
        val css = File("src/main/resources/orzmc/webmc/live/live.css").readText()
        val forbidden = listOf("play-shell", "play-bar", "bar-button")
        val offenders = forbidden.filter { css.contains(it) }
        assertTrue(offenders.isEmpty(), "live.css 不得引用宿主类名：${offenders.joinToString()}")
    }

    /** 前端脚本取宿主元素必须走配置（iframeSelector/shellSelector/barSelector），不得硬编码。 */
    @Test
    fun frontendJsUsesConfiguredSelectors() {
        val js = File("src/main/resources/orzmc/webmc/live/live.js").readText()
        forbiddenSelector.findAll(js).forEach { m ->
            throw AssertionError("live.js 里出现硬编码的宿主选择器：${m.value}（请改用 cfg.xxxSelector）")
        }
    }

    private val forbiddenSelector = Regex("""querySelector\(\s*['"](\.[a-z-]*play-|\.bar-)""")

    @Test
    fun liveModuleOwnsItsFrontendAssets() {
        val assets = listOf("live.js", "live.css", "live-dialog.html", "live-button.html")
        assets.forEach { name ->
            val file = File("src/main/resources/orzmc/webmc/live/$name")
            assertTrue(file.isFile, "缺少前端资源 $name")
            assertTrue(file.length() > 0, "前端资源为空 $name")
        }
    }
}
