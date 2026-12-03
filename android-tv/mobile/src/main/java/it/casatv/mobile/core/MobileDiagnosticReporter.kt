package it.casatv.mobile.core

import android.content.Context
import android.os.Build
import android.provider.Settings
import it.casatv.mobile.BuildConfig
import it.casatv.mobile.network.CasaServerClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

class MobileDiagnosticReporter private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val client = CasaServerClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueLock = Any()
    private val queue = ArrayDeque<JsonObject>()
    private val throttles = ConcurrentHashMap<String, Long>()
    private val flushMutex = Mutex()
    private var flushJob: Job? = null

    @Volatile
    private var baseUrl: String = ""
    @Volatile
    private var deviceId: String = runCatching {
        Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
    }.getOrNull().orEmpty().ifBlank { "mobile-${Build.MODEL}" }
    @Volatile
    private var deviceName: String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() }
        .joinToString(" ")
        .ifBlank { "CasaTV Mobile" }
    @Volatile
    private var crashChecked = false

    fun configure(serverBaseUrl: String?, devId: String? = null, devName: String? = null) {
        baseUrl = serverBaseUrl.orEmpty().trim()
        if (!devId.isNullOrBlank()) deviceId = devId.trim()
        if (!devName.isNullOrBlank()) deviceName = devName.trim()
        if (baseUrl.isNotEmpty()) {
            if (!crashChecked) {
                crashChecked = true
                scope.launch {
                    reportPendingCrashIfAny()
                }
            }
            scheduleFlush(urgent = false)
        }
    }

    private fun reportPendingCrashIfAny() {
        val f = File(appContext.filesDir, "last_crash.json")
        if (!f.exists()) return
        val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
        runCatching { f.delete() }
        if (raw.isBlank()) return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val ex = obj.optString("exception", "Crash")
        val msg = obj.optString("message", "")
        report(
            code = "CRASH_FATAL",
            severity = "error",
            message = "Crash Mobile recuperato al riavvio: $ex${if (msg.isNotBlank()) " ($msg)" else ""}",
            details = mapOf(
                "thread" to obj.optString("thread"),
                "exception" to ex,
                "message" to msg,
                "stackTrace" to obj.optString("stackTrace"),
                "heapUsedMb" to obj.optLong("heapUsedMb", 0L),
                "heapMaxMb" to obj.optLong("heapMaxMb", 0L),
                "crashedVersion" to obj.optString("appVersion"),
            ),
        )
    }

    fun report(
        code: String,
        severity: String = "warn",
        channelId: String = "",
        channelName: String = "",
        streamUrl: String = "",
        message: String = "",
        details: Map<String, Any?> = emptyMap(),
        throttleMs: Long = 0L,
    ) {
        val now = System.currentTimeMillis()
        if (throttleMs > 0L) {
            val key = "$code|$channelId"
            val prev = throttles[key]
            if (prev != null && now - prev < throttleMs) return
            if (throttles.size > 128) {
                throttles.entries.removeIf { now - it.value > 300_000L }
            }
            throttles[key] = now
        }
        val detailsObj = buildJsonObject {
            for ((k, v) in details) {
                when (v) {
                    null -> put(k, JsonNull)
                    is Boolean -> put(k, JsonPrimitive(v))
                    is Int -> put(k, JsonPrimitive(v))
                    is Long -> put(k, JsonPrimitive(v))
                    is Float -> put(k, JsonPrimitive(v.toDouble()))
                    is Double -> put(k, JsonPrimitive(v))
                    is Number -> put(k, JsonPrimitive(v.toDouble()))
                    else -> put(k, JsonPrimitive(v.toString()))
                }
            }
        }
        val ev = buildJsonObject {
            put("tsMs", now)
            put("source", "mobile")
            put("severity", severity)
            put("code", code)
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("appVersion", BuildConfig.VERSION_NAME)
            put("channelId", channelId.removePrefix("srv_"))
            put("channelName", channelName)
            put("streamUrl", streamUrl)
            put("message", message)
            put("details", detailsObj)
        }
        synchronized(queueLock) {
            while (queue.size >= MAX_QUEUE_SIZE) queue.removeFirst()
            queue.addLast(ev)
        }
        if (baseUrl.isNotEmpty()) {
            scheduleFlush(urgent = severity == "error")
        }
    }

    private fun scheduleFlush(urgent: Boolean) {
        val delayMs = if (urgent) 600L else 4_000L
        synchronized(queueLock) {
            if (urgent) {
                flushJob?.cancel()
                flushJob = null
            } else if (flushJob?.isActive == true) {
                return
            }
            flushJob = scope.launch {
                delay(delayMs)
                flushLocked()
            }
        }
    }

    private suspend fun flushLocked() {
        val targetBase = baseUrl
        if (targetBase.isBlank()) return
        flushMutex.withLock {
            while (true) {
                val batch = synchronized(queueLock) {
                    if (queue.isEmpty()) emptyList()
                    else buildList {
                        repeat(minOf(25, queue.size)) { add(queue.removeFirst()) }
                    }
                }
                if (batch.isEmpty()) break
                val payload = buildJsonObject {
                    put("events", JsonArray(batch))
                }.toString()
                val ok = client.sendDiagnosticEvents(
                    baseUrl = targetBase,
                    eventsPayloadJson = payload,
                    deviceId = deviceId,
                    deviceName = deviceName,
                    appVersion = BuildConfig.VERSION_NAME,
                )
                if (!ok) break
            }
        }
    }

    companion object {
        private const val MAX_QUEUE_SIZE = 60

        @Volatile
        private var instance: MobileDiagnosticReporter? = null

        fun get(context: Context): MobileDiagnosticReporter =
            instance ?: synchronized(this) {
                instance ?: MobileDiagnosticReporter(context).also { instance = it }
            }
    }
}
