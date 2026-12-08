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
