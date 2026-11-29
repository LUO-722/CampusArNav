package com.campus.arnav.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class AppDb private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, "zhijia.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE courses(
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                teacher TEXT DEFAULT '',
                location TEXT DEFAULT '',
                weekday INTEGER NOT NULL,
                start_period INTEGER NOT NULL,
                end_period INTEGER NOT NULL,
                weeks TEXT DEFAULT '1-16',
                color INTEGER NOT NULL,
                source TEXT DEFAULT 'manual',
                raw TEXT DEFAULT '',
                period_text TEXT DEFAULT '',
                week_text TEXT DEFAULT ''
            )"""
        )
        createActivitySchema(db)
        db.execSQL(
            """CREATE TABLE course_skips(
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                course_id INTEGER NOT NULL,
                date TEXT NOT NULL,
                UNIQUE(course_id, date)
            )"""
        )
        db.execSQL(
            """CREATE TABLE chats(
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                ts INTEGER NOT NULL,
                sid TEXT DEFAULT ''
            )"""
        )
        createJwTables(db)
        createChatSchema(db)
    }

    /** 教务同步来的考试与成绩；整行原文另存 raw，便于“一字不差”地回看。 */
    private fun createJwTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS exams(
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                course TEXT NOT NULL,
                time TEXT DEFAULT '',
                location TEXT DEFAULT '',
                seat TEXT DEFAULT '',
                raw TEXT DEFAULT ''
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS grades(
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                term TEXT DEFAULT '',
                course TEXT NOT NULL,
                credit TEXT DEFAULT '',
                score TEXT DEFAULT '',
                gpa TEXT DEFAULT '',
                raw TEXT DEFAULT ''
            )"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 → v2：课程单元格原文三列 + 考试/成绩表
        if (oldVersion < 2) {
            runCatching { db.execSQL("ALTER TABLE courses ADD COLUMN raw TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE courses ADD COLUMN period_text TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE courses ADD COLUMN week_text TEXT DEFAULT ''") }
            createJwTables(db)
        }
        // v2 → v3：聊天消息按会话拆分（历史消息全部归入 legacy 会话）
        // 迁移失败不能让用户闪退：吞掉异常，后面 ChatStore 会再调 repairChats 兜一次
        if (oldVersion < 3) runCatching { migrateChatV3(db) }
        // v3 → v4：活动表加「报名起止 / 活动结束日期」三列。老库缺列时 CourseStore 按空串读，
        // 所以这里是尽力而为的 ALTER，失败也不能让用户开不了 App。
        if (oldVersion < 4) runCatching { migrateActivityV4(db) }
    }

    companion object {
        @Volatile
        private var inst: AppDb? = null

        fun get(ctx: Context): AppDb = inst ?: synchronized(this) {
            inst ?: AppDb(ctx).also { inst = it }
        }

        /** 会话表 + sid 索引（v3）。迁移与离线自检共用同一段 DDL，避免两处结构漂移。 */
        internal fun createChatSchema(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS chat_sessions(
                    _id INTEGER PRIMARY KEY AUTOINCREMENT,
                    sid TEXT UNIQUE,
                    title TEXT,
                    created_at INTEGER,
                    updated_at INTEGER
                )"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_chat_sid ON chats(sid)")
        }

        /**
         * 活动表（v4）：报名起止 signup_start/signup_end + 活动结束日期 end_date。
         * 与 onUpgrade 的 ALTER 共用同一段 DDL 说明，避免两处结构漂移。
         */
        internal fun createActivitySchema(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS activities(
                    _id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    date TEXT NOT NULL,
                    start_time TEXT DEFAULT '',
                    end_time TEXT DEFAULT '',
                    location TEXT DEFAULT '',
                    note TEXT DEFAULT '',
                    conflict INTEGER DEFAULT 0,
                    source TEXT DEFAULT 'zhijia',
                    signup_start TEXT DEFAULT '',
                    signup_end TEXT DEFAULT '',
                    end_date TEXT DEFAULT ''
                )"""
            )
        }

        /**
         * v3 → v4 迁移：给老 activities 表补三列。重复执行安全（列已存在时 ALTER 抛错被吞）。
         * 补完再走一遍 [createActivitySchema]，极老的库连表都没有时也能补上。
         */
        internal fun migrateActivityV4(db: SQLiteDatabase) {
            runCatching { db.execSQL("ALTER TABLE activities ADD COLUMN signup_start TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE activities ADD COLUMN signup_end TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE activities ADD COLUMN end_date TEXT DEFAULT ''") }
            createActivitySchema(db)
        }

        /** 聊天表结构修复：老库缺表、缺 sid 列、缺索引时补齐（幂等，失败也不抛）。 */
        fun repairChats(ctx: Context) {
            runCatching {
                val db = get(ctx).writableDatabase
                runCatching { db.execSQL("ALTER TABLE chats ADD COLUMN sid TEXT") }
                runCatching {
                    db.execSQL(
                        """CREATE TABLE IF NOT EXISTS chats(
                            _id INTEGER PRIMARY KEY AUTOINCREMENT,
                            role TEXT NOT NULL,
                            content TEXT NOT NULL,
                            ts INTEGER NOT NULL,
                            sid TEXT DEFAULT ''
                        )"""
                    )
                }
                createChatSchema(db)
                runCatching {
                    db.execSQL("UPDATE chats SET sid='legacy' WHERE sid IS NULL OR sid=''")
                }
            }
        }

        /**
         * v2 → v3 迁移：给老消息加 `sid` 列并统一标成 `legacy`，再按最早/最晚消息时间建一条
         * 「历史记录」会话。重复执行安全（列已存在时 ALTER 会被吞掉，INSERT 用 OR IGNORE）。
         */
        internal fun migrateChatV3(db: SQLiteDatabase) {
            runCatching { db.execSQL("ALTER TABLE chats ADD COLUMN sid TEXT") }
            db.execSQL("UPDATE chats SET sid='legacy' WHERE sid IS NULL OR sid=''")
            createChatSchema(db)
            val now = System.currentTimeMillis()
            var first = now
            var last = now
            var count = 0
            db.rawQuery("SELECT COUNT(*), MIN(ts), MAX(ts) FROM chats WHERE sid='legacy'", null).use { c ->
                if (c.moveToFirst()) {
                    count = c.getInt(0)
                    if (count > 0) {
                        first = c.getLong(1)
                        last = c.getLong(2)
                    }
                }
            }
            if (count > 0) {
                db.execSQL(
                    "INSERT OR IGNORE INTO chat_sessions(sid,title,created_at,updated_at) VALUES('legacy','历史记录',?,?)",
                    arrayOf<Any>(first, last)
                )
            }
        }
    }
}