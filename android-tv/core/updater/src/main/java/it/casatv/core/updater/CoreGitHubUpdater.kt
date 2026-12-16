package it.casatv.core.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
data class GitHubAsset(
    val name: String = "",
    val browser_download_url: String = "",
)

@Serializable
data class GitHubRelease(
    val tag_name: String = "",
    val name: String = "",
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAsset> = emptyList(),
)

data class ResolvedGitHubUpdate(
    val version: String,
    val downloadUrl: String,
    val notes: String,
)

object VersionComparator {
    /** Compares dotted numeric release tags such as `26.12.040`. */
    fun isNewerVersion(remote: String, current: String): Boolean {
        if (remote.isBlank() || current.isBlank()) return false
        val r = remote.split('.').mapNotNull { it.toIntOrNull() }
        val c = current.split('.').mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }
}

/** Shared GitHub release checker and APK downloader for Server, TV, and Mobile modules. */
class GitHubReleaseClient(
    private val repo: String,
    private val userAgent: String,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    // Dedicated client without callTimeout cap so large APK downloads succeed on slower Wi-Fi links.
    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun fetchGitHubApi(path: String): Pair<Int, String?> {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$repo/$path")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", userAgent)
            .build()
        return apiClient.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string()
        }
    }

    private fun releaseToUpdate(
        release: GitHubRelease,
        currentVersion: String,
        defaultNotes: (String) -> String,
        assetSelector: (List<GitHubAsset>) -> GitHubAsset?,
    ): ResolvedGitHubUpdate? {
        if (release.draft) return null
        val remoteVersion = release.tag_name.trim().removePrefix("v").removePrefix("V")
        if (!VersionComparator.isNewerVersion(remoteVersion, currentVersion)) return null
        val asset = assetSelector(release.assets) ?: return null
        return ResolvedGitHubUpdate(
            version = remoteVersion,
            downloadUrl = asset.browser_download_url,
            notes = release.body.ifBlank { defaultNotes(remoteVersion) },
        )
    }

    suspend fun checkLatest(
        currentVersion: String,
        fallbackAssetPrefix: String,
        defaultNotes: (String) -> String,
        inspectRecentList: Boolean = false,
        onApiChecked: (() -> Unit)? = null,
        assetSelector: (List<GitHubAsset>) -> GitHubAsset?,
    ): ResolvedGitHubUpdate? = withContext(Dispatchers.IO) {
        val (code, body) = fetchGitHubApi("releases/latest")
        onApiChecked?.invoke()

        if (code == 200 && !body.isNullOrBlank()) {
            val release = json.decodeFromString<GitHubRelease>(body)
            val resolved = releaseToUpdate(release, currentVersion, defaultNotes, assetSelector)
            if (resolved != null) return@withContext resolved
            val remoteVersion = release.tag_name.trim().removePrefix("v").removePrefix("V")
            if (!VersionComparator.isNewerVersion(remoteVersion, currentVersion)) {
                return@withContext null
            }
        }

        var listCode = code
        if (inspectRecentList) {
            val (lc, listBody) = fetchGitHubApi("releases?per_page=5")
            listCode = lc
            if (lc == 200 && !listBody.isNullOrBlank()) {
                val releases = json.decodeFromString<List<GitHubRelease>>(listBody)
                for (release in releases) {
                    val resolved = releaseToUpdate(release, currentVersion, defaultNotes, assetSelector)
                    if (resolved != null) return@withContext resolved
                }
                return@withContext null
            }
        }

        if (code == 404 && (!inspectRecentList || listCode == 404)) return@withContext null

        val webReq = Request.Builder()
            .url("https://github.com/$repo/releases/latest")
            .header("User-Agent", userAgent)
            .build()
        val finalUrl = apiClient.newCall(webReq).execute().use { resp ->
            if (!resp.isSuccessful) error("GitHub HTTP $code")
            resp.request.url.toString()
        }
        val tag = finalUrl.substringAfter("/releases/tag/", "").substringBefore('?').trim()
        if (tag.isBlank()) return@withContext null
        val remoteVersion = tag.removePrefix("v").removePrefix("V")
        if (!VersionComparator.isNewerVersion(remoteVersion, currentVersion)) {
            return@withContext null
        }
        ResolvedGitHubUpdate(
            version = remoteVersion,
            downloadUrl = "https://github.com/$repo/releases/download/$tag/$fallbackAssetPrefix-$tag.apk",
            notes = defaultNotes(remoteVersion),
        )
    }

    suspend fun downloadApk(
        url: String,
        destination: File,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        destination.parentFile?.mkdirs()
        if (destination.exists()) destination.delete()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .build()
        downloadClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Download fallito (HTTP ${resp.code})")
            val body = resp.body ?: error("Corpo vuoto")
            val total = body.contentLength()
            body.byteStream().use { input ->
                destination.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    var read: Int
                    var downloaded = 0L
                    while (input.read(buf).also { read = it } != -1) {
                        output.write(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            onProgress((downloaded.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        onProgress(1f)
    }

    fun launchApkInstaller(context: Context, apkUri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
