package it.casatv.server.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Independent of catalog locks. Only controlled labels, counters and opaque references belong here. */
object ActivityLog {
    data class Event(val id: Long, val time: Long, val level: String, val area: String, val text: String)
    private const val WEEK = 7L * 24 * 3600 * 1000
    private lateinit var file: File
    private val db by lazy {
        SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            enableWriteAheadLogging()
            execSQL("""CREATE TABLE IF NOT EXISTS events(
                id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, level TEXT NOT NULL,
                area TEXT NOT NULL, message TEXT NOT NULL)""")
            execSQL("CREATE INDEX IF NOT EXISTS event_time ON events(ts)")
            execSQL("CREATE INDEX IF NOT EXISTS event_level ON events(level,id)")
        }
    }
    private val queue = ArrayBlockingQueue<Event>(2048)
    private val progressTimes = LinkedHashMap<String, Long>()
    @Volatile var storageError = false
        private set

    fun start(context: Context) {
        file = File(context.noBackupFilesDir, "server-activity.db")
        val worker = Executors.newSingleThreadScheduledExecutor()
        worker.scheduleWithFixedDelay({
            runCatching { db.delete("events","ts < ?",arrayOf((System.currentTimeMillis()-WEEK).toString())) }
                .onFailure { Log.w("CasaActivity","Prune: ${it.javaClass.simpleName}") }
        }, 0, 15, TimeUnit.MINUTES)
        worker.scheduleWithFixedDelay({ flush() }, 0, 200, TimeUnit.MILLISECONDS)
    }

    @Synchronized private fun flush() {
        if (queue.isEmpty()) return
        val batch = ArrayList<Event>(256)
        queue.drainTo(batch,256)
        runCatching {
            db.beginTransactionNonExclusive()
            try {
                db.compileStatement("INSERT INTO events(ts,level,area,message) VALUES(?,?,?,?)").use { stmt ->
                    for (e in batch) {
                        stmt.bindLong(1,e.time)
                        stmt.bindString(2,e.level)
                        stmt.bindString(3,e.area)
                        stmt.bindString(4,e.text)
                        stmt.execute()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            storageError = false
        }.onFailure {
            if (!storageError) Log.e("CasaActivity", "Write: ${it.javaClass.simpleName}")
            storageError = true
            batch.forEach { queue.offer(it) }
        }
    }

    fun playlistStatus(id: String, status: String, count: Int? = null) {
        val (label,level) = when(status) {
            "ok" -> "Disponibile" to "OK"
            "error" -> "Verifica fallita" to "ERROR"
            "warn" -> "Verifica parziale" to "WARN"
            "importing" -> "In importazione" to "INFO"
            else -> "Stato aggiornato" to "INFO"
        }
        event("Playlist","$label ${ref(id)}" + (count?.let { " · $it canali" } ?: ""),level)
    }

    fun event(area: String, text: String, level: String = "INFO") {
        val entry = Event(0,System.currentTimeMillis(),level,area,text.take(380))
        if (!queue.offer(entry)) {
            flush()
            if (!queue.offer(entry)) Log.e("CasaActivity","Storage unavailable, queue full")
        }
    }

    fun progress(area: String, key: String, text: String) {
        val now = SystemClock.elapsedRealtime()
        synchronized(progressTimes) {
            val token = "$area/$key"
            if (now - (progressTimes[token] ?: -5000L) < 5000L) return
            if (progressTimes.size >= 512) progressTimes.remove(progressTimes.keys.first())
            progressTimes[token] = now
        }
        event(area,text)
    }

    // Never persist exception messages, HTTP payloads, names, playlist URLs or PINs.
    fun ref(id: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
        return buildString(11) {
            append('#')
            val hex = "0123456789abcdef"
            for (i in 0..4) {
                val byte = digest[i].toInt() and 255
                append(hex[byte shr 4])
                append(hex[byte and 15])
            }
        }
    }

    fun failure(area: String, action: String, e: Throwable, crash: Boolean = false) {
        val source = e.stackTrace.firstOrNull { it.className.startsWith("it.casatv.server.") }
        val where = if (source == null) "" else " · ${source.fileName}:${source.lineNumber}"
        val reason = Regex("""\b(?:HTTP [1-5]\d\d|SQLITE_[A-Z_]+)\b""").find(e.message.orEmpty())?.value.orEmpty()
        event(area,"$action · ${e.javaClass.simpleName} $reason$where","ERROR")
        if (crash) flush()
    }

    inline fun <T> trace(area: String, action: String, block: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        event(area,"Inizio · $action")
        try {
            val result = block()
            event(area,"Fine · $action · ${SystemClock.elapsedRealtime()-start} ms","OK")
            return result
        } catch (e: Throwable) {
            failure(area,action,e)
            throw e
        }
    }

    fun page(before: Long = 0, errors: Boolean = false, query: String = ""): List<Event> {
        val where = StringBuilder("ts >= ?")
        val args = mutableListOf((System.currentTimeMillis()-WEEK).toString())
        if (before > 0) { where.append(" AND id < ?"); args.add(before.toString()) }
        if (errors) where.append(" AND level='ERROR'")
        if (query.isNotBlank()) {
            where.append(" AND instr(lower(area || ' ' || message),lower(?))>0")
            args.add(query.trim().take(80))
        }
        return db.rawQuery("SELECT id,ts,level,area,message FROM events WHERE $where ORDER BY id DESC LIMIT 100",
            args.toTypedArray()).use { c ->
            buildList { while(c.moveToNext()) add(Event(c.getLong(0),c.getLong(1),c.getString(2),c.getString(3),c.getString(4))) }
        }
    }
}
