package orzmc.webmc.live

import java.io.File
import java.lang.management.ManagementFactory

/**
 * 运行时资源指标（给诊断面板看）。
 *
 * 目的：**不用 SSH 上去敲命令，就能判断「服务是不是在漏资源」**。
 * 这里只采 JDK 层面的通用指标；宿主特有的（日志目录大小、磁盘余量）通过
 * [LiveRelay.metricsExtra] 注入，本模块不依赖宿主。
 *
 * 采集是只读的：线程表、堆、`/proc/self/fd`、进程 CPU 时间（两次采样求差）。
 */
object RuntimeMetrics {

    /**
     * 每个直播会话会起的线程前缀；正常情况应 ≈ 会话数（每会话 worker + watchdog），
     * 会话结束后应回到 0。**长期大于 0 就是泄漏信号**（历史坑：重连失败漏 socket/线程）。
     */
    private val SESSION_THREAD_PREFIXES = listOf("live-", "live-watchdog-", "sink-", "reconnect-")

    @Volatile
    private var lastCpuNanos = -1L

    @Volatile
    private var lastCpuAt = 0L

    fun collect(uptimeMs: Long): Map<String, Any?> {
        val runtime = Runtime.getRuntime()
        val threads = Thread.getAllStackTraces().keys
        return mapOf(
            "uptimeMs" to uptimeMs,
            "heapUsedMb" to (runtime.totalMemory() - runtime.freeMemory()) / MB,
            "heapMaxMb" to runtime.maxMemory() / MB,
            "threads" to threads.size,
            "sessionThreads" to threads.count { t -> SESSION_THREAD_PREFIXES.any { t.name.startsWith(it) } },
            "openFds" to openFds(),
            "cpuCores" to processCpuPercent(),
        )
    }

    /** Linux 下数一下 fd；Windows/macOS 拿不到就 null（面板显示 —）。 */
    private fun openFds(): Int? = runCatching { File("/proc/self/fd").list()?.size }.getOrNull()

    /** 进程 CPU 占用（按 1 核归一，两次采样之间的平均值）；拿不到返回 null。 */
    private fun processCpuPercent(): Int? = runCatching {
        val os = ManagementFactory.getOperatingSystemMXBean()
        // getProcessCpuTime 只在 com.sun.management 上有：反射取，不为一个数字引依赖
        val nanos = os.javaClass.getMethod("getProcessCpuTime").invoke(os) as? Long ?: return null
        val now = System.currentTimeMillis()
        val prevNanos = lastCpuNanos
        val prevAt = lastCpuAt
        lastCpuNanos = nanos
        lastCpuAt = now
        if (prevNanos < 0 || now <= prevAt) return null
        val seconds = (now - prevAt) / 1000.0
        Math.round((nanos - prevNanos) / 1e9 / seconds).toInt()
    }.getOrNull()

    private const val MB = 1024L * 1024L
}
