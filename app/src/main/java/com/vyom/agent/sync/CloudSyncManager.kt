package com.vyom.agent.sync

import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.model.HabitItem
import com.vyom.agent.model.TaskItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SyncSnapshot(
    val exportedAt: Long,
    val habits: List<HabitItem>,
    val tasks: List<TaskItem>
)

data class SyncOutcome(
    val ok: Boolean,
    val message: String,
    val habitsMerged: Int = 0,
    val tasksMerged: Int = 0
)

/**
 * Portable two-way Cloud Sync & JSON Backup manager.
 * Works with any REST JSON endpoint — including Firebase Realtime Database
 * (e.g. https://<project>.firebaseio.com/vyom.json), Supabase/Cloud Run REST,
 * or local JSON export/import with zero extra SDK bloat.
 */
object CloudSyncCodec {

    fun encode(snapshot: SyncSnapshot): String {
        return JSONObject().apply {
            put("version", 1)
            put("exportedAt", snapshot.exportedAt)
            put("habits", JSONArray().apply {
                snapshot.habits.forEach { h ->
                    put(JSONObject().apply {
                        put("syncKey", h.syncKey)
                        put("title", h.title)
                        put("streak", h.streak)
                        put("lastCompletedDate", h.lastCompletedDate ?: JSONObject.NULL)
                        put("reminderTime", h.reminderTime ?: JSONObject.NULL)
                        put("updatedAt", h.updatedAt)
                        put("deleted", h.deleted)
                    })
                }
            })
            put("tasks", JSONArray().apply {
                snapshot.tasks.forEach { t ->
                    put(JSONObject().apply {
                        put("syncKey", t.syncKey)
                        put("title", t.title)
                        put("dueLabel", t.dueLabel ?: JSONObject.NULL)
                        put("isDone", t.isDone)
                        put("updatedAt", t.updatedAt)
                        put("deleted", t.deleted)
                    })
                }
            })
        }.toString(2)
    }

    fun decode(json: String): SyncSnapshot? = runCatching {
        val root = JSONObject(json)
        val habitsArr = root.optJSONArray("habits") ?: JSONArray()
        val tasksArr = root.optJSONArray("tasks") ?: JSONArray()

        val habits = buildList {
            for (i in 0 until habitsArr.length()) {
                val o = habitsArr.optJSONObject(i) ?: continue
                val key = o.optString("syncKey")
                if (key.isBlank()) continue
                add(
                    HabitItem(
                        id = 0,
                        syncKey = key,
                        title = o.optString("title"),
                        streak = o.optInt("streak", 0),
                        completedToday = false,
                        reminderTime = o.optString("reminderTime").takeIf { it.isNotBlank() && it != "null" },
                        lastCompletedDate = o.optString("lastCompletedDate").takeIf { it.isNotBlank() && it != "null" },
                        updatedAt = o.optLong("updatedAt", 0L),
                        deleted = o.optBoolean("deleted", false)
                    )
                )
            }
        }
        val tasks = buildList {
            for (i in 0 until tasksArr.length()) {
                val o = tasksArr.optJSONObject(i) ?: continue
                val key = o.optString("syncKey")
                if (key.isBlank()) continue
                add(
                    TaskItem(
                        id = 0,
                        syncKey = key,
                        title = o.optString("title"),
                        dueLabel = o.optString("dueLabel").takeIf { it.isNotBlank() && it != "null" },
                        isDone = o.optBoolean("isDone", false),
                        updatedAt = o.optLong("updatedAt", 0L),
                        deleted = o.optBoolean("deleted", false)
                    )
                )
            }
        }
        SyncSnapshot(root.optLong("exportedAt", 0L), habits, tasks)
    }.getOrNull()
}

class CloudSyncManager(
    private val db: VyomDatabase,
    private val prefs: VyomPrefs
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun exportJson(): String {
        val snap = SyncSnapshot(
            exportedAt = System.currentTimeMillis(),
            habits = db.getAllHabitsForSync(),
            tasks = db.getAllTasksForSync()
        )
        return CloudSyncCodec.encode(snap)
    }

    fun importJson(json: String): SyncOutcome {
        val remote = CloudSyncCodec.decode(json)
            ?: return SyncOutcome(false, "Invalid backup JSON format")
        val (hCount, tCount) = db.mergeSyncSnapshot(remote)
        return SyncOutcome(true, "Imported & merged $hCount habit(s), $tCount task(s)", hCount, tCount)
    }

    suspend fun syncNow(): SyncOutcome = withContext(Dispatchers.IO) {
        val baseUrl = prefs.cloudSyncUrl.trim()
        if (baseUrl.isBlank()) {
            return@withContext SyncOutcome(
                false,
                "Add a Cloud Sync URL (e.g. Firebase Realtime DB .json endpoint) in Settings first."
            )
        }

        val resolvedUrl = buildUrl(baseUrl, prefs.cloudAuthToken.trim())

        // 1. Pull remote snapshot if present
        var hMerged = 0
        var tMerged = 0
        val getReq = Request.Builder()
            .url(resolvedUrl)
            .apply {
                if (prefs.cloudAuthToken.isNotBlank() && !isFirebaseAuthQuery(baseUrl)) {
                    header("Authorization", "Bearer ${prefs.cloudAuthToken.trim()}")
                }
            }
            .get()
            .build()

        runCatching {
            client.newCall(getReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty().trim()
                    if (body.isNotEmpty() && body != "null") {
                        CloudSyncCodec.decode(body)?.let { remote ->
                            val merged = db.mergeSyncSnapshot(remote)
                            hMerged = merged.first
                            tMerged = merged.second
                        }
                    }
                }
            }
        }

        // 2. Push merged snapshot back to cloud
        val payload = exportJson()
        val putReq = Request.Builder()
            .url(resolvedUrl)
            .apply {
                if (prefs.cloudAuthToken.isNotBlank() && !isFirebaseAuthQuery(baseUrl)) {
                    header("Authorization", "Bearer ${prefs.cloudAuthToken.trim()}")
                }
            }
            .put(payload.toRequestBody(jsonMedia))
            .build()

        return@withContext runCatching {
            client.newCall(putReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    prefs.lastSyncTimestamp = System.currentTimeMillis()
                    SyncOutcome(
                        true,
                        "Synced! Merged $hMerged habit(s), $tMerged task(s) with cloud.",
                        hMerged,
                        tMerged
                    )
                } else {
                    SyncOutcome(false, "Cloud sync failed (HTTP ${resp.code})")
                }
            }
        }.getOrElse {
            SyncOutcome(false, "Cloud sync error: ${it.message}")
        }
    }

    private fun isFirebaseAuthQuery(url: String): Boolean {
        return url.contains("firebaseio.com") || url.contains("firebasedatabase.app")
    }

    private fun buildUrl(base: String, token: String): String {
        return if (token.isNotBlank() && isFirebaseAuthQuery(base)) {
            val sep = if (base.contains("?")) "&" else "?"
            "${base}${sep}auth=$token"
        } else {
            base
        }
    }
}
