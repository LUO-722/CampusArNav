package com.campus.arnav.net

import com.campus.arnav.BuildConfig
import com.campus.arnav.data.ChatMsg
import com.campus.arnav.data.Provider
import com.campus.arnav.data.SettingsStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * OpenAI 兼容的 Chat Completions 客户端。默认经自建服务节点（代理）转发，也可直连（仅本机调试构建）。
 * 只用 HttpURLConnection，不引入第三方网络库。
 *
 * 通道参数来自 [Provider]（由 `SettingsStore` 在构建期注入）：服务节点模式下只带低价值代理令牌，
 * APK 内不含云端 Key；节点不可达时上层回落本机知识库，所以这里的文案只描述现象、不导出地址与凭据。
 */
object LlmClient {

    private const val NO_CHANNEL =
        "云端通道暂时不可用：请检查网络后再试；离线知识库仍可回答知识性问题。"

    private const val VISION_NO_CHANNEL =
        "当前不可用：没有网络，或云端识图通道暂时不通；" +
            "只看图片文字的话，选图后本机 OCR 也能用（离线、不需要网络）。"

    /** 429 没带（或带了看不懂的）Retry-After 时的默认等待。 */
    private const val DEFAULT_RETRY_AFTER_MS = 2_000L

    /** 429 的等待上限：等太久不如让上层回落离线。 */
    private const val MAX_RETRY_AFTER_MS = 5_000L

    /** 服务节点根地址（构建期注入）；为空表示没有配置服务节点。 */
    private val proxyBase: String get() = BuildConfig.AI_PROXY_BASE.trim()

    /** 是否经服务节点：Provider 已标记为代理，或地址本身就是节点根地址。 */
    private fun viaProxy(provider: Provider): Boolean =
        provider.isProxy || (proxyBase.isNotEmpty() && provider.base.trim().startsWith(proxyBase))

    /** 请求根地址：优先用 Provider 自带的 base；标记了代理但 base 为空时退回节点地址。 */
    private fun endpoint(provider: Provider): String {
        val base = endpointBase(provider.base)
        if (base.isNotEmpty()) return base
        return if (viaProxy(provider)) endpointBase(proxyBase) else base
    }

    /**
     * 请求头里的 Bearer：直连时是云端 Key，服务节点模式下是节点令牌（[Provider.key]）。
     * 节点模式下即使 key 字段被误填成 `sk-` 开头的云端 Key，也绝不发出去。
     */
    private fun authToken(provider: Provider): String {
        val token = provider.key.trim()
        if (token.isEmpty()) return ""
        if (viaProxy(provider) && token.startsWith("sk-")) return ""
        return token
    }

    /** 上屏前擦掉 `sk-` 开头的凭据，避免错误信息把 Key 带出去。 */
    private fun redact(text: String): String = text.replace(Regex("sk-[A-Za-z0-9._-]+"), "sk-***")

    /**
     * 从 429 响应里取等待时间：`Retry-After` 只认秒数（HTTP-date 极少见，当没写处理），
     * 缺省 [DEFAULT_RETRY_AFTER_MS]，最后夹到 0..[MAX_RETRY_AFTER_MS]。
     */
    private fun retryAfterMs(conn: HttpURLConnection): Long {
        val raw = try { conn.getHeaderField("Retry-After") } catch (e: Exception) { null }
        val seconds = raw?.trim()?.toLongOrNull()
        val ms = if (seconds != null && seconds >= 0L) seconds * 1000L else DEFAULT_RETRY_AFTER_MS
        return ms.coerceIn(0L, MAX_RETRY_AFTER_MS)
    }

