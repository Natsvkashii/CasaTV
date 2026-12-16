package it.casatv.server.update

import android.content.Context
import androidx.core.content.FileProvider
import it.casatv.core.updater.GitHubReleaseClient
import it.casatv.core.updater.VersionComparator
import it.casatv.server.BuildConfig
import java.io.File

enum class UpdateFrequency(val days: Long, val labelIt: String, val labelEn: String) {
    DAILY(1L, "Ogni giorno", "Daily"),
    WEEKLY(7L, "Ogni settimana", "Weekly"),
    MONTHLY(30L, "Ogni mese", "Monthly"),
}

data class AvailableUpdate(
    val version: String,
    val downloadUrl: String,
    val notes: String,
)

class GitHubUpdater(private val context: Context) {
    private val prefs = context.getSharedPreferences("casatv_server_updates", Context.MODE_PRIVATE)
    private val releaseClient = GitHubReleaseClient(
        repo = BuildConfig.GITHUB_REPO,
        userAgent = "CasaTV-Server/${BuildConfig.VERSION_NAME}",
    )

    fun getFrequency(): UpdateFrequency {
        val raw = prefs.getString(KEY_FREQ, UpdateFrequency.WEEKLY.name) ?: UpdateFrequency.WEEKLY.name
        return runCatching { UpdateFrequency.valueOf(raw) }.getOrDefault(UpdateFrequency.WEEKLY)
    }

    fun setFrequency(freq: UpdateFrequency) {
        prefs.edit().putString(KEY_FREQ, freq.name).apply()
    }

    fun shouldAutoCheckNow(): Boolean {
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        val intervalMs = getFrequency().days * 24L * 60L * 60L * 1000L
        return System.currentTimeMillis() - last >= intervalMs
    }

    suspend fun checkForUpdate(force: Boolean = false): Result<AvailableUpdate?> = runCatching {
        if (!force && !shouldAutoCheckNow()) return@runCatching null
        val resolved = releaseClient.checkLatest(
            currentVersion = BuildConfig.VERSION_NAME,
            fallbackAssetPrefix = "casatv-server",
            defaultNotes = { ver -> "Nuova versione $ver disponibile su GitHub" },
            inspectRecentList = false,
            onApiChecked = { prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply() },
        ) { assets ->
            assets.firstOrNull {
                it.name.contains("server", ignoreCase = true) && it.name.endsWith(".apk", ignoreCase = true)
            }
        } ?: return@runCatching null
        AvailableUpdate(
            version = resolved.version,
            downloadUrl = resolved.downloadUrl,
            notes = resolved.notes,
        )
    }

    suspend fun downloadAndInstall(url: String, onProgress: (Float) -> Unit): Result<Unit> = runCatching {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(dir, "casatv-server-update.apk")
        releaseClient.downloadApk(url, apkFile, onProgress)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        releaseClient.launchApkInstaller(context, uri)
    }

    companion object {
        private const val KEY_FREQ = "update_frequency"
        private const val KEY_LAST_CHECK = "last_update_check_ms"

        fun isNewerVersion(remote: String, current: String): Boolean =
            VersionComparator.isNewerVersion(remote, current)
    }
}
