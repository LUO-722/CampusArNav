package com.campus.arnav.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.campus.arnav.data.ActivityDraft
import com.campus.arnav.data.ChatMsg
import com.campus.arnav.data.CourseStore
import com.campus.arnav.data.SettingsStore
import com.campus.arnav.data.ScheduleLogic
import com.campus.arnav.net.LlmClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 从通知文字/图片里抽取活动。文本走内置云端通道（JSON 模式），
 * 图片走内置看图模型；通道不可用时抛异常，由 UI 回落到本机规则。
 */
object NoticeExtractor {

    private const val PROMPT = """你是江苏师范大学科文学院的活动信息抽取器。
从下面的通知原文中找出【所有需要学生到场参加的活动】，同时把报名安排单独拆出来。
只输出 JSON，不要解释。格式：
{"activities":[{"title":"活动名","date":"活动开始日期 yyyy-MM-dd 或空","end_date":"活动结束日期 yyyy-MM-dd 或空","start_time":"HH:mm 或空","end_time":"HH:mm 或空","signup_start":"报名开始日期 yyyy-MM-dd 或空","signup_end":"报名截止日期 yyyy-MM-dd 或空","location":"地点","organizer":"主办方","note":"关键要求，如报名方式/对象","evidence":{"date":"原文片段","start_time":"原文片段","signup_start":"原文片段","signup_end":"原文片段","location":"原文片段"}}]}
规则：
- 严格区分活动时间和报名时间：出现「报名、报名时间、报名截止、申请截止、材料提交截止、截止时间、截止日期」的是 signup_start / signup_end，绝不能写进 date；出现「活动时间、举办时间、开始时间、时间：」的才是 date / start_time。
- 只有报名截止、没有活动日期时：date 必须留空，并在 note 开头写「仅提取到报名截止日期，活动日期待确认」。
- 日期一律补全年份；今天是 %s。没写年份的按当前学年补：1—8 月算本学年第二学期、9—12 月算第一学期，不要把已经过去的日期硬塞进来。
- 时间用 24 小时制；只有开始时间时，end_time 可以留空。
- 每个填了值的字段都要在 evidence 里给出对应的原文片段（10 字以内），没填的可以省略。
- 找不到活动就返回 {"activities":[]}。
- 不要编造地点、主办方和日期，原文没有就留空。

通知原文：
%s"""

    private const val VISION_PROMPT = """你是校园助手，任务是「看懂这张图」，把图里的活动安排整理成日程。
先判断这是什么图：群聊截图 / 公众号推文截图 / 海报 / 通知公告 / 表格 / 与活动无关的图片。
然后按下面三步做：
1) 像人一样理解内容：遇到艺术字、遮挡、错别字、表情符号、断行，要按上下文纠正后再理解（例如通知里把「艾滋」印成「茄艾」，应按上下文理解为「艾滋」）。
2) 找出所有需要学生到场参加、或需要报名的事项（讲座、比赛、演出、招聘会、班会、志愿服务、打卡活动、报名截止等），一条活动一项；同一活动在图中重复出现只保留一次；纯聊天寒暄、与活动无关的内容不要输出。
3) 地点人名以图上的字为准，看不清就留空，不要猜；校内地名请归一到下面这些规范名，图上写成近音/错字也按最接近的写：思齐广场、方湖、星垂湖、韶光园、青荇、风华楼、明志楼、明志报告厅、崇德楼、格物楼、笃行楼、致广楼、博学楼、弘毅楼、精工楼、匠心楼、一食堂、二食堂、商业街、校医院、体育馆、体育场、工程训练中心。organizer 只写图里明确写了「主办/承办/协办/举办单位」的，群聊昵称、发言人都不算主办方，没有就留空。
4) 时间地点只写图里能确定的：年份没写就不要猜，按今天 %s 所在学年补全（1—8 月算第二学期、9—12 月算第一学期）；只写了「12月1日」时取离今天最近的那一次；只写「本周五」就换算成具体日期；时间只有开始没有结束就留空；确实没有日期就留空，绝不编造。
5) 报名和活动分开：图里写「报名/报名时间/报名截止/申请截止/材料提交截止/截止日期」的是 signup_start / signup_end，不要写进 date；写「活动时间/举办时间/开始时间」的才是 date / start_time。只有报名截止、没有活动日期时，date 留空，note 开头写「仅提取到报名截止日期，活动日期待确认」。

title 只保留活动名称本身：去掉首尾引号、书名号、多余符号与“通知/公告”尾巴。
只输出 JSON，不要解释，格式：
{"is_event":true,"kind":"群聊截图","items":[{"title":"活动名","date":"yyyy-MM-dd 或空","end_date":"yyyy-MM-dd 或空","start_time":"HH:mm 或空","end_time":"HH:mm 或空","signup_start":"yyyy-MM-dd 或空","signup_end":"yyyy-MM-dd 或空","location":"地点","organizer":"主办方","note":"报名方式/对象/加分等，没有就空","evidence":{"date":"图上原文片段","start_time":"图上原文片段","signup_start":"图上原文片段","signup_end":"图上原文片段","location":"图上原文片段"}}]}
图里没有活动就输出 {"is_event":false,"items":[]}。"""

