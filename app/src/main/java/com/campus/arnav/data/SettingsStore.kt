package com.campus.arnav.data

import android.content.Context
import com.campus.arnav.BuildConfig
import com.campus.arnav.core.NetState

/**
 * 一次请求要用的通道参数。
 *
 * 默认走自建服务节点（代理）：地址是节点根地址，[key] 里是低价值代理令牌，真实云端 Key 只在服务端。
 * 只有本机调试构建（`ai.dev_direct=true`）才可能直连云端；两者都在构建期从 local.properties 注入
 * [BuildConfig]，界面不暴露地址、令牌或 Key。
 */
data class Provider(
    val base: String,
    val key: String,
    val model: String,
    /** 备选模型：主模型 404/429/5xx 时按顺序自动切换（内置通道用）。 */
    val models: List<String> = emptyList(),
    /** true 表示走自建服务节点：此时 [key] 是代理令牌，不是云端 Key。 */
    val isProxy: Boolean = false
) {
    /** 依次尝试的模型链：主模型在前，去重去空。 */
    fun modelChain(): List<String> =
        (listOf(model) + models).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 这条通道能不能用：地址 / Key / 模型都齐全。 */
    fun ready(): Boolean = model.isNotBlank() && base.isNotBlank() && key.isNotBlank()
}

/**
 * 用户自填的 OpenAI 兼容接口（设置页「API 接入」）。
 *
 * 默认关闭；开启后问答与看图都走这里，内置服务节点只作后备：自填通道请求失败时
 * 由上层回落离线，不影响课表、教务与本地知识库。Key 只存本机 SharedPreferences，
 * 不写入 APK、日志或备份。
 */
data class CustomApi(
    val enabled: Boolean = false,
    val base: String = "",
    val key: String = "",
    val chatModel: String = "",
    val visionModel: String = ""
) {
    private fun root(): String = base.trim().trimEnd('/')

    /** 自填问答通道；字段不全时返回 null。 */
    fun chat(): Provider? =
        if (enabled && root().isNotEmpty() && key.isNotBlank() && chatModel.isNotBlank())
            Provider(root(), key.trim(), chatModel.trim()) else null

    /** 自填看图通道；没填看图模型时回落到问答模型。 */
    fun vision(): Provider? {
        if (!enabled || root().isEmpty() || key.isBlank()) return null
        val m = visionModel.trim().ifBlank { chatModel.trim() }
        return if (m.isEmpty()) null else Provider(root(), key.trim(), m)
    }
}

/**
 * 通道与提醒 / 学期设置。云端通道在构建期注入，用户侧没有任何 Key / 地址可填：
 * 有网自动走云端模型（默认经自建服务节点，交付包里只有低价值令牌、没有真实 Key），
 * 没网自动降级到本机规则 + 离线知识库，功能照常可用。
 *
 * 本机可能残留旧配置：DeepSeek Key、看图 Key、旧版代理都曾写在同一份 SharedPreferences 里，
 * 其中 `ai_proxy_base` 非空会让请求改道到不存在的代理，表现为「云端一直失败、提取不了文字」。
 * [clearLegacy] 用 `legacy_cleared_v1` 标记只跑一次，并从 [builtin] / [vision] / [deepseek]
 * 惰性触发，保证请求发起前旧配置已经清掉（现在的服务节点走构建期注入，不读这些旧键）。
 */
object SettingsStore {

    private const val PREF = "zhijia_settings"

    /** 旧配置留下的字段：现在只剩清理逻辑会碰，不再有写入方。 */
    private val LEGACY_KEYS = arrayOf(
        "ai_proxy_base", "ai_proxy_token",
        "ds_key", "ds_base", "ds_model",
        "vl_key", "vl_base", "vl_model",
        "chat_vision"
    )

    private const val LEGACY_FLAG = "legacy_cleared_v1"

    /** 服务节点根地址（构建期注入；界面上只展示地址，从不显示令牌）。 */
    fun proxyBase(): String = BuildConfig.AI_PROXY_BASE.trim()

    /** 服务节点是否齐全：地址与令牌都有才走代理，否则回落直连或离线。 */
    fun proxyConfigured(): Boolean =
        proxyBase().isNotEmpty() && BuildConfig.AI_PROXY_TOKEN.trim().isNotEmpty()

    /**
     * 联网搜索用的模型链：
     * - 四个模型在带 `enable_search` 时都能拿到外部信息；
     * - `qwen-max` 实测在 `response_format=json_object` 下只输出一串数字、跑满 token，故意不放进链里。
     */
    private val SEARCH_MODELS = listOf(
        "qwen-plus",              // 质量最好：实时天气/通知都能给出具体数值与来源标注
        "qwen-flash",             // 最快（1.7–2.9 s），回答略简
        "deepseek-v4.1-flash",    // 细节最全；reasoning 吃 token，兜底用
        "deepseek-v4-flash-0731"  // 可用但最慢（3–5.6 s）
    )

