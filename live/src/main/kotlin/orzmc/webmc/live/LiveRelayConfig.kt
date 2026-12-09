package orzmc.webmc.live

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 直播组件的纯配置对象：**不读环境变量、不依赖 webmc**。
 *
 * 宿主项目（webmc 或其它项目）自己把 env/配置文件映射到这里，再交给 [LiveRelay]。
 * [token] 为空即视为关闭直播能力：不注册路由、不渲染入口、不占用任何资源。
 */
data class LiveRelayConfig(
    /** 推流控制令牌；为空 = 功能关闭。 */
    val token: String? = null,
    /** 允许推流的目标主机（白名单，防 SSRF）。 */
    val allowedHosts: Set<String> = DEFAULT_ALLOWED_HOSTS,
    /** 只暴露指定平台 id；空集合 = 全部内置平台。 */
    val providers: Set<String> = emptySet(),
    /** 弹窗默认选中的平台 id（默认 YouTube；平台被裁剪掉时自动取第一个）。 */
    val defaultProvider: String = "youtube",
    /** 同时进行的推流会话上限。 */
    val maxSessions: Int = 2,
    /** 单个会话最多推到几个平台（服务端扇出）。 */
    val maxTargetsPerSession: Int = 2,
    /** 单个来源 IP 的推流会话上限。 */
    val maxSessionsPerIp: Int = 1,
    /** 全局分辨率/帧率/码率上限（与平台自身上限取小）。 */
    val maxHeight: Int = 1080,
    val maxFps: Int = 60,
    val maxBitrateKbps: Int = 9000,
    /**
     * 单个会话待发队列上限（字节）。超限不再终止会话，而是丢掉积压、等到下一个关键帧重新对齐
     * （见 LiveSession.requestResync）。8 MB ≈ 6.8 Mbps 下 9 秒的抖动容忍。
     */
    val queueBytes: Int = 8 * 1024 * 1024,
    /**
     * 是否把浏览器给的**突发摊平**再发给平台（token bucket）。
     *
     * 为什么需要：编码器的关键帧是平均帧的 20 倍（实测 1080p 341 KB vs 14.7 KB），
     * 浏览器是「攒一批再发」，于是平台每 4 秒就被灌一次 341 KB 的突发 ——
     * YouTube 的接收端缓冲厚能吃掉，X 的缓冲薄，表现为周期性卡顿。
     * 打开后按「最近实际发送速率 × 1.25」匀速吐出，突发被摊到 ~0.5 秒内。
     */
    val pace: Boolean = true,
    /** 创建会话后必须在此时长内建立推流连接。 */
    val nonceTtl: Duration = 60.seconds,
    /** 无数据超时：超过该时长没有收到任何媒体分片就结束会话。 */
    val idleTimeout: Duration = 30.seconds,
    /** 连接平台 RTMP(S) 的超时。 */
    val connectTimeout: Duration = 8.seconds,
    /** 宿主页面里游戏 iframe 的选择器（canvas 直采模式用）。 */
    val iframeSelector: String = "#game",
    /** 宿主播放壳容器的选择器（判断是否全屏、切 .full 用）。 */
    val shellSelector: String = "#shell",
    /** 宿主工具栏（刷新/全屏/直播按钮那一行）的选择器；找不到就不做自动隐藏。 */
    val barSelector: String = ".play-bar",
) {
    val enabled: Boolean get() = !token.isNullOrBlank()

    companion object {
        /** 内置平台的推流入口主机（B 站 / YouTube）。 */
        val DEFAULT_ALLOWED_HOSTS: Set<String> = setOf(
            "live-push.bilivideo.com",
            "live-push-hw.bilivideo.com",
            "*.bilivideo.com",
            "a.rtmp.youtube.com",
            "a.rtmps.youtube.com",
            // X（Twitter）直播：现行入口是 rtmps://b.live.x.com/x（地区变体 a/b.…），
            // 下面两条是老入口（twimg / pscp.tv），留着兼容旧账号与旧文档
            "*.live.x.com",
            "live.x.com",
            "*.twimg.com",
            "live-api-s.twimg.com",
            "*.pscp.tv",
        )
    }
}
