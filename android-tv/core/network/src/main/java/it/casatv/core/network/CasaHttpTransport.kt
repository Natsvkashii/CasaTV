package it.casatv.core.network

import it.casatv.core.model.HealthzDto
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

val CasaJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    isLenient = true
}

/** Shared OkHttp transport, JSON codec, URL normalization, and cancellable request helpers. */
object CasaHttpSupport {
    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)
    private val PORT_SUFFIX_REGEX = Regex(":\\d+$")

    fun normalizeBaseUrl(input: String, defaultPort: Int = 8787): String {
        var raw = input.trim()
        require(raw.isNotBlank()) { "Inserisci l’indirizzo del server" }
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            raw = "http://$raw"
        }
        val parsed = raw.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Indirizzo del server non valido")
        val authority = raw.substringAfter("://").substringBefore('/')
        val hasPort = PORT_SUFFIX_REGEX.containsMatchIn(authority)
        val builder = parsed.newBuilder().encodedPath("/")
        if (parsed.scheme == "http" && !hasPort) builder.port(defaultPort)
        return builder.build().toString().trimEnd('/')
    }

    fun apiRoot(hint: String): HttpUrl = normalizeBaseUrl(hint).toHttpUrl()

    fun buildClient(
        connectTimeoutMs: Long = 12_000L,
        readTimeoutMs: Long = 25_000L,
        writeTimeoutMs: Long = 15_000L,
        callTimeoutMs: Long = 40_000L,
        retryOnFailure: Boolean = true,
        followRedirects: Boolean = true,
    ): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(followRedirects)
        .followSslRedirects(followRedirects)
        .retryOnConnectionFailure(retryOnFailure)
        .build()

    suspend inline fun <T> executeCancellable(
        client: OkHttpClient,
        req: Request,
        block: (Response) -> T,
    ): T {
        val call = client.newCall(req)
        val handle = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        return try {
            call.execute().use(block)
        } finally {
            handle?.dispose()
        }
    }

    suspend fun checkHealthz(client: OkHttpClient, baseUrl: String): HealthzDto? = runCatching {
        val req = Request.Builder().url("${baseUrl.trimEnd('/')}/healthz").build()
        executeCancellable(client, req) { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val body = resp.body?.string() ?: return@runCatching null
            CasaJson.decodeFromString<HealthzDto>(body)
        }
    }.getOrNull()
}
