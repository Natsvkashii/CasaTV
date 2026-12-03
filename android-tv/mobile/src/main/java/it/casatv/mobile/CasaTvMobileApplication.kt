package it.casatv.mobile

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.CachePolicy
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class CasaTvMobileApplication : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val rt = Runtime.getRuntime()
                val obj = JSONObject().apply {
                    put("tsMs", System.currentTimeMillis())
                    put("thread", thread.name)
                    put("exception", throwable.javaClass.name)
                    put("message", throwable.message.orEmpty().take(500))
                    put("stackTrace", throwable.stackTraceToString().take(2500))
                    put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    put("heapMaxMb", rt.maxMemory() / (1024 * 1024))
                    put("appVersion", BuildConfig.VERSION_NAME)
                }
                File(filesDir, "last_crash.json").writeText(obj.toString(), Charsets.UTF_8)
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient {
                OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .addInterceptor { chain ->
                        val request = chain.request().newBuilder()
                            .header(
                                "User-Agent",
                                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36 CasaTV-Mobile/1.0",
                            )
                            .header(
                                "Accept",
                                "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8",
                            )
                            .build()
                        chain.proceed(request)
                    }
                    .build()
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(64L * 1024 * 1024)
                    .build()
            }
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            .allowRgb565(true)
            .components {
                add(SvgDecoder.Factory())
            }
            .crossfade(true)
            .build()
}
