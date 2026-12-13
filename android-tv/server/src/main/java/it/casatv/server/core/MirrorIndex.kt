package it.casatv.server.core

import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File

/** Disposable index. Only the main DB is authoritative for merges. */
internal class MirrorIndex(private val file: File) : Closeable {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)
    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS mirrors(k TEXT PRIMARY KEY, channel TEXT NOT NULL) WITHOUT ROWID")
        db.execSQL("CREATE TABLE IF NOT EXISTS progress(id INTEGER PRIMARY KEY, lastRow INTEGER NOT NULL)")
    }

    fun cursor(): Long = db.compileStatement("SELECT COALESCE(MAX(lastRow),0) FROM progress")
        .use { it.simpleQueryForLong() }

    fun resolve(firstIds: MutableMap<String, String>) {
        check(file.usableSpace > 10L * 1024 * 1024 * 1024) { "Spazio insufficiente per deduplicare" }
        db.beginTransaction()
        try {
            db.compileStatement("INSERT INTO mirrors VALUES (?,?)").use { insert ->
                firstIds.keys.asSequence().chunked(400).forEach { keys ->
                    val args = keys.joinToString(",") { "?" }
                    val found = HashSet<String>()
                    db.rawQuery("SELECT k,channel FROM mirrors WHERE k IN ($args)", keys.toTypedArray()).use { c ->
                        while (c.moveToNext()) {
                            val key = c.getString(0)
                            found.add(key)
                            firstIds[key] = c.getString(1)
                        }
                    }
                    for (key in keys) {
                        if (key in found) continue
                        insert.bindString(1, key)
                        insert.bindString(2, firstIds.getValue(key))
                        insert.execute()
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // Advance only after the main DB commits. Replaying a batch is safe.
    fun advance(row: Long) = db.execSQL("INSERT OR REPLACE INTO progress VALUES(1,?)", arrayOf(row))
    override fun close() = db.close()
}
