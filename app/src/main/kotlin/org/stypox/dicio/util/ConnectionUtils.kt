package org.stypox.dicio.util

import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder

object ConnectionUtils {
    private const val FALLBACK_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:153.0) Gecko/20100101 Firefox/153.0"
    val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("User-Agent", getUserAgent())
                .build()
            chain.proceed(request)
        }
        .build()

    private fun getUserAgent(): String = System.getProperty("http.agent") ?: FALLBACK_USER_AGENT

    private fun buildRequest(url: String, headers: Map<String, String?>): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) ->
            if (value != null) {
                builder.header(name, value)
            }
        }
        return builder.build()
    }

    @Throws(IOException::class)
    fun getPageResponse(
        url: String,
        headers: Map<String, String?>
    ): Response {
        val request = buildRequest(url, headers)
        return client.newCall(request).execute()
    }

    @Throws(IOException::class)
    fun getPage(
        url: String,
        headers: Map<String, String?>
    ): String {
        val request = buildRequest(url, headers)
        client.newCall(request).execute().use { response ->
            return (response.body.string())
        }
    }

    @Throws(IOException::class)
    fun getPage(url: String): String {
        return getPage(url, emptyMap())
    }

    @Throws(IOException::class, JSONException::class)
    fun getPageJson(url: String): JSONObject {
        return JSONObject(getPage(url))
    }

    /**
     * Encodes [s] as `application/x-www-form-urlencoded` so that it can be used as a parameter in
     * URL query strings. Note: space will be encoded as `+` which makes sense for URL query strings
     * but not for the URL path, in that case use [percentEncode] instead.
     */
    fun urlEncode(s: String): String {
        return URLEncoder.encode(s, "utf8")
    }

    /**
     * Decodes [s] from `application/x-www-form-urlencoded`.
     */
    fun urlDecode(s: String): String {
        return URLDecoder.decode(s, "utf8")
    }

    /**
     * Percent-encodes [s] so that it can be used in a URL path. Note: space will be encoded as
     * `%20`.
     */
    fun percentEncode(s: String): String {
        return Uri.encode(s)
    }

    /**
     * Percent-decodes [s].
     */
    fun percentDecode(s: String): String {
        return Uri.decode(s)
    }

    fun Response.isPlainText(): Boolean =
        header("Content-Type")?.lowercase()?.startsWith("text/plain") ?: false
}
