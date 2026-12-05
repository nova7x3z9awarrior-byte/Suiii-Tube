package com.aistudio.newtube.data.network

import android.content.Context
import okhttp3.Cache
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class OkHttpDownloader(context: Context) : Downloader() {

    private val cacheDir = File(context.cacheDir, "http_cache")
    private val cache = Cache(cacheDir, 50L * 1024L * 1024L) // 50 MB HTTP cache

    @Volatile
    var timeoutSeconds: Int = 30
        private set

    @Volatile
    var okHttpClient: OkHttpClient = buildClient(30)
        private set

    private fun buildClient(timeoutSec: Int): OkHttpClient {
        return OkHttpClient.Builder()
            .cache(cache)
            .connectTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .writeTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun updateTimeout(seconds: Int) {
        val clamped = seconds.coerceIn(10, 60)
        if (clamped != timeoutSeconds) {
            timeoutSeconds = clamped
            okHttpClient = okHttpClient.newBuilder()
                .connectTimeout(clamped.toLong(), TimeUnit.SECONDS)
                .readTimeout(clamped.toLong(), TimeUnit.SECONDS)
                .writeTimeout(clamped.toLong(), TimeUnit.SECONDS)
                .build()
        }
    }

    fun clearHttpCache() {
        runCatching { cache.evictAll() }
    }

    fun getCacheSizeBytes(): Long {
        return runCatching { cache.size() }.getOrDefault(0L)
    }

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val url = request.url()
        val method = request.httpMethod()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBody: RequestBody? = when {
            dataToSend != null -> {
                val contentType = headers["Content-Type"]?.firstOrNull()
                    ?: "application/json; charset=utf-8"
                dataToSend.toRequestBody(contentType.toMediaTypeOrNull())
            }
            method.equals("POST", ignoreCase = true) || method.equals("PUT", ignoreCase = true) -> {
                ByteArray(0).toRequestBody(null)
            }
            else -> null
        }

        val okBuilder = okhttp3.Request.Builder()
            .url(url)
            .method(method, requestBody)
            .header("User-Agent", USER_AGENT)

        headers.forEach { (key, values) ->
            if (!key.equals("User-Agent", ignoreCase = true)) {
                values.forEach { value ->
                    okBuilder.addHeader(key, value)
                }
            }
        }

        val okResponse = okHttpClient.newCall(okBuilder.build()).execute()
        if (okResponse.code == 429) {
            okResponse.close()
            throw ReCaptchaException("reCaptcha Challenge requested", url)
        }

        val bodyString = okResponse.body?.string()
        val latestUrl = okResponse.request.url.toString()
        val responseHeaders = okResponse.headers.toMultimap()

        return Response(
            okResponse.code,
            okResponse.message,
            responseHeaders,
            bodyString,
            latestUrl
        )
    }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
