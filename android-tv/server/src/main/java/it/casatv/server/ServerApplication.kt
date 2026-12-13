package it.casatv.server

import it.casatv.server.core.ActivityLog

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import it.casatv.server.core.Prefs
import it.casatv.server.service.RestartReceiver
import org.json.JSONObject
import java.io.File

class ServerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ActivityLog.start(this)
        ActivityLog.event("Server", "Avvio processo · ${BuildConfig.VERSION_NAME}")
        // NanoHTTPD stores multipart uploads in java.io.tmpdir. Android's default
        // temp folder is not always writable, so point it at the app cache.
        val temp = File(cacheDir, "http").apply { mkdirs() }
        System.setProperty("java.io.tmpdir", temp.absolutePath)

        // Install uncaught exception handler for persistent crash reporting & autonomous recovery
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { ActivityLog.failure("Server","Arresto inatteso",throwable,crash = true) }
            Log.e("CasaTV", "Crash non gestito su ${thread.name}: ${throwable.message}", throwable)
            runCatching {
                val rt = Runtime.getRuntime()
                val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
                val heapMaxMb = rt.maxMemory() / (1024 * 1024)
                val crashJson = JSONObject().apply {
                    put("tsMs", System.currentTimeMillis())
                    put("thread", thread.name)
                    put("exception", throwable.javaClass.name)
                    put("message", throwable.message.orEmpty().take(500))
                    put("stackTrace", throwable.stackTraceToString().take(2500))
                    put("heapUsedMb", heapUsedMb)
                    put("heapMaxMb", heapMaxMb)
                    put("appVersion", BuildConfig.VERSION_NAME)
                }
                File(filesDir, "last_crash.json").writeText(crashJson.toString(), Charsets.UTF_8)
            }
            if (Prefs.autoStart(this)) {
                runCatching {
                    val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    if (alarmManager != null) {
                        val intent = Intent(this, RestartReceiver::class.java)
                        val pendingIntent = PendingIntent.getBroadcast(
                            this,
                            997,
                            intent,
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        )
                        val triggerAt = System.currentTimeMillis() + 1500L
                        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
                        if (canExact) {
                            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                        } else {
                            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                        }
                    }
                }
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }
}