    /**
     * 一次性清掉旧版残留的 Key / 接口地址 / 代理配置（不碰学期、提醒、教务登录等其他设置）。
     *
     * 只在首次调用时真正删除；`apply()` 会同步更新内存中的 map，所以紧跟其后的读取
     * 已经读不到旧值，不存在「清完又被读出来」的窗口。
     */
    fun clearLegacy(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (sp.getBoolean(LEGACY_FLAG, false)) return
        val e = sp.edit()
        for (k in LEGACY_KEYS) e.remove(k)
        e.putBoolean(LEGACY_FLAG, true).apply()
    }

    /**
     * 旧通道探针：只给离线自检的「旧通道已废弃」检查用（`debug/SelfCheck.kt`），
     * 不参与真实请求。新代码请用 [builtin] / [chatProvider] / [vision]。
     */
    /** 旧直连通道，仅供自检确认它不会被误用，业务代码不要调用。 */
    @Deprecated("内置通道已取代，仅自检使用")
    fun deepseek(ctx: Context): Provider {
        clearLegacy(ctx)
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return Provider(
            sp.getString("ds_base", "https://api.deepseek.com") ?: "https://api.deepseek.com",
            sp.getString("ds_key", "") ?: "",
            sp.getString("ds_model", "deepseek-chat") ?: "deepseek-chat"
        )
    }

    private const val K_CUSTOM_ON = "custom_api_on"
    private const val K_CUSTOM_BASE = "custom_api_base"
    private const val K_CUSTOM_KEY = "custom_api_key"
    private const val K_CUSTOM_CHAT = "custom_api_chat_model"
    private const val K_CUSTOM_VISION = "custom_api_vision_model"

    /** 读设置页填的自定义接口（未开启时各字段仍保留，方便下次打开）。 */
    fun customApi(ctx: Context): CustomApi {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return CustomApi(
            sp.getBoolean(K_CUSTOM_ON, false),
            sp.getString(K_CUSTOM_BASE, "") ?: "",
            sp.getString(K_CUSTOM_KEY, "") ?: "",
            sp.getString(K_CUSTOM_CHAT, "") ?: "",
            sp.getString(K_CUSTOM_VISION, "") ?: ""
        )
    }

