package orzmc.webmc

import org.slf4j.LoggerFactory
import java.io.File

/**
 * 日志落盘策略的「可观测性」：启动时把生效的目录/轮换参数/剩余磁盘打出来。
 *
 * 轮换本身由 `src/main/resources/logback.xml` 的 SizeAndTimeBasedRollingPolicy 完成
 * （按天 + 单文件超限切割 + 保留天数 + 总量硬上限），这里的默认值必须和它保持一致。
 */
object LiveLogging {

    /** 这里的默认值必须与 logback.xml 里各环境变量的 fallback 一致。 */
    fun describe(env: (String) -> String? = System::getenv): String {
        val dir = env("WEBMC_LOG_DIR")?.takeIf { it.isNotBlank() } ?: "logs"
        val maxFile = env("WEBMC_LOG_MAX_FILE")?.takeIf { it.isNotBlank() } ?: "10MB"
        val maxDays = env("WEBMC_LOG_MAX_DAYS")?.takeIf { it.isNotBlank() } ?: "14"
        val total = env("WEBMC_LOG_TOTAL")?.takeIf { it.isNotBlank() } ?: "100MB"
        return "logs: dir=" + dir + " rotate=" + maxFile + "/day keep=" + maxDays + "d cap=" + total
    }

    /** 启动时打一条，顺手带上磁盘余量（7×24 时磁盘写满是最隐蔽的故障）。 */
    fun logStartup() {
        val line = describe()
        val logger = LoggerFactory.getLogger("webmc.logging")
        val dir = File(System.getenv("WEBMC_LOG_DIR")?.takeIf { it.isNotBlank() } ?: "logs")
        val free = runCatching { dir.absoluteFile.usableSpace }.getOrNull()
        if (free == null) {
            logger.info("{} (dir 尚未创建)", line)
        } else {
            logger.info("{} free={}MB", line, free / (1024 * 1024))
        }
    }
}