    /** 换模型前的短等待；被中断时转成 [LlmException] 往上抛，别把 InterruptedException 漏给 UI 线程。 */
    private fun backoff(ms: Long) {
        if (ms <= 0L) return
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LlmException("已取消等待云端重试。")
        }
    }

    open class LlmException(message: String) : Exception(message)

    /** 换个模型就能成功的错误：模型不存在、限流、服务端 5xx。 */
    class RetryableLlmException(message: String) : LlmException(message)

    /**
     * 服务端 429（限流）：换模型前先按 `Retry-After` 歇一下，别立刻把下一个模型也撞满。
     * [retryAfterMs] 已归一化到 0..5000，缺省 2000。
     */
    class BusyLlmException(message: String, val retryAfterMs: Long = 0) : LlmException(message)

    fun chat(
        provider: Provider,
        messages: List<ChatMsg>,
        jsonMode: Boolean = false,
        search: Boolean = false
    ): String {
        if (!provider.ready()) throw LlmException(NO_CHANNEL)
        val build: (String, Boolean) -> String = { model, web ->
            JSONObject().apply {
                put("model", model)
                put("temperature", 0.3)
                put("stream", false)
                val arr = JSONArray()
                for (m in messages) {
                    arr.put(JSONObject().put("role", m.role).put("content", m.content))
                }
                put("messages", arr)
                if (jsonMode) put("response_format", JSONObject().put("type", "json_object"))
                if (web) {
                    // 百炼服务端联网搜索：不用另外的搜索 Key，结果由模型自己引用
                    put("enable_search", true)
                    put("search_options", JSONObject().apply {
                        put("forced_search", true)
                        put("search_strategy", "standard")
                    })
                }
            }.toString()
        }
        // 联网搜索只有部分模型放量：search=true 时换成实测过的搜索模型链，
        // 调用方传进来的 provider 只当 base/key 外壳（见 SettingsStore.searchProvider）。
        val chain = if (search) searchChainProvider(provider) else provider
        return try {
            parseContent(post(chain) { model -> build(model, search) })
        } catch (e: LlmException) {
            // 某个模型不支持联网搜索时，退化成不搜索再问一次，别让用户看到报错；
            // 429 已经等过一轮，不要再立刻打一次不搜索的链。
            if (!search || e is RetryableLlmException || e is BusyLlmException) throw e
            parseContent(post(provider) { model -> build(model, false) })
        }
    }


    /**
     * 流式对话：边收边回调，界面可以像打字一样逐字出现。
     * 返回累计正文（jsonMode=true 时就是模型吐出的 JSON 原文）。
     */
    fun chatStream(
        provider: Provider,
        messages: List<ChatMsg>,
        jsonMode: Boolean = false,
        search: Boolean = false,
        onDelta: (String) -> Unit
    ): String {
        if (!provider.ready()) throw LlmException(NO_CHANNEL)
        val build: (String, Boolean) -> String = { model, web ->
            JSONObject().apply {
                put("model", model)
                put("temperature", 0.3)
                put("stream", true)
                val arr = JSONArray()
                for (m in messages) {
                    arr.put(JSONObject().put("role", m.role).put("content", m.content))
                }
                put("messages", arr)
                if (jsonMode) put("response_format", JSONObject().put("type", "json_object"))
                if (web) {
                    put("enable_search", true)
                    put("search_options", JSONObject().apply {
                        put("forced_search", true)
                        put("search_strategy", "standard")
                    })
                }
            }.toString()
        }
        val chain = if (search) searchChainProvider(provider) else provider
        val models = chain.modelChain().ifEmpty { listOf(chain.model) }
        var last: LlmException? = null
        val deadline = System.currentTimeMillis() + if (search) 60_000L else 30_000L
        for ((i, m) in models.withIndex()) {
            if (System.currentTimeMillis() > deadline) break
            try {
                return postStreamOnce(chain, build(m, search), search, onDelta)
            } catch (e: BusyLlmException) {
                last = e
                // 最后一个模型被限流就没得换了：抛给上层回落离线知识库
                if (i == models.lastIndex) throw e
                backoff(minOf(e.retryAfterMs, 2_000L))
            } catch (e: RetryableLlmException) {
                last = e
            }
        }
        throw last ?: LlmException(NO_CHANNEL)
    }

    private fun postStreamOnce(provider: Provider, body: String, search: Boolean, onDelta: (String) -> Unit): String {
        val base = endpoint(provider)
        if (!base.startsWith("http://", true) && !base.startsWith("https://", true)) {
            throw LlmException("云端地址异常，请检查网络后重试。")
        }
        val conn = try {
            URL("$base/chat/completions").openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw LlmException("云端地址异常，请稍后重试。")
        }
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 6_000
            conn.readTimeout = if (search) 90_000 else 45_000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val token = authToken(provider)
            if (token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "text/event-stream")
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.let {
                    BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { r -> r.readText() }
                } ?: ""
                val msg = friendlyError(code, err)
                if (code == 429) throw BusyLlmException(msg, retryAfterMs(conn))
                if (code == 404 || code >= 500) throw RetryableLlmException(msg)
                throw LlmException(msg)
            }
            val acc = StringBuilder()
            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.substring(5).trim()
                    if (data.isEmpty()) continue
                    if (data == "[DONE]") break
                    val obj = try { JSONObject(data) } catch (e: Exception) { continue }
                    val arr = obj.optJSONArray("choices") ?: continue
                    val ch = arr.optJSONObject(0) ?: continue
                    val piece = ch.optJSONObject("delta")?.optString("content").orEmpty()
                    if (piece.isEmpty()) continue
                    acc.append(piece)
                    onDelta(acc.toString())
                }
            }
            if (acc.isEmpty()) throw RetryableLlmException("模型返回了空内容")
            return acc.toString()
        } catch (e: java.net.SocketTimeoutException) {
            throw RetryableLlmException("等待云端回复超时，请检查网络后重试。")
        } catch (e: java.io.IOException) {
            throw RetryableLlmException("连不上云端（网络不可用），已切换离线知识库。")
        } finally {
            try { conn.disconnect() } catch (e: Exception) { }
        }
    }

    /**
     * 联网搜索要单独的模型链（见 [SettingsStore.searchProvider]）：调用方传进来的 [Provider]
     * 只保留 base/key，模型换成实测支持 `enable_search`、且在 json_object 下能正常出正文的那几个。
     */
    private fun searchChainProvider(provider: Provider): Provider {
        // 自填接口的模型名是用户自己填的，不能换成内置搜索链，否则必然 404。
        val builtinBase = com.campus.arnav.BuildConfig.DASHSCOPE_BASE.trim().trimEnd('/')
        if (!provider.isProxy && provider.base.trim().trimEnd('/') != builtinBase) return provider
        val searchOnly = SettingsStore.searchProvider()
        if (!searchOnly.ready() || searchOnly.modelChain() == provider.modelChain()) return provider
        return Provider(provider.base, provider.key, searchOnly.model, searchOnly.models, provider.isProxy)
    }

    /** 图片理解：传入 base64（不含 data: 前缀）与 mime。 */
    fun vision(provider: Provider, prompt: String, imageBase64: String, mime: String = "image/jpeg"): String {
        if (!provider.ready()) throw LlmException(VISION_NO_CHANNEL)
        val content = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", prompt))
            put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:$mime;base64,$imageBase64")
                )
            )
        }
        val text = post(provider) { model ->
            JSONObject().apply {
                put("model", model)
                put("temperature", 0.1)
                put("stream", false)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "user").put("content", content))
                })
                // 看图抽取要的是结构化结果；qwen3-vl 支持 json_object
                put("response_format", JSONObject().put("type", "json_object"))
            }.toString()
        }
        return parseContent(text)
    }

    /**
     * 带图片的多轮对话：system 提示 + 最近历史 + 本轮文字与图片。
     * 用于聊天页的“图片提问”，返回仍是 JSON（Agent 约定）。
     */
    fun visionChat(
        provider: Provider,
        system: String,
        history: List<ChatMsg>,
        userText: String,
        imageBase64: String,
        mime: String = "image/jpeg"
    ): String {
        if (!provider.ready()) throw LlmException(VISION_NO_CHANNEL)
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content", system))
        val recent = history.takeLast(8).filter { it.role != "system" }
        var appended = false
        for (m in recent) {
            if (m.role == "user" && m.content == userText && !appended) {
                // 本轮用户文字与图片合并为一条多模态消息
                arr.put(JSONObject().put("role", "user").put("content", multimodal(userText, imageBase64, mime)))
                appended = true
            } else {
                arr.put(JSONObject().put("role", m.role).put("content", m.content))
            }
        }
        if (!appended) {
            arr.put(JSONObject().put("role", "user").put("content", multimodal(userText, imageBase64, mime)))
        }
        return parseContent(post(provider) { model ->
            JSONObject().apply {
                put("model", model)
                put("temperature", 0.3)
                put("stream", false)
                put("messages", arr)
                put("response_format", JSONObject().put("type", "json_object"))
            }.toString()
        })
    }

    private fun multimodal(text: String, imageBase64: String, mime: String): JSONArray = JSONArray().apply {
        put(JSONObject().put("type", "text").put("text", text))
        put(
            JSONObject().put("type", "image_url").put(
                "image_url",
                JSONObject().put("url", "data:$mime;base64,$imageBase64")
            )
        )
    }

    /**
     * 按模型链依次尝试：主模型不存在 / 限流 / 服务端错误时自动换下一个，
     * 全部失败才把最后一个错误抛出去。这样账号里换了模型、某个模型临时限流都能自愈。
     */
    private fun post(provider: Provider, buildBody: (String) -> String): String {
        val chain = provider.modelChain().ifEmpty { listOf(provider.model) }
        var last: LlmException? = null
        val deadline = System.currentTimeMillis() + 45_000L
        for ((i, m) in chain.withIndex()) {
            if (System.currentTimeMillis() > deadline) break
            try {
                val text = postOnce(provider, buildBody(m))
                // 推理型模型偶尔把 token 全用在 reasoning 上，content 为空的“成功”也要换下一个
                if (parseContent(text).isBlank()) {
                    last = RetryableLlmException("模型 ${m} 返回了空内容")
                    continue
                }
                return text
            } catch (e: BusyLlmException) {
                last = e
                // 最后一个模型被限流就没得换了：抛给上层回落离线知识库
                if (i == chain.lastIndex) throw e
                backoff(minOf(e.retryAfterMs, 2_000L))
            } catch (e: RetryableLlmException) {
                last = e
            }
        }
        throw last ?: LlmException(NO_CHANNEL)
    }

    private fun postOnce(provider: Provider, body: String): String {
        val base = endpoint(provider)
        if (!base.startsWith("http://", true) && !base.startsWith("https://", true)) {
            throw LlmException("云端地址异常，请检查网络后重试。")
        }
        val url = "$base/chat/completions"
        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw LlmException("云端地址异常，请稍后重试。")
        }
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 6_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            // Bearer：服务节点模式发代理令牌，直连调试构建才发云端 Key；为空就不发这个头
            val token = authToken(provider)
            if (token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream == null) "" else {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            }
            if (code !in 200..299) {
                val msg = friendlyError(code, text)
                if (code == 429) throw BusyLlmException(msg, retryAfterMs(conn))
                if (code == 404 || code >= 500) throw RetryableLlmException(msg)
                throw LlmException(msg)
            }
            return text
        } catch (e: java.net.SocketTimeoutException) {
            throw LlmException("请求超时：网络慢或模型响应太久，请稍后重试。")
        } catch (e: java.net.UnknownHostException) {
            throw LlmException("连不上服务器：请检查网络后再试。")
        } catch (e: javax.net.ssl.SSLException) {
            throw LlmException("云端连接失败：请检查网络环境后再试。")
        } catch (e: java.io.IOException) {
            val m = e.message.orEmpty()
            if (m.contains("cleartext", ignoreCase = true)) {
                throw LlmException("网络请求被系统拦截（明文 HTTP），请升级到最新版本或检查网络环境。")
            }
            throw LlmException("网络请求失败：${m.take(160).ifBlank { e.javaClass.simpleName }}")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 归一化接口根地址：去首尾空白与末尾斜杠，避免拼出 `//chat/completions`；
     * 用户把 `/chat/completions` 一起粘进来时也不重复拼接。
     */
    internal fun endpointBase(raw: String): String {
        var b = raw.trim().trimEnd('/')
        while (b.endsWith("/chat/completions")) b = b.removeSuffix("/chat/completions").trimEnd('/')
        return b
    }

    private fun friendlyError(code: Int, body: String): String {
        val hint = when (code) {
            401, 403 -> "云端凭据无效，请稍后重试"
            404 -> "模型暂时不可用，请稍后重试"
            429 -> "现在问的人有点多，稍等几秒再问"
            in 500..599 -> "云端有点忙，稍后再试"
            else -> "请求失败"
        }
        val detail = redact(body.take(240).replace(Regex("\\s+"), " ").trim())
        return "$hint（HTTP $code）" + if (detail.isNotBlank()) "：$detail" else ""
    }

    private fun parseContent(raw: String): String {
        val root = JSONObject(raw)
        root.optJSONObject("error")?.let {
            throw LlmException("模型接口报错：" + redact(it.optString("message").take(240)))
        }
        val choices = root.optJSONArray("choices")
            ?: throw LlmException(redact("接口返回格式异常：${raw.take(200)}"))
        if (choices.length() == 0) throw LlmException("接口没有返回内容")
        val msg = choices.getJSONObject(0).optJSONObject("message")
            ?: throw LlmException("接口没有 message")
        val content = msg.opt("content")
        return when (content) {
            is String -> content
            is JSONArray -> {
                // 部分多模态模型返回数组
                val sb = StringBuilder()
                for (i in 0 until content.length()) {
                    val o = content.optJSONObject(i) ?: continue
                    sb.append(o.optString("text"))
                }
                sb.toString()
            }
            else -> ""
        }
    }
}