    fun saveCustomApi(ctx: Context, api: CustomApi) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(K_CUSTOM_ON, api.enabled)
            .putString(K_CUSTOM_BASE, api.base.trim())
            .putString(K_CUSTOM_KEY, api.key.trim())
            .putString(K_CUSTOM_CHAT, api.chatModel.trim())
            .putString(K_CUSTOM_VISION, api.visionModel.trim())
            .apply()
    }

    /** 只关开关，保留已填内容。 */
    fun setCustomApiEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(K_CUSTOM_ON, on).apply()
    }

    fun clearCustomApi(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .remove(K_CUSTOM_BASE).remove(K_CUSTOM_KEY)
            .remove(K_CUSTOM_CHAT).remove(K_CUSTOM_VISION)
            .putBoolean(K_CUSTOM_ON, false).apply()
    }

    /** 自填通道是否可用（开关开 + 地址/Key/问答模型齐全）。 */
    fun customReady(ctx: Context): Boolean = customApi(ctx).chat() != null

    /** 看图用的通道：与聊天同一条通道（默认经服务节点），但只挂「能看图」的模型。
     * 文本模型收到图片会直接 400，所以不能走 [modelChain] 那条混排链。
     */
    fun vision(ctx: Context): Provider {
        clearLegacy(ctx)
        customApi(ctx).vision()?.let { return it }
        val models = BuildConfig.DASHSCOPE_VISION_MODELS.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return if (proxyConfigured()) {
            Provider(
                proxyBase(), BuildConfig.AI_PROXY_TOKEN.trim(),
                BuildConfig.DASHSCOPE_VISION_MODEL, models, isProxy = true
            )
        } else {
            Provider(BuildConfig.DASHSCOPE_BASE, BuildConfig.DASHSCOPE_KEY, BuildConfig.DASHSCOPE_VISION_MODEL, models)
        }
    }

    /**
     * 云端通道：默认走自建服务节点（代理），只有本机调试构建才直连阿里云百炼。
     * 优先级：① 节点地址 + 令牌齐全 → 代理；② 否则 `DASHSCOPE_KEY` 非空（dev_direct 构建）→ 直连；
     * ③ 都没有 → 返回的 Provider 不 ready，上层自动回落离线知识库。
     */
    fun builtin(ctx: Context): Provider {
        clearLegacy(ctx)
        customApi(ctx).chat()?.let { return it }
        val models = BuildConfig.DASHSCOPE_MODELS.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return if (proxyConfigured()) {
            Provider(proxyBase(), BuildConfig.AI_PROXY_TOKEN.trim(), BuildConfig.DASHSCOPE_MODEL, models, isProxy = true)
        } else {
            Provider(BuildConfig.DASHSCOPE_BASE, BuildConfig.DASHSCOPE_KEY, BuildConfig.DASHSCOPE_MODEL, models)
        }
    }

    /** 设置页显示的通道名：代理模式如实写「经服务节点」，没 Key 也没节点时写离线。 */
    fun aiApiName(ctx: Context): String = when {
        customApi(ctx).chat() != null -> "自填 API · " + customApi(ctx).chat()!!.model
        proxyConfigured() -> "云端模型 · 经服务节点"
        BuildConfig.DASHSCOPE_KEY.isBlank() -> "离线知识库（云端通道未内置）"
        else -> "阿里云百炼 · " + BuildConfig.DASHSCOPE_MODELS.split(",").size + " 个模型自动切换"
    }

    /** 是否可用云端（服务节点或直连 Key 任一齐全，不看当前网络）。 */
    fun aiApiReady(ctx: Context): Boolean = builtin(ctx).ready()

    /** 聊天用的模型：内置云端通道。 */
    fun chatProvider(ctx: Context): Provider = builtin(ctx)

    /**
     * 联网问答用的通道：`enable_search` 只对部分模型放量，且 json_object 输出在个别模型上不可靠，
     * 所以单独挂一条实测过的模型链；地址 / Key 仍沿用内置通道（[builtin]）。
     */
    fun searchProvider(ctx: Context): Provider {
        clearLegacy(ctx)
        customApi(ctx).chat()?.let { return it }
        return searchProvider()
    }

    /** [searchProvider] 的无 Context 版本：模型链是构建期常量，net 层（[com.campus.arnav.net.LlmClient]）用这个。 */
    fun searchProvider(): Provider {
        val models = SEARCH_MODELS
        return if (proxyConfigured()) {
            Provider(proxyBase(), BuildConfig.AI_PROXY_TOKEN.trim(), models.first(), models.drop(1), isProxy = true)
        } else {
            Provider(BuildConfig.DASHSCOPE_BASE, BuildConfig.DASHSCOPE_KEY, models.first(), models.drop(1))
        }
    }

    /** 联网搜索的模型顺序（只读，供自检 / 报告引用）。 */
    fun searchModels(): List<String> = SEARCH_MODELS

    /** 课前 / 活动前提醒是否开启（默认开）。 */
    fun remindEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean("remind_on", true)

    fun setRemindEnabled(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean("remind_on", v).apply()
    }

    /** 提前多少分钟提醒（默认 10 分钟，1—120 之间）。 */
    fun remindBefore(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt("remind_before", 10).coerceIn(1, 120)

    fun setRemindBefore(ctx: Context, minutes: Int) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putInt("remind_before", minutes.coerceIn(1, 120)).apply()
    }

    /** 抽取活动能否联网（有网且内置通道齐全）；否则走 [com.campus.arnav.agent.OfflineExtractor]。 */
    fun extractOnline(ctx: Context): Boolean = NetState.online(ctx) && builtin(ctx).ready()

    /** 对话能否联网（有网且内置通道齐全）；否则走离线知识库。 */
    fun chatOnline(ctx: Context): Boolean = NetState.online(ctx) && builtin(ctx).ready()

    // ---- 学期 ----

    fun saveSemester(ctx: Context, startDate: String, totalWeeks: Int, name: String) {
        // 只写合法值，避免下次启动 applySemester 静默忽略却与界面不一致。
        val start = ScheduleLogic.parseDate(startDate.trim())
            ?: ScheduleLogic.parseDate(ScheduleLogic.DEFAULT_SEMESTER_START)!!
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("sem_start", ScheduleLogic.formatDate(start))
            .putInt("sem_weeks", totalWeeks.coerceIn(1, 30))
            .putString("sem_name", name.trim().ifBlank { ScheduleLogic.DEFAULT_SEMESTER_NAME })
            .apply()
    }

    fun semesterStart(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return sp.getString("sem_start", ScheduleLogic.DEFAULT_SEMESTER_START)
            ?: ScheduleLogic.DEFAULT_SEMESTER_START
    }

    fun semesterWeeks(ctx: Context): Int {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return sp.getInt("sem_weeks", ScheduleLogic.DEFAULT_TOTAL_WEEKS)
            .coerceIn(1, 30)
    }

    fun semesterName(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return sp.getString("sem_name", ScheduleLogic.DEFAULT_SEMESTER_NAME)
            ?: ScheduleLogic.DEFAULT_SEMESTER_NAME
    }

    /** 启动/保存后把 SharedPreferences 里的学期配置灌进 ScheduleLogic。 */
    fun applySemester(ctx: Context) {
        ScheduleLogic.configure(semesterStart(ctx), semesterWeeks(ctx), semesterName(ctx))
    }
}
