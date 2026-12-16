package it.casatv.tv.update

import android.content.Context
import it.casatv.core.updater.GitHubAsset
import it.casatv.core.updater.GitHubReleaseClient
import it.casatv.core.updater.VersionComparator
import it.casatv.tv.BuildConfig
import it.casatv.tv.data.UpdateInfo
import java.io.File

enum class TvUpdateFrequency(val days: Long, val label: String) {
    DAILY(1L, "Ogni giorno"),
    WEEKLY(7L, "Ogni settimana"),
    MONTHLY(30L, "Ogni mese"),
}

class GitHubUpdater(context: Context) {
    private val prefs = context.getSharedPreferences("casatv_tv_updates", Context.MODE_PRIVATE)
    private val releaseClient = GitHubReleaseClient(
        repo = BuildConfig.GITHUB_REPO,
        userAgent = "CasaTV-TV/${BuildConfig.VERSION_NAME}",
    )

    fun getFrequency(): TvUpdateFrequency {
        val raw = prefs.getString(KEY_FREQ, TvUpdateFrequency.WEEKLY.name) ?: TvUpdateFrequency.WEEKLY.name
        return runCatching { TvUpdateFrequency.valueOf(raw) }.getOrDefault(TvUpdateFrequency.WEEKLY)
    }

    fun setFrequency(freq: TvUpdateFrequency) {
        prefs.edit().putString(KEY_FREQ, freq.name).apply()
    }

    fun shouldAutoCheckNow(): Boolean {
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        val intervalMs = getFrequency().days * 24L * 60L * 60L * 1000L
        return System.currentTimeMillis() - last >= intervalMs
    }

    private fun pickTvAsset(assets: List<GitHubAsset>): GitHubAsset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        return apks.firstOrNull {
            it.name.contains("casatv-android-tv", ignoreCase = true) ||
                it.name.contains("casatv-tv", ignoreCase = true)
        } ?: apks.firstOrNull {
            it.name.contains("tv", ignoreCase = true) &&
                !it.name.contains("mobile", ignoreCase = true) &&
                !it.name.contains("server", ignoreCase = true)
        } ?: apks.firstOrNull {
            !it.name.contains("mobile", ignoreCase = true) &&
                !it.name.contains("server", ignoreCase = true)
        }
    }

    suspend fun checkForUpdate(force: Boolean = false): UpdateInfo? {
        if (!force && !shouldAutoCheckNow()) return null
        return runCatching {
            val resolved = releaseClient.checkLatest(
                currentVersion = BuildConfig.VERSION_NAME,
                fallbackAssetPrefix = "casatv-android-tv",
                defaultNotes = { ver -> "Aggiornamento CasaTV TV v$ver da GitHub" },
                inspectRecentList = true,
                onApiChecked = { prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply() },
                assetSelector = ::pickTvAsset,
            ) ?: return@runCatching null
            UpdateInfo(
                latest = resolved.version,
                current = BuildConfig.VERSION_NAME,
                updateAvailable = true,
                downloadUrl = resolved.downloadUrl,
                changelog = resolved.notes,
            )
        }.getOrNull()
    }

    suspend fun downloadApk(
        url: String,
        destination: File,
        onProgress: (Float) -> Unit,
    ) = releaseClient.downloadApk(url, destination, onProgress)

    companion object {
        private const val KEY_FREQ = "update_frequency"
        private const val KEY_LAST_CHECK = "last_update_check_ms"

        fun isNewerVersion(remote: String, current: String): Boolean =
            VersionComparator.isNewerVersion(remote, current)
    }
}
