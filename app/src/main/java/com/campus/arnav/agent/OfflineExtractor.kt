package com.campus.arnav.agent

import com.campus.arnav.data.ActivityDraft
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本机规则抽取：云端通道不可用时的兜底，用纯正则把中文通知拆成活动。
 *
 * 纯 Kotlin，不碰 Context、不发网络，[extract] 可直接断言；认不出日期就返回空列表，
 * 让用户手动录入，不编造活动。与 [NoticeExtractor] 各走各的，一边不可用不影响另一边。
 *
 * 日期认 `2026年11月30日` / `2026-11-30` / `11月30日`（按当前学年补年）；时间认 `19:00-21:00` /
 * `14:00至16:00` / `晚上7点` / `下午2:30`（只有开始时间时结束按 +90 分钟）；地点认
 * `地点：xxx`、`于xxx举行`、正文夹带的 `博学楼102教室`；标题取关键词行或首个非时间/地点行，
 * 整句通知截到第一个日期时间之前，再兜底取书名号里的名字（去「通知」后缀，4..40 字）；
 * 多条通知按序号或各自的日期行拆开，另认主办方与报名/截止这类备注。
 *
 * 报名时间和活动时间分开认：`报名截止：12月1日` 只进备注，不进活动日期；`活动时间：12月5日`
 * 才算活动日期。一行里两种都写时按标签切开；只有报名截止、没有活动日期时日期留空，备注注明待确认。
 */
object OfflineExtractor {

    /** 单次最多分析的行数：粘贴整篇文章时避免无意义的长循环。 */
    private const val MAX_LINES = 400

    // ---------------- 正则 ----------------

    private val DATE_FULL =
        Regex("(\\d{4})\\s*[年./\\-]\\s*(\\d{1,2})\\s*[月./\\-]\\s*(\\d{1,2})\\s*日?")
    private val DATE_MD = Regex("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*日?")

    private val TIME_RANGE = Regex(
        "(\\d{1,2})\\s*[:：点时]\\s*(\\d{1,2})?\\s*分?\\s*[-~—－至到]\\s*(\\d{1,2})\\s*[:：点时]\\s*(\\d{1,2})?\\s*分?"
    )
    private val TIME_COLON = Regex("(\\d{1,2})\\s*[:：]\\s*(\\d{2})")
    private val TIME_POINT = Regex("(?<!第)(\\d{1,2})\\s*点\\s*(半|(\\d{1,2})\\s*分)?")

    private val LOC_LABEL =
        Regex("(?:活动地点|举办地点|讲座地点|集合地点|地点)\\s*[:：]\\s*([^\\n，,。；;]{2,40})")
    private val LOC_AT =
        Regex("(?:在|于)\\s*([\\u4e00-\\u9fffA-Za-z0-9（）()\\-]{2,30}?)\\s*(?:举行|举办|召开|开展)")
    private val PLACE_HINT =
        Regex("[楼厅馆室场]|中心|广场|操场|礼堂|报告厅|会议室|体育馆|田径场|教室")
    /** 地点夹在正文里的写法：`…16:30博学楼102教室`，行首没有“地点：”标签。 */
    private val LOC_INLINE = Regex(
        "([\\u4e00-\\u9fff]{2,8}(?:楼|厅|馆|中心|广场|礼堂|会议室|体育馆|田径场|操场|教室)\\s*[A-Za-z0-9\\-]{0,6}\\s*(?:教室|室)?)"
    )
    /** 书名号里的活动名（整句通知没有短标题时的兜底）。 */
    private val BRACKET_TITLE = Regex("《([^《》]{2,40})》")

    private val ORGANIZER =
        Regex("(?:主办单位|承办单位|主办方|主办|承办|组织单位)\\s*[:：]?\\s*([^\\n，,。；;]{2,30})")
    private val NOTE_HINT = Regex("截止|报名|扫码|携带|凭|对象|名额|提前|签到|集合")

    /** 报名截止/提交时间这类“第二个日期”不是活动日期，不当作下一条通知的开头。 */
    private val DEADLINE_PREFIX = listOf(
        "报名截止", "截止", "截稿", "报名时间", "提交", "上交", "报送", "投递"
    )

