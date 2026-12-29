package com.vyom.agent.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.vyom.agent.model.HabitItem
import com.vyom.agent.model.TaskItem
import com.vyom.agent.sync.SyncSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class VyomDatabase(context: Context) : SQLiteOpenHelper(context, "vyom.db", null, 3) {

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE habits (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sync_key TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                streak INTEGER DEFAULT 0,
                last_completed_date TEXT,
                reminder_time TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                deleted INTEGER DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sync_key TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                due_label TEXT,
                reminder_time TEXT,
                is_done INTEGER DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                deleted INTEGER DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                command TEXT NOT NULL,
                reply TEXT NOT NULL,
                language TEXT NOT NULL,
                engine TEXT NOT NULL,
                success INTEGER NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val now = System.currentTimeMillis()
            runCatching { db.execSQL("ALTER TABLE habits ADD COLUMN sync_key TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE habits ADD COLUMN updated_at INTEGER DEFAULT $now") }
            runCatching { db.execSQL("ALTER TABLE habits ADD COLUMN deleted INTEGER DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN sync_key TEXT DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN updated_at INTEGER DEFAULT $now") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN deleted INTEGER DEFAULT 0") }

            db.rawQuery("SELECT id FROM habits WHERE sync_key IS NULL OR sync_key = ''", null).use { c ->
                while (c.moveToNext()) {
                    db.update(
                        "habits",
                        ContentValues().apply { put("sync_key", UUID.randomUUID().toString()) },
                        "id = ?",
                        arrayOf(c.getLong(0).toString())
                    )
                }
            }
            db.rawQuery("SELECT id FROM tasks WHERE sync_key IS NULL OR sync_key = ''", null).use { c ->
                while (c.moveToNext()) {
                    db.update(
                        "tasks",
                        ContentValues().apply { put("sync_key", UUID.randomUUID().toString()) },
                        "id = ?",
                        arrayOf(c.getLong(0).toString())
                    )
                }
            }
        }
        if (oldVersion < 3) {
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN reminder_time TEXT") }
        }
    }

    private fun today(): String = dayFmt.format(Date())

    // --- Habits ---

    fun findHabitByTitle(title: String): HabitItem? {
        val norm = title.lowercase().trim()
        return getHabits().firstOrNull { it.title.lowercase().trim() == norm }
    }

    fun getHabitById(id: Long): HabitItem? = getHabits().firstOrNull { it.id == id }

    fun addHabit(title: String, reminderTime: String? = null): Long {
        val existing = findHabitByTitle(title)
        if (existing != null) {
            if (!reminderTime.isNullOrBlank() && existing.reminderTime != reminderTime) {
                updateHabitReminder(existing.id, reminderTime)
            }
            return existing.id
        }
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("sync_key", UUID.randomUUID().toString())
            put("title", title.trim())
            put("streak", 0)
            put("reminder_time", reminderTime)
            put("created_at", now)
            put("updated_at", now)
            put("deleted", 0)
        }
        return writableDatabase.insert("habits", null, values)
    }

    fun updateHabitReminder(id: Long, reminderTime: String?) {
        val values = ContentValues().apply {
            put("reminder_time", reminderTime)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("habits", values, "id = ?", arrayOf(id.toString()))
    }

    fun getHabits(): List<HabitItem> = queryHabits(includeDeleted = false)

    fun getAllHabitsForSync(): List<HabitItem> = queryHabits(includeDeleted = true)

    private fun queryHabits(includeDeleted: Boolean): List<HabitItem> {
        val t = today()
        val where = if (includeDeleted) "" else "WHERE deleted = 0"
        val list = mutableListOf<HabitItem>()
        readableDatabase.rawQuery(
            "SELECT id, sync_key, title, streak, last_completed_date, reminder_time, updated_at, deleted FROM habits $where ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val last = c.getString(4)
                list.add(
                    HabitItem(
                        id = c.getLong(0),
                        syncKey = c.getString(1).orEmpty(),
                        title = c.getString(2),
                        streak = c.getInt(3),
                        completedToday = last == t,
                        reminderTime = c.getString(5),
                        lastCompletedDate = last,
                        updatedAt = c.getLong(6),
                        deleted = c.getInt(7) == 1
                    )
                )
            }
        }
        return list
    }

    fun toggleHabit(id: Long): HabitItem? {
        val habit = getHabits().find { it.id == id } ?: return null
        val newDate = if (habit.completedToday) null else today()
        val newStreak = if (habit.completedToday) (habit.streak - 1).coerceAtLeast(0) else habit.streak + 1
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("last_completed_date", newDate)
            put("streak", newStreak)
            put("updated_at", now)
        }
        writableDatabase.update("habits", values, "id = ?", arrayOf(id.toString()))
        return habit.copy(completedToday = !habit.completedToday, streak = newStreak, lastCompletedDate = newDate, updatedAt = now)
    }

    fun completeHabitByName(query: String): HabitItem? {
        val q = query.lowercase().trim()
        val target = getHabits().firstOrNull { it.title.lowercase().contains(q) } ?: return null
        if (target.completedToday) return target
        return toggleHabit(target.id)
    }

    fun deleteHabit(id: Long) {
        val values = ContentValues().apply {
            put("deleted", 1)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("habits", values, "id = ?", arrayOf(id.toString()))
    }

    // --- Tasks ---

    fun findTaskByTitle(title: String): TaskItem? {
        val norm = title.lowercase().trim()
        return getTasks().firstOrNull { !it.isDone && it.title.lowercase().trim() == norm }
    }

    fun getTaskById(id: Long): TaskItem? = getTasks().firstOrNull { it.id == id }

    fun addTask(title: String, dueLabel: String? = null, reminderTime: String? = null): Long {
        val existing = findTaskByTitle(title)
        if (existing != null) {
            if (!reminderTime.isNullOrBlank() && existing.reminderTime != reminderTime) {
                updateTaskReminder(existing.id, reminderTime)
            }
            return existing.id
        }
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("sync_key", UUID.randomUUID().toString())
            put("title", title.trim())
            put("due_label", dueLabel)
            put("reminder_time", reminderTime)
            put("is_done", 0)
            put("created_at", now)
            put("updated_at", now)
            put("deleted", 0)
        }
        return writableDatabase.insert("tasks", null, values)
    }

    fun updateTaskReminder(id: Long, reminderTime: String?) {
        val values = ContentValues().apply {
            put("reminder_time", reminderTime)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("tasks", values, "id = ?", arrayOf(id.toString()))
    }

    fun getTasks(): List<TaskItem> = queryTasks(includeDeleted = false)

    fun getAllTasksForSync(): List<TaskItem> = queryTasks(includeDeleted = true)

    private fun queryTasks(includeDeleted: Boolean): List<TaskItem> {
        val where = if (includeDeleted) "" else "WHERE deleted = 0"
        val list = mutableListOf<TaskItem>()
        readableDatabase.rawQuery(
            "SELECT id, sync_key, title, due_label, is_done, updated_at, deleted, reminder_time FROM tasks $where ORDER BY is_done ASC, id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    TaskItem(
                        id = c.getLong(0),
                        syncKey = c.getString(1).orEmpty(),
                        title = c.getString(2),
                        dueLabel = c.getString(3),
                        isDone = c.getInt(4) == 1,
                        updatedAt = c.getLong(5),
                        deleted = c.getInt(6) == 1,
                        reminderTime = c.getString(7)
                    )
                )
            }
        }
        return list
    }

    fun toggleTask(id: Long): TaskItem? {
        val task = getTasks().find { it.id == id } ?: return null
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("is_done", if (task.isDone) 0 else 1)
            put("updated_at", now)
        }
        writableDatabase.update("tasks", values, "id = ?", arrayOf(id.toString()))
        return task.copy(isDone = !task.isDone, updatedAt = now)
    }

    fun completeTaskByName(query: String): TaskItem? {
        val q = query.lowercase().trim()
        val target = getTasks().firstOrNull { !it.isDone && it.title.lowercase().contains(q) }
            ?: getTasks().firstOrNull { it.title.lowercase().contains(q) }
            ?: return null
        val now = System.currentTimeMillis()
        if (!target.isDone) {
            writableDatabase.update(
                "tasks",
                ContentValues().apply {
                    put("is_done", 1)
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(target.id.toString())
            )
        }
        return target.copy(isDone = true, updatedAt = now)
    }

    fun deleteTaskByName(query: String): TaskItem? {
        val q = query.lowercase().trim()
        val target = getTasks().firstOrNull { it.title.lowercase().contains(q) } ?: return null
        deleteTask(target.id)
        return target
    }

    fun deleteTask(id: Long) {
        val values = ContentValues().apply {
            put("deleted", 1)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("tasks", values, "id = ?", arrayOf(id.toString()))
    }

    // --- Two-Way Cloud Merge (Last-Write-Wins by updatedAt) ---

    fun mergeSyncSnapshot(remote: SyncSnapshot): Pair<Int, Int> {
        val db = writableDatabase
        var hMerged = 0
        var tMerged = 0

        val localHabits = getAllHabitsForSync().associateBy { it.syncKey }
        remote.habits.forEach { rh ->
            val local = localHabits[rh.syncKey]
            if (local == null) {
                db.insert("habits", null, ContentValues().apply {
                    put("sync_key", rh.syncKey)
                    put("title", rh.title)
                    put("streak", rh.streak)
                    put("last_completed_date", rh.lastCompletedDate)
                    put("reminder_time", rh.reminderTime)
                    put("created_at", if (rh.updatedAt > 0) rh.updatedAt else System.currentTimeMillis())
                    put("updated_at", rh.updatedAt)
                    put("deleted", if (rh.deleted) 1 else 0)
                })
                hMerged++
            } else if (rh.updatedAt > local.updatedAt) {
                db.update("habits", ContentValues().apply {
                    put("title", rh.title)
                    put("streak", rh.streak)
                    put("last_completed_date", rh.lastCompletedDate)
                    put("reminder_time", rh.reminderTime)
                    put("updated_at", rh.updatedAt)
                    put("deleted", if (rh.deleted) 1 else 0)
                }, "sync_key = ?", arrayOf(rh.syncKey))
                hMerged++
            }
        }

        val localTasks = getAllTasksForSync().associateBy { it.syncKey }
        remote.tasks.forEach { rt ->
            val local = localTasks[rt.syncKey]
            if (local == null) {
                db.insert("tasks", null, ContentValues().apply {
                    put("sync_key", rt.syncKey)
                    put("title", rt.title)
                    put("due_label", rt.dueLabel)
                    put("is_done", if (rt.isDone) 1 else 0)
                    put("created_at", if (rt.updatedAt > 0) rt.updatedAt else System.currentTimeMillis())
                    put("updated_at", rt.updatedAt)
                    put("deleted", if (rt.deleted) 1 else 0)
                })
                tMerged++
            } else if (rt.updatedAt > local.updatedAt) {
                db.update("tasks", ContentValues().apply {
                    put("title", rt.title)
                    put("due_label", rt.dueLabel)
                    put("is_done", if (rt.isDone) 1 else 0)
                    put("updated_at", rt.updatedAt)
                    put("deleted", if (rt.deleted) 1 else 0)
                }, "sync_key = ?", arrayOf(rt.syncKey))
                tMerged++
            }
        }

        return hMerged to tMerged
    }

    // --- Command History ---

    fun logCommand(command: String, reply: String, language: String, engine: String, success: Boolean) {
        val values = ContentValues().apply {
            put("command", command)
            put("reply", reply)
            put("language", language)
            put("engine", engine)
            put("success", if (success) 1 else 0)
            put("timestamp", System.currentTimeMillis())
        }
        writableDatabase.insert("history", null, values)
    }
}