    fun extractText(ctx: Context, text: String): List<ActivityDraft> {
        val today = CourseStore.today()
        val provider = SettingsStore.chatProvider(ctx)
        val content = LlmClient.chat(
            provider,
            listOf(
                ChatMsg("system", "你只输出 json。"),
                ChatMsg("user", String.format(Locale.US, PROMPT, today, text.take(12_000)))
            ),
            jsonMode = true
        )
        return parse(cleanJson(content))
    }

    fun extractImage(ctx: Context, imageBase64: String, mime: String): List<ActivityDraft> {
        val today = CourseStore.today()
        val provider = SettingsStore.vision(ctx)
        val content = LlmClient.vision(
            provider,
            String.format(Locale.US, VISION_PROMPT, today),
            imageBase64, mime
        )
        return parse(cleanJson(content))
    }

    /** 读取图片并缩到最长边 1600px，供 OCR 与 base64 共用。 */
    fun loadBitmap(ctx: Context, uri: Uri): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalStateException("读不到图片")
        val w = decoded.width
        val h = decoded.height
        return if (w > 1600 || h > 1600) {
            val ratio = 1600f / maxOf(w, h)
            val scaled = Bitmap.createScaledBitmap(decoded, (w * ratio).toInt(), (h * ratio).toInt(), true)
            if (scaled !== decoded) decoded.recycle()
            scaled
        } else decoded
    }

    /** 读取图片并缩到最长边 1600px、JPEG 85，避免 base64 过大导致接口拒绝。 */
    fun loadImageBase64(ctx: Context, uri: Uri): String {
        val scaled = loadBitmap(ctx, uri)
        val out = java.io.ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun parse(json: String): List<ActivityDraft> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw LlmClient.LlmException("模型没有返回可解析的活动 JSON：${json.take(200)}")
        }
        if (!root.optBoolean("is_event", true)) return emptyList()
        val arr: JSONArray = root.optJSONArray("items")
            ?: root.optJSONArray("activities")
            ?: JSONArray()
        val out = ArrayList<ActivityDraft>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title").trim().trim('“', '”', '"', '\'', '《', '》').trim()
            if (title.isBlank()) continue
            val date = optionalDate(pick(o, "date"))
            val endDate = optionalDate(pick(o, "end_date", "endDate", "activity_end", "activityEnd"))
            val signupStart = optionalDate(
                pick(o, "signup_start", "signup_start_date", "registration_start", "signupStart", "registrationStart")
            )
            var signupEnd = optionalDate(
                pick(o, "signup_end", "signup_end_date", "registration_end", "signupEnd", "registrationEnd", "报名截止", "截止日期")
            )
            if (signupEnd.isEmpty()) signupEnd = optionalDate(pick(o, "deadline"))
            val d = ActivityDraft(
                title = title,
                date = date,
                startTime = normalizeTime(pick(o, "start_time", "startTime")),
                endTime = normalizeTime(pick(o, "end_time", "endTime")),
                location = pick(o, "location", "place", "venue"),
                organizer = pick(o, "organizer", "host", "sponsor"),
                note = mergeSignup(pick(o, "note"), date, signupEnd),
                evidence = parseEvidence(o),
                signupStart = signupStart,
                signupEnd = signupEnd,
                endDate = endDate
            )
            out.add(d)
        }
        return out
    }

    private fun pick(o: JSONObject, vararg keys: String): String {
        for (k in keys) {
            val v = o.optString(k).trim()
            if (v.isNotEmpty() && v != "null") return v
        }
        return ""
    }

    /** 空值保持空：不能像 normalizeDate 那样把空串折成今天。 */
    private fun optionalDate(s: String): String = if (s.isBlank()) "" else normalizeDate(s)

    /**
     * 报名起止落到 [ActivityDraft.signupStart] / [ActivityDraft.signupEnd]，备注里只保留
     * 「只有报名截止、没有活动日期」这句提示，避免把截止日当成活动日。
     */
    private fun mergeSignup(note: String, date: String, signupEnd: String): String {
        val parts = ArrayList<String>()
        if (date.isEmpty() && signupEnd.isNotEmpty()) parts.add("仅提取到报名截止日期，活动日期待确认")
        if (note.isNotEmpty() && !parts.contains(note)) parts.add(note)
        return parts.joinToString("；")
    }

    /** evidence 允许是字符串（旧格式）或按字段组织的对象。 */
    private fun parseEvidence(o: JSONObject): String {
        val ev = o.opt("evidence")
        if (ev is String) return ev.trim()
        if (ev is JSONObject) {
            val keys = listOf("date", "end_date", "start_time", "end_time", "signup_start", "signup_end", "location", "organizer")
            val parts = ArrayList<String>()
            for (k in keys) {
                val v = ev.optString(k).trim()
                if (v.isNotEmpty() && v != "null") parts.add("$k：$v")
            }
            return parts.joinToString("；")
        }
        return ""
    }

    private fun cleanJson(s: String): String {
        var t = s.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```").trim()
            val idx = t.lastIndexOf("```")
            if (idx >= 0) t = t.substring(0, idx).trim()
        }
        val a = t.indexOf('{')
        val b = t.lastIndexOf('}')
        if (a >= 0 && b > a) t = t.substring(a, b + 1)
        return t
    }

    internal fun normalizeDate(s: String): String {
        if (s.isBlank()) return CourseStore.today()
        // 2026年9月25日 / 2026/9/25 / 2026-09-25
        val m = Regex("(\\d{4})\\s*[年./-]\\s*(\\d{1,2})\\s*[月./-]\\s*(\\d{1,2})").find(s)
        if (m != null) {
            val y = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            if (mo !in 1..12 || d !in 1..31) return s
            return String.format(Locale.US, "%04d-%02d-%02d", y, mo, d)
        }
        val m2 = Regex("(\\d{1,2})\\s*[月./-]\\s*(\\d{1,2})").find(s)
        if (m2 != null) {
            val mo = m2.groupValues[1].toInt()
            val d = m2.groupValues[2].toInt()
            if (mo !in 1..12 || d !in 1..31) return s
            return String.format(Locale.US, "%04d-%02d-%02d", academicYearFor(mo), mo, d)
        }
        return s
    }

    /**
     * 没写年份的日期按当前学年补：9—12 月属第一学期（学年起始年就是本年），1—8 月属第二学期（次年）。
     * 例如 2026 年 11 月收到的通知里「12月1日」→ 2026-12-01，「6月1日」→ 2027-06-01。
     */
    private fun academicYearFor(month: Int): Int {
        val today = CourseStore.today()
        val year = today.substringBefore('-').toIntOrNull()
            ?: java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val thisMonth = today.substringAfter('-').substringBefore('-').toIntOrNull() ?: 1
        val startYear = if (thisMonth >= 9) year else year - 1
        return if (month >= 9) startYear else startYear + 1
    }

    internal fun normalizeTime(s: String): String {
        if (s.isBlank()) return ""
        // “第3点要求”里的“点”不是时间；加负向后行断言避免误伤
        val m = Regex("(?<!第)(\\d{1,2})\\s*[:：点时]\\s*(\\d{1,2})?").find(s)
        if (m != null) {
            var h = m.groupValues[1].toIntOrNull() ?: return s
            var mi = m.groupValues[2].toIntOrNull() ?: if (s.contains("半")) 30 else 0
            val pm = s.contains("下午") || s.contains("晚上") || s.contains("傍晚") || s.contains("夜")
            if (pm && h in 1..11) h += 12
            if (s.contains("中午") && h in 1..10) h += 12
            if (s.contains("凌晨") && h == 12) h = 0
            if (h == 24) h = 0
            if (h !in 0..23 || mi !in 0..59) return s
            return String.format(Locale.US, "%02d:%02d", h, mi)
        }
        return s
    }

    /** 当前学期第几周，供提示词使用。 */
    fun weekHint(): String = "第 ${ScheduleLogic.currentWeek()} 周"
}
