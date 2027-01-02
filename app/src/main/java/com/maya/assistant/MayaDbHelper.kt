package com.maya.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

class MayaDbHelper(context: Context) : SQLiteOpenHelper(context, "maya_ai.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT, content TEXT, ts INTEGER)")
        db.execSQL("CREATE TABLE memories (id INTEGER PRIMARY KEY AUTOINCREMENT, category TEXT, fact TEXT UNIQUE, ts INTEGER)")
        db.execSQL("CREATE TABLE todos (id INTEGER PRIMARY KEY AUTOINCREMENT, task TEXT, due_at INTEGER, done INTEGER)")
        db.execSQL("CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT, ts INTEGER)")
        db.execSQL("CREATE TABLE face_profile (id INTEGER PRIMARY KEY, owner_name TEXT, vectors_json TEXT, ts INTEGER)")
        db.execSQL("CREATE TABLE visuals (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT, svg TEXT, ts INTEGER)")
        db.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)")
        db.execSQL("INSERT OR IGNORE INTO memories (category, fact, ts) VALUES ('identity', 'Owner ka naam Usama hai.', ${System.currentTimeMillis()})")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldV: Int, newV: Int) {
        if (oldV < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS visuals (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT, svg TEXT, ts INTEGER)")
            db.execSQL("CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT)")
        }
    }

    fun setMeta(k: String, v: String) {
        writableDatabase.insertWithOnConflict("meta", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getMeta(k: String, def: String = ""): String {
        val cur = readableDatabase.rawQuery("SELECT v FROM meta WHERE k = ?", arrayOf(k))
        return cur.use { if (it.moveToFirst()) it.getString(0) else def }
    }

    fun addMessage(role: String, content: String) {
        if (content.isBlank()) return
        writableDatabase.insert("messages", null, ContentValues().apply {
            put("role", role); put("content", content); put("ts", System.currentTimeMillis())
        })
    }

    fun getRecentMessagesJson(limit: Int = 20): JSONArray {
        val arr = JSONArray()
        val cur = readableDatabase.rawQuery("SELECT role, content, ts FROM messages ORDER BY id DESC LIMIT ?", arrayOf(limit.toString()))
        val tmp = mutableListOf<JSONObject>()
        cur.use { while (it.moveToNext()) tmp.add(JSONObject().put("role", it.getString(0)).put("text", it.getString(1)).put("ts", it.getLong(2))) }
        for (item in tmp.reversed()) arr.put(item)
        return arr
    }

    fun clearMessages() { writableDatabase.delete("messages", null, null) }

    fun addMemory(fact: String, category: String = "general"): Boolean {
        val f = fact.trim(); if (f.isBlank()) return false
        val cv = ContentValues().apply { put("category", category); put("fact", f); put("ts", System.currentTimeMillis()) }
        return writableDatabase.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    fun updateMemory(id: Long, newFact: String) {
        writableDatabase.update("memories", ContentValues().apply { put("fact", newFact.trim()) }, "id=?", arrayOf(id.toString()))
    }

    fun deleteMemory(id: Long) { writableDatabase.delete("memories", "id=?", arrayOf(id.toString())) }

    fun getMemoriesJson(): JSONArray {
        val arr = JSONArray()
        val cur = readableDatabase.rawQuery("SELECT id, category, fact FROM memories ORDER BY id DESC", null)
        cur.use { while (it.moveToNext()) arr.put(JSONObject().put("id", it.getLong(0)).put("category", it.getString(1)).put("fact", it.getString(2))) }
        return arr
    }

    fun getMemoriesSummary(): String {
        val sb = StringBuilder()
        val cur = readableDatabase.rawQuery("SELECT fact FROM memories ORDER BY id DESC LIMIT 35", null)
        cur.use { while (it.moveToNext()) sb.append("- ").append(it.getString(0)).append("\n") }
        return sb.toString()
    }

    fun addTodo(task: String, dueAt: Long = 0L): Long {
        return writableDatabase.insert("todos", null, ContentValues().apply {
            put("task", task.trim()); put("due_at", dueAt); put("done", 0)
        })
    }

    fun toggleTodo(id: Long) { writableDatabase.execSQL("UPDATE todos SET done = 1 - done WHERE id = ?", arrayOf(id)) }
    fun deleteTodo(id: Long) { writableDatabase.delete("todos", "id=?", arrayOf(id.toString())) }

    fun getTodosJson(): JSONArray {
        val arr = JSONArray()
        val cur = readableDatabase.rawQuery("SELECT id, task, due_at, done FROM todos ORDER BY id DESC", null)
        cur.use { while (it.moveToNext()) arr.put(JSONObject().put("id", it.getLong(0)).put("task", it.getString(1)).put("due_at", it.getLong(2)).put("done", it.getInt(3) == 1)) }
        return arr
    }

    fun addNote(body: String) {
        writableDatabase.insert("notes", null, ContentValues().apply { put("body", body.trim()); put("ts", System.currentTimeMillis()) })
    }

    fun deleteNote(id: Long) { writableDatabase.delete("notes", "id=?", arrayOf(id.toString())) }

    fun getNotesJson(): JSONArray {
        val arr = JSONArray()
        val cur = readableDatabase.rawQuery("SELECT id, body, ts FROM notes ORDER BY id DESC", null)
        cur.use { while (it.moveToNext()) arr.put(JSONObject().put("id", it.getLong(0)).put("text", it.getString(1)).put("ts", it.getLong(2))) }
        return arr
    }

    fun addVisual(title: String, svg: String): Long {
        return writableDatabase.insert("visuals", null, ContentValues().apply {
            put("title", title.trim()); put("svg", svg); put("ts", System.currentTimeMillis())
        })
    }

    fun deleteVisual(id: Long) { writableDatabase.delete("visuals", "id=?", arrayOf(id.toString())) }

    fun getVisualsJson(): JSONArray {
        val arr = JSONArray()
        val cur = readableDatabase.rawQuery("SELECT id, title, svg, ts FROM visuals ORDER BY id DESC LIMIT 15", null)
        cur.use {
            while (it.moveToNext()) {
                arr.put(JSONObject().put("id", it.getLong(0)).put("title", it.getString(1)).put("svg", it.getString(2)).put("ts", it.getLong(3)))
            }
        }
        return arr
    }

    fun saveFaceProfile(owner: String, vectorsJson: String) {
        writableDatabase.insertWithOnConflict("face_profile", null, ContentValues().apply {
            put("id", 1); put("owner_name", owner); put("vectors_json", vectorsJson); put("ts", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getFaceVectorsJson(): String? {
        val cur = readableDatabase.rawQuery("SELECT vectors_json FROM face_profile WHERE id = 1", null)
        return cur.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    fun clearFaceProfile() { writableDatabase.delete("face_profile", null, null) }

    fun exportBackupJson(): String {
        return JSONObject().apply {
            put("memories", getMemoriesJson())
            put("todos", getTodosJson())
            put("notes", getNotesJson())
        }.toString(2)
    }

    fun importBackupJson(raw: String): Int {
        var cnt = 0
        try {
            val obj = JSONObject(raw)
            obj.optJSONArray("memories")?.let { arr ->
                for (i in 0 until arr.length()) if (addMemory(arr.getJSONObject(i).optString("fact"), arr.getJSONObject(i).optString("category", "backup"))) cnt++
            }
            obj.optJSONArray("notes")?.let { arr ->
                for (i in 0 until arr.length()) { val t = arr.getJSONObject(i).optString("text"); if (t.isNotBlank()) { addNote(t); cnt++ } }
            }
            obj.optJSONArray("todos")?.let { arr ->
                for (i in 0 until arr.length()) { val t = arr.getJSONObject(i).optString("task"); if (t.isNotBlank()) { addTodo(t, arr.getJSONObject(i).optLong("due_at", 0L)); cnt++ } }
            }
        } catch (_: Throwable) {}
        return cnt
    }
}
