package orzmc.webmc.live.provider

/**
 * 推流平台描述（SPI）。新增平台 = 实现该接口并注册到 [ProviderCatalog]，不需要改协议层与前端。
 *
 * `id` 会出现在接口与前端表单里；[ingestUrl] 负责把用户提供的「串流密钥 / 完整地址」拼成推流 URL。
 */
interface StreamProvider {
    val id: String
    val name: String

    /** 前端表单里密钥输入框的标题。 */
    val keyLabel: String

    /** 前端表单里密钥输入框的占位/提示。 */
    val keyHint: String

    /** 平台开播设置页面（帮助用户找到密钥）。 */
    val helpUrl: String

    /** 平台自身约束；与服务端全局上限取小值后下发前端。 */
    val maxHeight: Int
    val maxFps: Int
    val maxBitrateKbps: Int

    /** 展示给用户的一句话说明（画质建议、注意事项）。 */
    val note: String

    /** 由用户输入拼出最终 RTMP(S) 地址；结果为待校验字符串。 */
    fun ingestUrl(key: String): String
}

/** 模板驱动的内置平台：`{key}` 占位符由用户输入替换。 */
data class TemplatedProvider(
    override val id: String,
    override val name: String,
    val urlTemplate: String,
    override val keyLabel: String,
    override val keyHint: String,
    override val helpUrl: String,
    override val maxHeight: Int,
    override val maxFps: Int,
    override val maxBitrateKbps: Int,
    override val note: String,
) : StreamProvider {
    override fun ingestUrl(key: String): String = urlTemplate.replace(KEY, key.trim())

    private companion object {
        const val KEY = "{key}"
    }
}

/** 用户直接粘贴完整推流地址的平台（需要主机白名单才能启用）。 */
class CustomProvider(
    override val maxHeight: Int,
    override val maxFps: Int,
    override val maxBitrateKbps: Int,
) : StreamProvider {
    override val id = "custom"
    override val name = "自定义 RTMP(S)"
    override val keyLabel = "完整推流地址"
    override val keyHint = "rtmp://host/app/streamKey 或 rtmps://..."
    override val helpUrl = ""
    override val note = "仅允许服务端配置过的主机；地址里含密钥，不会被保存或回显。"
    override fun ingestUrl(key: String): String = key.trim()
}
