package com.campus.arnav.data

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 课表 / 活动导出成 iCalendar（RFC 5545）文本，手机系统日历可以直接导入。
 *
 * 课程不用 RRULE，而是按周展开成一条条独立事件：部分国产日历对重复规则支持不完整，
 * 展开后导入行为最一致，停课日期也能单独跳过。时间写的是本地浮动时间（不带 TZID），
 * 由导入端按本机时区解释——校内作息本来就是本地钟点，跨时区用户反而更希望照本地时间走。
 */
object IcsExport {

    private const val CRLF = "\r\n"
    private const val PRODID = "-//Kewen Zhijia//Timetable//CN"
    private const val UID_DOMAIN = "campus.arnav"
    private const val MAX_LINE_BYTES = 75
    private const val DEFAULT_MINUTES = 60

    /**
     * 纯函数版本，方便自检直接喂数据。
     *
     * [skips] 是「这一天这门课停课」的集合，元素为 (课程 id, yyyy-MM-dd)。
     */
    fun build(
        courses: List<Course>,
        activities: List<Activity>,
        skips: Set<Pair<Long, String>>
    ): String {
        val sb = StringBuilder()
        sb.append("BEGIN:VCALENDAR").append(CRLF)
        sb.append("VERSION:2.0").append(CRLF)
        sb.append("PRODID:").append(PRODID).append(CRLF)
        sb.append("CALSCALE:GREGORIAN").append(CRLF)

        val stamp = utcStamp()
        appendCourseEvents(sb, courses, skips, stamp)
        for (a in activities) appendActivityEvent(sb, a, stamp)

        sb.append("END:VCALENDAR").append(CRLF)
        return sb.toString()
    }

    /** 从本机库读课表、活动与停课记录，再交给 [build]。 */
    fun buildFromDb(ctx: Context): String {
        val courses = CourseStore.courses(ctx)
        val activities = CourseStore.activities(ctx)

        // 先算出所有会出现的日期，再逐日查停课，避免每门课每周都查一次库
        val dates = LinkedHashSet<String>()
        val total = ScheduleLogic.totalWeeks()
        for (c in courses) {
            for (w in 1..total) {
                if (ScheduleLogic.weekMatches(c.weeks, w)) dates.add(ScheduleLogic.dateOf(w, c.weekday))
            }
        }
        val skips = LinkedHashSet<Pair<Long, String>>()
        for (date in dates) {
            for (id in CourseStore.skipsFor(ctx, date)) skips.add(id to date)
        }
        return build(courses, activities, skips)
    }

    /** 导出文件名，带时间戳，重复导出不会互相覆盖。 */
    fun fileName(): String =
        "科文智嘉课表-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".ics"

    // ---- 事件 ----

    private fun appendCourseEvents(
        sb: StringBuilder,
        courses: List<Course>,
        skips: Set<Pair<Long, String>>,
        stamp: String
    ) {
        val total = ScheduleLogic.totalWeeks()
        for (c in courses) {
            for (w in 1..total) {
                if (!ScheduleLogic.weekMatches(c.weeks, w)) continue
                val date = ScheduleLogic.dateOf(w, c.weekday)
                if (skips.contains(c.id to date)) continue

                val start = ScheduleLogic.periodTime(c.startPeriod, date).substringBefore("-")
                val end = ScheduleLogic.periodTime(c.endPeriod, date).substringAfter("-")
                if (start.isBlank() || end.isBlank()) continue

                appendEvent(
                    sb = sb,
                    uid = "course-${c.id}-w$w-$date@$UID_DOMAIN",
                    stamp = stamp,
                    startLine = "DTSTART:" + icsDateTime(date, start),
                    endLine = "DTEND:" + icsDateTime(date, end),
                    summary = courseSummary(c),
                    location = c.location,
                    description = courseDescription(c),
                    alarmText = "上课提醒"
                )
            }
        }
    }

    private fun appendActivityEvent(sb: StringBuilder, a: Activity, stamp: String) {
        val date = if (ScheduleLogic.parseDate(a.date) != null) a.date else return
        val start = ScheduleLogic.normalizeClock(a.startTime)
        val end = ScheduleLogic.normalizeClock(a.endTime)
        val alarm = "活动提醒"

        if (start == null && end == null) {
            // 没有钟点：整天空事件，DTEND 用次日（RFC 要求 VALUE=DATE 的结束日独占）
            appendEvent(
                sb = sb,
                uid = "activity-${a.id}@$UID_DOMAIN",
                stamp = stamp,
                startLine = "DTSTART;VALUE=DATE:" + date.replace("-", ""),
                endLine = "DTEND;VALUE=DATE:" + shiftDate(date, 1).replace("-", ""),
                summary = a.title,
                location = a.location,
                description = a.note,
                alarmText = alarm
            )
            return
        }

        val (startDate, startClock) = when {
            start != null -> date to start!!
            else -> addMinutes(date, end!!, -DEFAULT_MINUTES)
        }
        val (endDate, endClock) = when {
            end != null -> {
                // 结束时间早于开始时间时视为跨到次日
                if (start != null && end < start) addMinutes(date, end, 24 * 60) else date to end
            }
            else -> addMinutes(startDate, startClock, DEFAULT_MINUTES)
        }

        appendEvent(
            sb = sb,
            uid = "activity-${a.id}@$UID_DOMAIN",
            stamp = stamp,
            startLine = "DTSTART:" + icsDateTime(startDate, startClock),
            endLine = "DTEND:" + icsDateTime(endDate, endClock),
            summary = a.title,
            location = a.location,
            description = a.note,
            alarmText = alarm
        )
    }

