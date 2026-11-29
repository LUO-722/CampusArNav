package com.campus.arnav.data

import android.content.Context

/**
 * 个人资料：学籍信息（姓名/学号/院系/专业/班级/学制/入学日期）+ 宿舍 + 常用目的地。
 *
 * 学籍字段由教务系统同步时自动写入，也可以在「我的」页手动改；
 * 身份证号、家庭住址这类敏感字段不落库、不显示。全部只存本机 SharedPreferences，不上传。
 */
object ProfileStore {

    private const val PREF = "zhijia_profile"

    /** 旧版本可能写过的敏感键。现在没有写入方，只用来清理历史残留。 */
    private val SENSITIVE_KEYS = arrayOf(
        "idCard", "idcard", "id_no", "idNo", "cardNo",
        "address", "homeAddr", "homeAddress", "addr",
        "birthday", "birth", "birthDate", "phone", "mobile", "tel"
    )
    private val ID_NO = Regex("\\d{17}[\\dXx]")
    private const val SCRUBBED = "scrubbed_v1"

    data class Profile(
        val nick: String = "同学",
        val sid: String = "",
        val college: String = "",
        val major: String = "",
        val clazz: String = "",
        val studyLen: String = "",
        val enterDate: String = "",
        val gender: String = "",
        val nation: String = "",
        val dorm: String = ""
    ) {
        /** 头像用的首字：优先昵称首字，没有就用「嘉」。 */
        val initial: String
            get() = nick.trim().firstOrNull()?.toString() ?: "嘉"
    }

    /**
     * 清掉历史版本可能留在本机的敏感值：整个键删掉，普通字段里混进的身份证号打码。
     * 用 [SCRUBBED] 标记只跑一次，由 [get] 惰性触发，不额外增加启动调用点。
     */
    fun scrub(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (sp.getBoolean(SCRUBBED, false)) return
        val ed = sp.edit()
        for (k in SENSITIVE_KEYS) if (sp.contains(k)) ed.remove(k)
        for ((k, v) in sp.all) {
            if (v is String && ID_NO.containsMatchIn(v)) ed.putString(k, ID_NO.replace(v, "***"))
        }
        ed.putBoolean(SCRUBBED, true).apply()
    }

    fun get(ctx: Context): Profile {
        scrub(ctx)
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return Profile(
            nick = sp.getString("nick", "同学") ?: "同学",
            sid = sp.getString("sid", "") ?: "",
            college = sp.getString("college", "") ?: "",
            major = sp.getString("major", "") ?: "",
            clazz = sp.getString("clazz", "") ?: "",
            studyLen = sp.getString("studyLen", "") ?: "",
            enterDate = sp.getString("enterDate", "") ?: "",
            gender = sp.getString("gender", "") ?: "",
            nation = sp.getString("nation", "") ?: "",
            dorm = sp.getString("dorm", "") ?: ""
        )
    }

    fun save(ctx: Context, p: Profile) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("nick", p.nick.trim().ifBlank { "同学" })
            .putString("sid", p.sid.trim())
            .putString("college", p.college.trim())
            .putString("major", p.major.trim())
            .putString("clazz", p.clazz.trim())
            .putString("studyLen", p.studyLen.trim())
            .putString("enterDate", p.enterDate.trim())
            .putString("gender", p.gender.trim())
            .putString("nation", p.nation.trim())
            .putString("dorm", p.dorm.trim())
            .apply()
    }

    /** 把教务系统抓到的学籍信息并进本机资料：教务有值的字段覆盖，空字段保留原值。 */
    fun mergeJwxt(ctx: Context, jw: JwProfile): Profile {
        val old = get(ctx)
        val merged = old.copy(
            nick = jw.name.ifBlank { old.nick },
            sid = jw.sid.ifBlank { old.sid },
            college = jw.college.ifBlank { old.college },
            major = jw.major.ifBlank { old.major },
            clazz = jw.clazz.ifBlank { old.clazz }
        )
        save(ctx, merged)
        return merged
    }

    /** 个人页用的统计：课程数、本周课程数、活动数、知识库篇数、考试/成绩条数。 */
    data class Stats(
        val courseCount: Int,
        val weekCourseCount: Int,
        val activityCount: Int,
        val kbDocs: Int,
        val examCount: Int,
        val gradeCount: Int,
        val currentWeek: Int,
        val totalWeeks: Int,
        val semesterName: String,
        val weekCourses: List<Course>
    )

    fun stats(ctx: Context): Stats {
        val courses = CourseStore.courses(ctx)
        val week = ScheduleLogic.currentWeek()
        val acts = CourseStore.activities(ctx)
        val kb = try {
            com.campus.arnav.kb.KbIndex.docCount(ctx)
        } catch (e: Exception) {
            0
        }
        val exams = try {
            CourseStore.exams(ctx).size
        } catch (e: Exception) {
            0
        }
        val grades = try {
            CourseStore.grades(ctx).size
        } catch (e: Exception) {
            0
        }
        val weekCourses = courses
            .filter { ScheduleLogic.weekMatches(it.weeks, week) }
            .sortedWith(compareBy({ it.weekday }, { it.startPeriod }))
        return Stats(
            courseCount = courses.size,
            weekCourseCount = weekCourses.size,
            activityCount = acts.size,
            kbDocs = kb,
            examCount = exams,
            gradeCount = grades,
            currentWeek = week,
            totalWeeks = ScheduleLogic.totalWeeks(),
            semesterName = ScheduleLogic.semesterName(),
            weekCourses = weekCourses
        )
    }
}