package com.aquib.vpshost

import com.aquib.vpsui.*

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** SQLite browsing and editing for the Monitor app's .db viewer. Every call opens the file, does its work and closes it again. */
object DbTools {
    class Bad(msg: String, val code: Int = 400) : Exception(msg)

    private fun checkFile(f: File) {
        if (!f.isFile) throw Bad("Not a file", 404)
        val head = ByteArray(16)
        val n = f.inputStream().use { it.read(head) }
        if (n < 16 || String(head, 0, 15) != "SQLite format 3") throw Bad("This is not a SQLite database", 415)
    }

    private fun <T> open(f: File, write: Boolean, block: (SQLiteDatabase) -> T): T {
        checkFile(f)
        val db = try { SQLiteDatabase.openDatabase(f.path, null, if (write) SQLiteDatabase.OPEN_READWRITE else SQLiteDatabase.OPEN_READONLY) }
                 catch (e: Exception) { throw Bad("Can't open the database: ${e.message}", 500) }
        try { return block(db) } finally { db.close() }
    }

    private fun q(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    private fun tableNames(db: SQLiteDatabase): List<Pair<String, String>> =
        db.rawQuery("SELECT name, type FROM sqlite_master WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%' ORDER BY type, name", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
        }

    private fun needTable(db: SQLiteDatabase, t: String): Pair<String, String> =
        tableNames(db).firstOrNull { it.first == t } ?: throw Bad("No such table: $t", 404)

    private fun cell(c: Cursor, i: Int): Any = when (c.getType(i)) {
        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
        Cursor.FIELD_TYPE_BLOB -> "[blob ${c.getBlob(i).size} bytes]"
        else -> c.getString(i)
    }

    private fun bind(v: Any?): Any? = if (v == null || v == JSONObject.NULL) null else when (v) { is Int -> v.toLong(); is Boolean -> if (v) 1L else 0L; else -> v }

    /** Tables and views with their row counts. */
    fun tables(f: File): JSONObject = open(f, false) { db ->
        val arr = JSONArray()
        tableNames(db).forEach { (n, type) ->
            val rows = runCatching { db.rawQuery("SELECT COUNT(*) FROM ${q(n)}", null).use { c -> c.moveToFirst(); c.getLong(0) } }.getOrDefault(-1L)
            val cols = JSONArray(); db.rawQuery("PRAGMA table_info(${q(n)})", null).use { c -> while (c.moveToNext()) cols.put(JSONObject().put("name", c.getString(1)).put("type", c.getString(2)).put("pk", c.getInt(5) > 0)) }
            arr.put(JSONObject().put("name", n).put("type", type).put("rows", rows).put("columns", cols))
        }
        JSONObject().put("tables", arr).put("size", f.length())
    }

    /** A page of rows. "rowids" is filled when the table has a rowid, which is what row edits and deletes use. */
    fun rows(f: File, table: String, limit: Int, offset: Int): JSONObject = open(f, false) { db ->
        val (name, type) = needTable(db, table)
        val withRowid = type == "table" && runCatching { db.rawQuery("SELECT rowid FROM ${q(name)} LIMIT 0", null).close(); true }.getOrDefault(false)
        val cols = JSONArray(); val rows = JSONArray(); val ids = JSONArray()
        val sql = if (withRowid) "SELECT rowid AS _rid_, * FROM ${q(name)} LIMIT ? OFFSET ?" else "SELECT * FROM ${q(name)} LIMIT ? OFFSET ?"
        db.rawQuery(sql, arrayOf(limit.toString(), offset.toString())).use { c ->
            val first = if (withRowid) 1 else 0
            for (i in first until c.columnCount) cols.put(c.getColumnName(i))
            while (c.moveToNext()) {
                if (withRowid) ids.put(c.getLong(0))
                val r = JSONArray(); for (i in first until c.columnCount) r.put(cell(c, i)); rows.put(r)
            }
        }
        val total = db.rawQuery("SELECT COUNT(*) FROM ${q(name)}", null).use { it.moveToFirst(); it.getLong(0) }
        JSONObject().put("table", name).put("columns", cols).put("rows", rows).put("rowids", if (withRowid) ids else JSONObject.NULL)
            .put("total", total).put("editable", withRowid).put("offset", offset)
    }

    fun update(f: File, table: String, rowid: Long, values: JSONObject): Unit = open(f, true) { db ->
        needTable(db, table)
        val keys = values.keys().asSequence().toList(); if (keys.isEmpty()) throw Bad("Nothing to change")
        db.execSQL("UPDATE ${q(table)} SET ${keys.joinToString { q(it) + " = ?" }} WHERE rowid = ?", (keys.map { bind(values.get(it)) } + rowid).toTypedArray())
    }

    fun insert(f: File, table: String, values: JSONObject): Long = open(f, true) { db ->
        needTable(db, table)
        val keys = values.keys().asSequence().toList()
        if (keys.isEmpty()) db.compileStatement("INSERT INTO ${q(table)} DEFAULT VALUES").use { it.executeInsert() }
        else db.compileStatement("INSERT INTO ${q(table)} (${keys.joinToString { q(it) }}) VALUES (${keys.joinToString { "?" }})").use { s ->
            keys.forEachIndexed { i, k -> when (val v = bind(values.get(k))) { null -> s.bindNull(i + 1); is Long -> s.bindLong(i + 1, v); is Double -> s.bindDouble(i + 1, v); else -> s.bindString(i + 1, v.toString()) } }
            s.executeInsert()
        }
    }

    fun delete(f: File, table: String, rowid: Long): Unit = open(f, true) { db -> needTable(db, table); db.execSQL("DELETE FROM ${q(table)} WHERE rowid = ?", arrayOf<Any>(rowid)) }

    /** Runs the SQL the user typed. Reads (SELECT, PRAGMA, WITH, EXPLAIN) return rows (max 500); anything else is executed. */
    fun sql(f: File, sql: String): JSONObject {
        val s = sql.trim().trimEnd(';')
        if (s.isEmpty()) throw Bad("Empty query")
        val reads = Regex("^(select|pragma|with|explain)\\b", RegexOption.IGNORE_CASE).containsMatchIn(s)
        return open(f, !reads) { db ->
            if (!reads) { db.execSQL(s); return@open JSONObject().put("ok", true).put("changed", db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getLong(0) }) }
            val cols = JSONArray(); val rows = JSONArray(); var more = false
            db.rawQuery(s, null).use { c ->
                for (i in 0 until c.columnCount) cols.put(c.getColumnName(i))
                while (c.moveToNext()) { if (rows.length() >= 500) { more = true; break }; val r = JSONArray(); for (i in 0 until c.columnCount) r.put(cell(c, i)); rows.put(r) }
            }
            JSONObject().put("columns", cols).put("rows", rows).put("truncated", more)
        }
    }
}
