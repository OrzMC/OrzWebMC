package orzmc.webmc.live.provider

import orzmc.webmc.live.LiveRelayConfig

/**
 * 平台目录：内置 B 站 / YouTube / X（Twitter）/ 自定义 RTMP，可按配置裁剪。
 *
 * 复用方也可以直接用 [ProviderCatalog] 构造自己的目录（传入自定义 [StreamProvider] 实现），
 * 不需要修改本模块源码。
 */
class ProviderCatalog(private val providers: List<StreamProvider>) {

    fun all(): List<StreamProvider> = providers

    fun byId(id: String): StreamProvider? = providers.firstOrNull { it.id == id }

    /** 只保留配置里点名的平台；空集合表示全保留；未知 id 忽略。 */
    fun select(enabled: Set<String>): ProviderCatalog =
        if (enabled.isEmpty()) this else ProviderCatalog(providers.filter { it.id in enabled })

    companion object {
        fun default(cfg: LiveRelayConfig = LiveRelayConfig()): ProviderCatalog =
            ProviderCatalog(builtin(cfg.maxHeight, cfg.maxFps, cfg.maxBitrateKbps)).select(cfg.providers)

        /** 内置平台定义；新增平台优先在这里加一条（再补一条文档即可）。 */
        fun builtin(maxHeight: Int, maxFps: Int, maxBitrateKbps: Int): List<StreamProvider> {
            val h = maxHeight
            val f = maxFps
            val b = maxBitrateKbps
            return listOf(
                TemplatedProvider(
                    id = "bilibili",
                    name = "哔哩哔哩直播",
                    // B 站给的「串流密钥」本身就是 ?streamname=...&key=... 形式，原样拼在应用名后。
                    urlTemplate = "rtmp://live-push.bilivideo.com/live-bvc/{key}",
                    keyLabel = "串流密钥",
                    keyHint = "以 ?streamname= 开头（直播中心 → 开播设置 → 串流密钥）",
                    helpUrl = "https://link.bilibili.com/p/center/index#/my-room/start-live",
                    maxHeight = minOf(h, 1080),
                    maxFps = minOf(f, 30),
                    maxBitrateKbps = minOf(b, 8000),
                    note = "建议 1080p30 / 4500 kbps 以内；B 站只接受 RTMP（不支持 RTMPS）。",
                ),
                TemplatedProvider(
                    id = "youtube",
                    name = "YouTube 直播",
                    urlTemplate = "rtmps://a.rtmps.youtube.com/live2/{key}",
                    keyLabel = "串流密钥",
                    keyHint = "Studio → 创建 → 开始直播 → 复制「串流密钥」",
                    helpUrl = "https://studio.youtube.com/",
                    maxHeight = minOf(h, 1080),
                    maxFps = minOf(f, 60),
                    maxBitrateKbps = minOf(b, 8000),
                    note = "新版 YouTube Studio：右上「创建」→「开始直播」，在右侧面板复制「串流密钥」" +
                        "（旧版「直播 → 直播设置」入口已下线）。推流网址不用填，服务端自动用 " +
                        "rtmps://a.rtmps.youtube.com:443/live2/<key>。",
                ),
                XProvider(
                    maxHeight = minOf(h, 1080),
                    maxFps = minOf(f, 60),
                    maxBitrateKbps = minOf(b, 9000),
                ),
                CustomProvider(
                    maxHeight = h,
                    maxFps = f,
                    maxBitrateKbps = b,
                ),
            )
        }
    }
}
