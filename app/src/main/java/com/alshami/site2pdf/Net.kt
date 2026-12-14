package com.alshami.site2pdf

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** كوكيز مشتركة مع متصفح التطبيق: ما يجتازه المستخدم من «أنا إنسان» في المتصفح يصلح للتنزيل أيضاً */
object WebCookies : CookieJar {
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val cm = CookieManager.getInstance()
        cookies.forEach { cm.setCookie(url.toString(), it.toString()) }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val raw = CookieManager.getInstance().getCookie(url.toString()) ?: return emptyList()
        return raw.split(";").mapNotNull { Cookie.parse(url, it.trim()) }
    }
}

object Net {
    @Volatile var webUA: String = UA

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(WebCookies)
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** للمواقع ذات الشهادات المنتهية (خيار «تجاهل أخطاء SSL» فقط) */
    val insecure: OkHttpClient by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
        client.newBuilder().sslSocketFactory(ssl.socketFactory, tm).hostnameVerifier { _, _ -> true }.build()
    }

    fun req(url: String): Request = Request.Builder().url(url)
        .header("User-Agent", webUA).header("Accept-Language", "ar,en;q=0.8").build()

    fun get(url: String, insecureSsl: Boolean = false, timeoutSec: Long = 25): Response {
        val c = (if (insecureSsl) insecure else client).newBuilder().callTimeout(timeoutSec, TimeUnit.SECONDS).build()
        return c.newCall(req(url)).execute()
    }

    /** يجلب نص صفحة: (status, contentType, finalUrl, body) */
    fun text(url: String, insecureSsl: Boolean = false, timeoutSec: Long = 25): Page {
        get(url, insecureSsl, timeoutSec).use { r ->
            val ct = r.header("Content-Type") ?: ""
            val body = if (ct.contains("html") || ct.contains("xml") || ct.contains("json") || ct.contains("text")) r.body?.string() ?: "" else ""
            return Page(r.code, ct.lowercase(), r.request.url.toString(), body)
        }
    }
}

data class Page(val status: Int, val contentType: String, val url: String, val body: String)