    /** 活动时间标签；「时间：」这种泛标签不算，免得把报名时间当成活动时间。 */
    private val ACTIVITY_LABEL = Regex("活动时间|举办时间|活动日期|举办日期|比赛时间|讲座时间|开始时间|活动安排")
    /** 报名/截止标签：这类行里的日期是报名日期，不是活动日期。 */
    private val SIGNUP_LABEL =
        Regex("报名时间|报名截止|报名日期|报名起止|报名登记|截止|申请截止|提交截止|截稿|征稿|登记截止|报名")

    private val NUMBERED = Regex(
        "^\\s*(?:\\d{1,2}\\s*[.、)）]|[（(]\\s*\\d{1,2}\\s*[)）]|[一二三四五六七八九十]\\s*[、.])\\s*\\S"
    )

    /** 这些行是要求/落款/表头，不是标题。 */
    private val NOISE_PREFIXES = listOf(
        "时间", "日期", "地点", "活动时间", "活动地点", "举办时间", "举办地点",
        "报名时间", "报名方式", "报名截止", "截止", "主讲", "主持人", "嘉宾", "对象",
        "参加对象", "面向", "联系", "咨询", "电话", "邮箱", "主办", "承办", "协办",
        "指导", "附件", "备注", "要求", "请", "注意", "特此", "欢迎", "各位", "同学",
        "老师", "通知对象", "温馨提示", "补充", "说明"
    )

    /** 出现这些词的行更可能是活动标题。 */
    private val TITLE_WORDS = listOf(
        "讲座", "报告会", "报告", "沙龙", "分享会", "交流会", "座谈会", "读书会", "工作坊",
        "比赛", "大赛", "竞赛", "决赛", "初赛", "选拔", "运动会", "展览", "演出", "晚会",
        "音乐会", "观影", "培训", "宣讲", "招聘", "双选", "答辩", "班会", "会议", "开幕式",
        "闭幕式", "活动", "报名", "通知", "公告"
    )

    // ---------------- 入口 ----------------

    /**
     * 从一段通知里抽活动；一条日期都认不出时返回空列表。
     *
     * @param today 基准日期 `yyyy-MM-dd`，决定“11月30日”补哪一年；默认取系统当天，
     *              测试时可以显式传固定日期，保证断言稳定。
     */
    fun extract(text: String, today: String = todayText()): List<ActivityDraft> {
        if (text.isBlank()) return emptyList()
        val norm = normalize(text)
        if (norm.isBlank()) return emptyList()
        val lines = norm.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_LINES)
        if (lines.isEmpty()) return emptyList()

