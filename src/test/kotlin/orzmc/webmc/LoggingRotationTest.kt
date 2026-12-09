package orzmc.webmc

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertTrue

/**
 * 守护「日志会轮换」这件事。
 *
 * 7×24 长跑最隐蔽的故障是**磁盘被日志写满**（写满之后 Ktor/编码器报的错毫无线索）。
 * 所以这里直接对 logback 配置做断言：轮换策略、单文件上限、保留天数、总量硬上限缺一不可。
 */
class LoggingRotationTest {

    private fun logbackXml(): String {
        val stream = requireNotNull(javaClass.getResourceAsStream("/logback.xml")) { "缺少 logback.xml" }
        return stream.bufferedReader().use { it.readText() }
    }

    @Test
    fun logbackRotatesAndCapsTotalSize() {
        val xml = logbackXml()
        assertContains(xml, "SizeAndTimeBasedRollingPolicy", message = "必须用「按天 + 按大小」的轮换策略")
        assertContains(xml, "maxFileSize", message = "单个日志文件必须有上限，否则一天就能长到几个 GB")
        assertContains(xml, "maxHistory", message = "必须有保留天数，否则历史文件无限堆积")
        assertContains(xml, "totalSizeCap", message = "必须有总量硬上限 —— 这是防磁盘写满的最后一道闸")
        assertContains(xml, "${'$'}{LOG_DIR}/webmc.%d", message = "历史文件名要带日期，否则不会滚动")
    }

    @Test
    fun rotationDefaultsAreBounded() {
        val xml = logbackXml()
        // 默认值必须是有限值，不能出现「不限制」
        listOf("WEBMC_LOG_MAX_FILE", "WEBMC_LOG_MAX_DAYS", "WEBMC_LOG_TOTAL").forEach { name ->
            val match = Regex("""$name:-(?<v>[^}"]+)""").find(xml)
            assertTrue(match != null, "$name 必须有有界默认值")
            val value = match!!.groupValues[1]
            assertTrue(value.isNotBlank(), "$name 的默认值不能为空")
            assertTrue(!value.equals("0MB", ignoreCase = true) && value != "0", "$name 的默认值不能是 0/无限")
        }
        assertTrue(xml.contains("${'$'}{WEBMC_LOG_TOTAL:-"), "总量上限要可用环境变量覆盖（运维按机器调整）")
    }

    @Test
    fun startupLogsEffectivePolicy() {
        // 启动时打印生效配置，运维确认「确实有上限」而不用去翻 xml
        val line = LiveLogging.describe { null }
        assertContains(line, "cap=")
        assertContains(line, "keep=")
    }
}