    private fun appendEvent(
        sb: StringBuilder,
        uid: String,
        stamp: String,
        startLine: String,
        endLine: String,
        summary: String,
        location: String,
        description: String,
        alarmText: String
    ) {
        sb.append("BEGIN:VEVENT").append(CRLF)
        appendFolded(sb, "UID:" + uid)
        appendFolded(sb, "DTSTAMP:" + stamp)
        appendFolded(sb, startLine)
        appendFolded(sb, endLine)
        appendFolded(sb, "SUMMARY:" + esc(summary))
        if (location.isNotBlank()) appendFolded(sb, "LOCATION:" + esc(location))
        if (description.isNotBlank()) appendFolded(sb, "DESCRIPTION:" + esc(description))
        appendFolded(sb, "STATUS:CONFIRMED")
        appendFolded(sb, "TRANSP:OPAQUE")
        sb.append("BEGIN:VALARM").append(CRLF)
        appendFolded(sb, "TRIGGER:-PT10M")
        appendFolded(sb, "ACTION:DISPLAY")
        appendFolded(sb, "DESCRIPTION:" + esc(alarmText))
        sb.append("END:VALARM").append(CRLF)
        sb.append("END:VEVENT").append(CRLF)
    }

    private fun courseSummary(c: Course): String {
        // 教师拼进标题方便在日历里一眼认出是哪门，太长就只留课名
        val withTeacher = c.name + "（" + c.teacher + "）"
        return if (c.teacher.isNotBlank() && withTeacher.length <= 30) withTeacher else c.name
    }

    private fun courseDescription(c: Course): String {
        val parts = ArrayList<String>(4)
        if (c.teacher.isNotBlank()) parts.add("教师：" + c.teacher)
        parts.add("周次：" + c.weekText.ifBlank { c.weeks })
        parts.add(
            if (c.periodText.isNotBlank()) c.periodText
            else "第${c.startPeriod}-${c.endPeriod}节"
        )
        if (c.raw.isNotBlank()) parts.add("原文：" + c.raw)
        return parts.joinToString(" / ")
    }

    // ---- 时间 ----

    private fun utcStamp(): String {
        val f = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date())
    }

    /** yyyy-MM-dd + HH:mm → yyyyMMdd'T'HHmmss（本地浮动时间）。 */
    private fun icsDateTime(date: String, clock: String): String =
        date.replace("-", "") + "T" + clock.replace(":", "") + "00"

    /** 在某个日期钟点上加减分钟，返回 (新日期, 新钟点)，跨零点时日期跟着变。 */
    private fun addMinutes(date: String, clock: String, delta: Int): Pair<String, String> {
        var d = date
        var m = ScheduleLogic.toMinutes(clock) + delta
        while (m < 0) {
            m += 24 * 60
            d = shiftDate(d, -1)
        }
        while (m >= 24 * 60) {
            m -= 24 * 60
            d = shiftDate(d, 1)
        }
        return d to ScheduleLogic.fromMinutes(m)
    }

    private fun shiftDate(date: String, days: Int): String {
        val d = ScheduleLogic.parseDate(date) ?: return date
        val c = Calendar.getInstance()
        c.time = d
        c.add(Calendar.DAY_OF_YEAR, days)
        return ScheduleLogic.formatDate(c.time)
    }

    // ---- 输出格式 ----

    /** iCalendar 文本转义：反斜杠、分号、逗号、换行都要转。 */
    private fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when (ch) {
                '\\' -> sb.append("\\\\")
                ';' -> sb.append("\\;")
                ',' -> sb.append("\\,")
                '\r' -> Unit
                '\n' -> sb.append("\\n")
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    /** 按 UTF-8 字节折叠到 75 字节以内，续行以单个空格开头。 */
    private fun appendFolded(sb: StringBuilder, line: String) {
        var i = 0
        var first = true
        while (i < line.length) {
            val limit = if (first) MAX_LINE_BYTES else MAX_LINE_BYTES - 1
            var j = i
            var bytes = 0
            while (j < line.length) {
                val cp = line.codePointAt(j)
                val n = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
                if (bytes + n > limit) break
                bytes += n
                j += Character.charCount(cp)
            }
            if (j == i) j = i + Character.charCount(line.codePointAt(i))
            if (!first) sb.append(' ')
            sb.append(line, i, j).append(CRLF)
            i = j
            first = false
        }
        if (first) sb.append(CRLF)
    }
}