        val out = ArrayList<ActivityDraft>()
        val seen = HashSet<String>()
        for (block in splitBlocks(lines)) {
            val d = parseBlock(block, today) ?: continue
            // 同一标题 + 同一天 + 同一开始时间视为重复
            if (!seen.add(d.title + "|" + d.date + "|" + d.startTime)) continue
            out.add(d)
        }
        return out
    }

    /** 系统当天日期（yyyy-MM-dd）；[extract] 的默认参数用它，所以抽取器本身不依赖 Context。 */
    fun todayText(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** 全角数字/冒号/破折号归一，便于后面只用一套正则。 */
    fun normalize(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch in '０'..'９' -> sb.append('0' + (ch - '０'))
                ch == '：' -> sb.append(':')
                ch == '－' || ch == '—' || ch == '–' || ch == '～' -> sb.append('-')
                ch == '．' -> sb.append('.')
                ch == '／' -> sb.append('/')
                ch == '　' -> sb.append(' ')
                ch == '\r' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // ---------------- 拆块（多条通知） ----------------

    private fun splitBlocks(lines: List<String>): List<List<String>> {
        val blocks = ArrayList<MutableList<String>>()
        var cur = ArrayList<String>()
        for (line in lines) {
            val startsItem = NUMBERED.containsMatchIn(line)
            val hasDate = lineHasDate(line) && !isDeadlineLine(line)
            if (startsItem && cur.isNotEmpty()) {
                // 1. / 2、/（3）这类序号：直接开新块
                blocks.add(cur)
                cur = ArrayList()
            } else if (hasDate && cur.any { lineHasDate(it) }) {
                // 已有日期的块里又出现日期行：把它当作下一条通知的开头
                val titleLine = cur.lastOrNull()?.takeIf { isTitleCandidate(it) }
                if (titleLine != null && cur.size > 1) cur.removeAt(cur.size - 1)
                if (cur.isNotEmpty()) blocks.add(cur)
                cur = ArrayList()
                if (titleLine != null) cur.add(titleLine)
            }
            cur.add(line)
        }
        if (cur.isNotEmpty()) blocks.add(cur)
        return blocks
    }

    // ---------------- 单块解析 ----------------

    private fun parseBlock(lines: List<String>, today: String): ActivityDraft? {
        val signup = findSignup(lines, today)
        // 报名段里的日期不算活动日期：先把每行的活动段挑出来再找日期
        val activityText = lines.mapNotNull { splitSegment(it).second.takeIf { seg -> seg.isNotBlank() } }
            .joinToString("\n")
        val date = findActivityDate(lines, activityText, today)
        // 只有报名截止、没有活动日期时仍然值得记一条，日期留空并在备注里说明
        if (date == null && signup == null) return null
        val title = findTitle(lines) ?: return null
        val times = findTimes(activityText)
        return ActivityDraft(
            title = title,
            date = date ?: "",
            startTime = times.first,
            endTime = times.second,
            location = findLocation(lines, activityText),
            organizer = findOrganizer(activityText),
            note = buildNote(lines, title, date, signup),
            signupStart = signup?.start ?: "",
            signupEnd = signup?.end ?: ""
        )
    }

    /** 报名起止，只有其中一端时另一头留空。 */
    private class Signup(val start: String, val end: String, val clock: String)

    /**
     * 把一行拆成（报名段, 活动段）：同一行既写报名时间又写活动时间时按标签切开；
     * 只出现报名标签的行整行算报名段，不参与活动日期的判断。
     */
    private fun splitSegment(line: String): Pair<String, String> {
        val act = ACTIVITY_LABEL.find(line)?.range?.first ?: -1
        val sig = SIGNUP_LABEL.find(line)?.range?.first ?: -1
        if (act >= 0 && sig >= 0) {
            return if (sig < act) line.substring(0, act) to line.substring(act)
            else line.substring(sig) to line.substring(0, sig)
        }
        if (act >= 0) return "" to line.substring(act)
        if (sig >= 0) return line to ""
        return "" to line
    }

    private fun findSignup(lines: List<String>, today: String): Signup? {
        var start = ""
        var end = ""
        var clock = ""
        for (line in lines) {
            val seg = splitSegment(line).first
            if (seg.isBlank()) continue
            val dates = allDates(seg, today)
            when {
                dates.size >= 2 -> {
                    if (start.isEmpty()) start = dates[0]
                    if (end.isEmpty()) end = dates[1]
                }
                dates.size == 1 -> {
                    val one = dates[0]
                    if (start.isEmpty() && (seg.contains("开始") || seg.contains("起"))) start = one
                    else if (end.isEmpty()) end = one
                    else if (start.isEmpty()) start = one
                }
            }
            if (clock.isEmpty()) {
                TIME_COLON.find(seg)?.let { m ->
                    clockOf(m.groupValues[1], m.groupValues[2], line)?.let { clock = fmt(it.first * 60 + it.second) }
                }
            }
        }
        if (start.isEmpty() && end.isEmpty()) return null
        return Signup(start, end, clock)
    }

    private fun findActivityDate(lines: List<String>, activityText: String, today: String): String? {
        // 先看明确写了“活动时间/举办时间”的行，再看活动段里的任意日期
        for (line in lines) {
            val seg = splitSegment(line).second
            if (seg.isBlank() || !ACTIVITY_LABEL.containsMatchIn(seg)) continue
            anyDate(seg, today)?.let { return it }
        }
        return anyDate(activityText, today)
    }

    private fun anyDate(text: String, today: String): String? = allDates(text, today).firstOrNull()

    /** 按出现顺序取出所有日期，DATE_FULL 覆盖到的位置不再按“月日”重复计入。 */
    private fun allDates(text: String, today: String): List<String> {
        val hits = ArrayList<Pair<Int, String>>()
        val fullSpans = ArrayList<IntRange>()
        for (m in DATE_FULL.findAll(text)) {
            val y = m.groupValues[1].toIntOrNull() ?: continue
            val mo = m.groupValues[2].toIntOrNull() ?: continue
            val d = m.groupValues[3].toIntOrNull() ?: continue
            if (mo in 1..12 && d in 1..31) {
                hits.add(m.range.first to ymd(y, mo, d))
                fullSpans.add(m.range)
            }
        }
        for (m in DATE_MD.findAll(text)) {
            val pos = m.range.first
            // “2026年12月1日”里的“12月1”已经算过，不重复
            if (fullSpans.any { pos in it }) continue
            val mo = m.groupValues[1].toIntOrNull() ?: continue
            val d = m.groupValues[2].toIntOrNull() ?: continue
            if (mo !in 1..12 || d !in 1..31) continue
            hits.add(pos to ymd(inferYear(today, mo), mo, d))
        }
        return hits.sortedBy { it.first }.map { it.second }.distinct()
    }

    /**
     * 没写年份的日期按当前学年补：9—12 月属第一学期（学年起始年就是本年），1—8 月属第二学期（次年）。
     */
    private fun inferYear(today: String, month: Int): Int {
        val year = yearOf(today)
        val thisMonth = today.substringAfter('-').substringBefore('-').toIntOrNull() ?: 1
        val startYear = if (thisMonth >= 9) year else year - 1
        return if (month >= 9) startYear else startYear + 1
    }

    /**
     * 备注：报名起止写进 [ActivityDraft.signupStart] / [ActivityDraft.signupEnd]，
     * note 里只保留「只有报名截止、没有活动日期」这句提示和原有的报名要求行。
     */
    private fun buildNote(lines: List<String>, title: String, date: String?, signup: Signup?): String {
        val parts = ArrayList<String>()
        if (signup != null && date == null) {
            parts.add(
                if (signup.end.isNotEmpty()) "仅提取到报名截止日期，活动日期待确认"
                else "仅提取到报名日期，活动日期待确认"
            )
        }
        val base = findNote(lines, title)
        if (base.isNotEmpty() && parts.none { it.contains(base) }) parts.add(base)
        // 截止的具体钟点日期字段放不下，写进备注免得丢
        if (signup != null && signup.clock.isNotEmpty()) parts.add("报名 ${signup.clock} 截止")
        return parts.joinToString("；")
    }

    private fun findTimes(text: String): Pair<String, String> {
        // 1) 明确区间：19:00-21:00 / 晚上7点至9点 / 下午2:30-4:30
        TIME_RANGE.find(text)?.let { m ->
            val line = lineAround(text, m.range.first)
            val s = clockOf(m.groupValues[1], m.groupValues[2], line)
            val e = clockOf(m.groupValues[3], m.groupValues[4], line)
            if (s != null && e != null) {
                val sm = s.first * 60 + s.second
                var em = e.first * 60 + e.second
                // “晚上7点-1点”：结束时刻补到次日尺度
                if (em <= sm && e.first <= 12) em += 12 * 60
                if (em <= sm) em = sm + 90
                return fmt(sm) to fmt(min(em, 23 * 60 + 59))
            }
        }
        // 2) 单个冒号时间：19:00
        TIME_COLON.find(text)?.let { m ->
            val s = clockOf(m.groupValues[1], m.groupValues[2], lineAround(text, m.range.first))
            if (s != null) {
                val sm = s.first * 60 + s.second
                return fmt(sm) to fmt(min(sm + 90, 23 * 60 + 59))
            }
        }
        // 3) “晚上7点半”这类中文时刻
        TIME_POINT.find(text)?.let { m ->
            val s = clockOf(m.groupValues[1], m.groupValues[2], lineAround(text, m.range.first))
            if (s != null) {
                val sm = s.first * 60 + s.second
                return fmt(sm) to fmt(min(sm + 90, 23 * 60 + 59))
            }
        }
        return "" to ""
    }

    private fun findTitle(lines: List<String>): String? {
        val keywordHits = ArrayList<String>()
        for (line in lines) {
            if (isNoise(line) || !hasTitleWord(line)) continue
            val t = cleanTitle(line)
            if (t.length in 2..40) keywordHits.add(t)
        }
        // 关键词行里优先 4 字以上的（「人工智能讲座」优于「讲座」）
        keywordHits.firstOrNull { it.length in 4..40 }?.let { return it }
        keywordHits.firstOrNull()?.let { return it }
        // 没有关键词：取首个非噪声行
        for (line in lines) {
            if (isNoise(line)) continue
            val t = cleanTitle(line)
            if (t.length in 4..40) return t
        }
        // 整段一句话的通知（日期时间就写在同一行里）：截到第一个日期/时间之前当标题
        for (line in lines) {
            if (line.isBlank()) continue
            val t = cleanTitle(titleHead(line))
            if (t.length in 4..40) return t
        }
        // 再退一步：书名号里的活动名
        for (line in lines) {
            val m = BRACKET_TITLE.find(line) ?: continue
            val t = cleanTitle(m.groupValues[1])
            if (t.length in 2..40) return t
        }
        return null
    }

    /** 取一行里第一个日期/时间之前的部分，作为“整句通知”的标题；太短或没有就用整行。 */
    private fun titleHead(line: String): String {
        val idx = listOfNotNull(
            DATE_FULL.find(line)?.range?.first,
            DATE_MD.find(line)?.range?.first,
            TIME_RANGE.find(line)?.range?.first,
            TIME_COLON.find(line)?.range?.first,
            TIME_POINT.find(line)?.range?.first
        ).minOrNull() ?: return line
        return if (idx >= 4) line.substring(0, idx) else line
    }

    private fun findLocation(lines: List<String>, text: String): String {
        LOC_LABEL.find(text)?.let { return trimPlace(it.groupValues[1]) }
        LOC_AT.find(text)?.let { return trimPlace(it.groupValues[1]) }
        // 地点夹在正文里（「…15:30-16:30博学楼102教室」），行首没有“地点：”标签
        for (line in lines) {
            if (!PLACE_HINT.containsMatchIn(line)) continue
            LOC_INLINE.find(line)?.let { return trimPlace(it.groupValues[1]) }
        }
        for (line in lines) {
            if (isNoise(line) || lineHasDate(line)) continue
            if (!PLACE_HINT.containsMatchIn(line)) continue
            if (line.length in 2..30) return trimPlace(line)
        }
        return ""
    }

    private fun findOrganizer(text: String): String {
        val m = ORGANIZER.find(text) ?: return ""
        return trimPlace(m.groupValues[1])
    }

    private fun findNote(lines: List<String>, title: String): String {
        for (line in lines) {
            // 和标题同一套清洗：去掉“2. ”这类序号，避免备注里重复一条标题
            val t = cleanTitle(line)
            if (t == title || t.length !in 2..60) continue
            // 报名截止/提交时间这类行带着日期（也含“报名”），但它们正是要找的备注
            if (isDeadlineLine(t)) {
                if (NOTE_HINT.containsMatchIn(t)) return t
                continue
            }
            if (lineHasDate(t) || isNoise(t) || hasTitleWord(t)) continue
            if (NOTE_HINT.containsMatchIn(t)) return t
        }
        return ""
    }

    // ---------------- 小工具 ----------------

    private fun ymd(y: Int, mo: Int, d: Int): String =
        String.format(Locale.US, "%04d-%02d-%02d", y, mo, d)

    private fun yearOf(today: String): Int =
        today.substringBefore('-').toIntOrNull()?.takeIf { it in 1900..2200 }
            ?: SimpleDateFormat("yyyy", Locale.US).format(Date()).toInt()

    private fun fmt(minutes: Int): String =
        String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)

    private fun min(a: Int, b: Int): Int = if (a < b) a else b

    private fun lineHasDate(line: String): Boolean =
        DATE_FULL.containsMatchIn(line) || DATE_MD.containsMatchIn(line)

    private fun hasTitleWord(line: String): Boolean =
        TITLE_WORDS.any { line.contains(it) }

    private fun isRequestLine(line: String): Boolean =
        NOISE_PREFIXES.any { line.startsWith(it) }

    /** 报名截止/提交时间这类行：带日期，但不是活动本身的时间。 */
    private fun isDeadlineLine(line: String): Boolean =
        DEADLINE_PREFIX.any { line.trim().startsWith(it) }

    /** 取 index 所在的那一行，用于判断“上午/下午/晚上”这类上下文。 */
    private fun lineAround(text: String, index: Int): String {
        val prev = text.lastIndexOf('\n', (index - 1).coerceAtLeast(0))
        val start = if (prev < 0) 0 else prev + 1
        val next = text.indexOf('\n', index)
        val end = if (next < 0) text.length else next
        return text.substring(start, end)
    }

    private fun isTitleCandidate(line: String): Boolean {
        val t = cleanTitle(line)
        if (t.length !in 2..40) return false
        if (isRequestLine(line) || lineHasDate(line)) return false
        if (LOC_LABEL.containsMatchIn(line)) return false
        if (TIME_RANGE.containsMatchIn(line) || TIME_COLON.containsMatchIn(line)) return false
        if (TIME_POINT.containsMatchIn(line)) return false
        return true
    }

    private fun isNoise(line: String): Boolean {
        val t = line.trim()
        if (t.length <= 1) return true
        if (isRequestLine(t)) return true
        if (lineHasDate(t)) return true
        if (LOC_LABEL.containsMatchIn(t)) return true
        // 纯时间/纯“于某地举行”的行不是标题
        if (!hasTitleWord(t)) {
            if (TIME_RANGE.containsMatchIn(t)) return true
            if (LOC_AT.containsMatchIn(t)) return true
            // 抬头/落款：学院、大学、办公室、团委……
            if (t.endsWith("学院") || t.endsWith("大学") || t.endsWith("学校") ||
                t.endsWith("办公室") || t.endsWith("团委") || t.endsWith("学生会")
            ) return true
        }
        return false
    }

    private fun cleanTitle(raw: String): String {
        var t = raw.trim()
        // 行首序号：1. / 2、/（3）
        t = t.replace(Regex("^[\\s\\d一二三四五六七八九十]{1,3}\\s*[.、)）:：]\\s*"), "")
        // 多段通知粘贴时的分隔前缀：通知一：/ 通知2：
        t = t.replace(Regex("^通知\\s*[一二三四五六七八九十\\d]{1,3}\\s*[:：]\\s*"), "")
        // 行首尾装饰括号
        t = t.replace(Regex("^[【\\[（(「『]+"), "").replace(Regex("[】\\]）)」』]+$"), "")
        t = t.replace(Regex("\\s+"), " ")
        // 去掉“通知/公告/通告”后缀（“关于…的通知” → “关于…”）
        t = t.replace(Regex("(?:的)?\\s*(?:通知|公告|通告|函)\\s*$"), "")
        t = t.replace(Regex("的\\s*$"), "")
        t = t.replace(Regex("[\\s，,。；;：:、]+$"), "")
        return t.trim()
    }

    /** 地点清洗：去掉尾随的时间/“举行”以及多余标点。 */
    private fun trimPlace(v: String): String {
        var t = v.trim()
        t = t.replace(Regex("^[在于到去]{1,2}\\s*"), "")
        t = t.replace(Regex("\\s*\\d{1,2}[:：]\\d{2}.*$"), "")
        t = t.replace(Regex("\\s*(?:举行|举办|召开|开展).*$"), "")
        t = t.replace(Regex("[\\s，,。；;：:、]+"), " ")
        t = t.replace(Regex("\\s+"), "")
        return if (t.length in 2..40) t else ""
    }

    /**
     * "19"/"00"/line → (19, 0)；“半”按 30 分；按行内 上午/下午/晚上 修正 12 小时制。
     */
    private fun clockOf(hStr: String?, mStr: String?, line: String): Pair<Int, Int>? {
        val h = hStr?.trim()?.toIntOrNull() ?: return null
        val mi = when {
            mStr.isNullOrBlank() -> 0
            mStr.contains("半") -> 30
            else -> mStr.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
        if (mi !in 0..59) return null
        var hh = h
        val pm = line.contains("下午") || line.contains("晚上") || line.contains("傍晚") ||
            line.contains("今晚") || line.contains("夜里") || line.contains("夜间") ||
            line.contains("午后")
        val noon = line.contains("中午")
        val am = line.contains("上午") || line.contains("早上") || line.contains("清晨") ||
            line.contains("凌晨") || line.contains("明早")
        when {
            pm && hh in 1..11 -> hh += 12
            noon && hh in 1..10 -> hh += 12
            am && hh == 12 -> hh = 0
        }
        if (hh !in 0..23) return null
        return hh to mi
    }
}