package com.alshami.site2pdf

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.print.PdfPrinter
import android.print.PrintAttributes
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

/** متصفح العمل: يفتح صفحات المواقع، ينظفها، ويطبعها PDF. يظهر للمستخدم عند الحاجة لتحقق «أنا إنسان». */
object Renderer {
    lateinit var web: WebView
    var onShow: ((Boolean, String) -> Unit)? = null
    val lock = Mutex()
    @Volatile var owner: Job? = null

    @Volatile var blockAds = false
    @Volatile var blockImages = false
    private var pageDone: CompletableDeferred<Boolean>? = null
    private val pageJs: String by lazy { Store.app.assets.open("js/page.js").bufferedReader().readText() }
    private val empty get() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    @SuppressLint("SetJavaScriptEnabled")
    fun attach(w: WebView) {
        web = w
        with(w.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        Net.webUA = w.settings.userAgentString
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) { pageDone?.complete(true) }
            override fun onReceivedError(view: WebView?, req: WebResourceRequest?, err: WebResourceError?) {
                if (req?.isForMainFrame == true) pageDone?.complete(false)
            }
            override fun shouldInterceptRequest(view: WebView?, req: WebResourceRequest?): WebResourceResponse? {
                val u = req?.url?.toString()?.lowercase() ?: return null
                if (req.isForMainFrame) return null
                if (blockAds && AD_HOSTS.any { u.contains(it) }) return empty
                if (blockImages && Regex("\\.(jpe?g|png|gif|webp|svg|bmp|mp4|webm)(\\?|$)").containsMatchIn(u)) return empty
                return null
            }
            override fun shouldOverrideUrlLoading(view: WebView?, req: WebResourceRequest?): Boolean = false
        }
        w.setDownloadListener { _, _, _, _, _ -> pageDone?.complete(false) }
    }

    /** ينتظر تحرر المتصفح ويكتب ذلك في السجل */
    suspend fun acquire(job: Job): Boolean {
        if (lock.tryLock()) { owner = job; return true }
        job.log("⏳ متصفح التطبيق مشغول بعمل سابق على «${owner?.project ?: "عمل آخر"}» — أنتظر انتهاءه (أو أوقفه من تبويبه)...")
        while (!job.stop) {
            if (lock.tryLock()) { owner = job; job.log("▶ تحرر المتصفح — بدء العمل"); return true }
            delay(700)
        }
        return false
    }

    fun release() {
        owner = null
        setDesktop(false)
        if (lock.isLocked) try { lock.unlock() } catch (e: Exception) {}
        show(false)
    }

    fun show(v: Boolean, msg: String = "") { onShow?.invoke(v, msg) }

    private suspend fun <T> ui(block: () -> T): T = withContext(Dispatchers.Main) { block() }

    suspend fun load(url: String, timeoutMs: Long = 45000): Boolean {
        val d = CompletableDeferred<Boolean>()
        ui { pageDone = d; web.stopLoading(); web.loadUrl(url) }
        val ok = withTimeoutOrNull(timeoutMs) { d.await() }
        delay(1200)
        return ok ?: true // انتهت المهلة: نكمل بما تم تحميله
    }

    suspend fun loadHtml(html: String) {
        val d = CompletableDeferred<Boolean>()
        ui { pageDone = d; web.loadDataWithBaseURL("https://local.site2pdf/", html, "text/html", "utf-8", null) }
        withTimeoutOrNull(20000) { d.await() }
        delay(400)
    }

    /** ينفذ JavaScript ويرجع النتيجة كنص JSON */
    suspend fun evalRaw(js: String): String = suspendCancellableCoroutine { c ->
        web.post { web.evaluateJavascript(js) { r -> if (c.isActive) c.resume(r ?: "null") } }
    }

    suspend fun eval(js: String): Any? = try { JSONTokener(evalRaw(js)).nextValue() } catch (e: Exception) { null }

    suspend fun inject() { evalRaw(pageJs) }

    suspend fun title(): String = ui { web.title ?: "" }
    suspend fun currentUrl(): String = ui { web.url ?: "" }

    suspend fun html(): String = (eval("document.documentElement.outerHTML") as? String) ?: ""

    suspend fun links(): List<String> {
        inject()
        val a = eval("window.__s2p.links()") as? JSONArray ?: return emptyList()
        return (0 until a.length()).map { a.optString(it) }
    }

    suspend fun isChallenge(): Boolean { inject(); return eval("window.__s2p.isChallenge()") == true }

    suspend fun scrollAll() {
        inject(); evalRaw("window.__s2p.scroll()")
        withTimeoutOrNull(9000) { while (eval("window.__s2pScrolled") != 1) delay(250) }
        delay(500)
    }

    /** ينتظر اجتياز صفحة «أنا إنسان»: تلقائياً، أو يُظهر المتصفح ليجتازها المستخدم */
    suspend fun passChallenge(job: Job, headed: Boolean): Boolean {
        if (!isChallenge()) return true
        val limit = if (headed) 240_000L else 25_000L
        job.log("  🛡 صفحة تحقق «أنا إنسان» — " + if (headed) "أكملها بنفسك في المتصفح الظاهر أسفل الشاشة (لديك 4 دقائق)..." else "أنتظر مرورها تلقائياً...")
        if (headed) show(true, "أكمل التحقق «أنا إنسان» في هذه الصفحة، وسيتابع التطبيق تلقائياً")
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < limit && !job.stop) {
            delay(2000)
            if (!isChallenge()) {
                delay(2500)
                if (!isChallenge()) { job.log("  ✔ تم اجتياز صفحة التحقق"); if (headed) show(false); return true }
            }
        }
        if (headed) show(false)
        return false
    }


    /** شكل الكمبيوتر: هوية متصفح مكتبي حتى يرسل الموقع تصميمه الكامل */
    fun setDesktop(on: Boolean) {
        web.post {
            web.settings.userAgentString = if (on) DESKTOP_UA else null
            Net.webUA = web.settings.userAgentString
        }
    }

    /** يعرض الصفحة بعرض شاشة كمبيوتر ثم يصغّرها لتظهر كاملة */
    suspend fun fitDesktop(width: Int = DESKTOP_WIDTH) {
        inject(); evalRaw("window.__s2p.desktop($width)")
        delay(700)
        ui { web.scrollTo(0, 0); web.zoomBy(0.05f) }
        delay(900)
    }

    /** PDF مطابق لما يظهر في المتصفح: تُرسم الصفحة كما هي وتُقسّم على صفحات الورق دون قطع الأسطر قدر الإمكان */
    /** ينتظر تحميل الصور (حتى 15 ثانية) */
    suspend fun waitImages() {
        withTimeoutOrNull(15000) {
            while (eval("[...document.images].every(i=>i.complete)") != true) delay(300)
        }
        delay(300)
    }

    suspend fun printSnapshot(file: File, attrs: PrintAttributes): Boolean {
        file.parentFile?.mkdirs()
        ui { web.scrollTo(0, 0) }
        delay(300)
        val info = eval("window.__s2p.layout()") as? JSONObject ?: return false
        val docW = info.optDouble("w", 0.0); val docH = info.optDouble("h", 0.0); val vw = info.optDouble("vw", 0.0)
        if (docW <= 0 || docH <= 0 || vw <= 0) return false
        val arr = info.optJSONArray("b") ?: JSONArray()
        val breaks = DoubleArray(arr.length()) { arr.optDouble(it) }
        return ui {
            try {
                val ms = attrs.mediaSize ?: PrintAttributes.MediaSize.ISO_A4
                val pw = ms.widthMils * 72f / 1000f; val ph = ms.heightMils * 72f / 1000f
                val m = (attrs.minMargins?.leftMils ?: 0) * 72f / 1000f
                val cw = pw - 2 * m; val ch = ph - 2 * m
                val dpr = web.width / vw                      // بكسل الشاشة لكل بكسل CSS بالتكبير الحالي
                val q = 1.5f                                    // دقة أعلى للنص
                val pxPerCss = (dpr * q).toFloat()
                val sliceCss = ch / cw * docW                  // ارتفاع صفحة الورق بوحدات CSS
                val bmpW = (docW * pxPerCss).toInt().coerceIn(1, 4000)
                val doc = PdfDocument()
                val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
                var y = 0.0; var n = 1
                while (y < docH - 2 && n <= 500) {
                    var end = minOf(y + sliceCss, docH)
                    if (end < docH) {
                        val best = breaks.lastOrNull { it > y + sliceCss * 0.6 && it <= y + sliceCss }
                        if (best != null) end = best
                    }
                    val hCss = end - y
                    val bmpH = (hCss * pxPerCss).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                    val c = Canvas(bmp)
                    c.drawColor(Color.WHITE)
                    c.scale(q, q)
                    c.translate(0f, -(y * dpr).toFloat())
                    web.draw(c)
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(pw.toInt(), ph.toInt(), n).create())
                    page.canvas.drawBitmap(bmp, null, RectF(m, m, m + cw, m + (hCss / docW * cw).toFloat()), paint)
                    doc.finishPage(page)
                    bmp.recycle()
                    y = end; n++
                }
                FileOutputStream(file).use { doc.writeTo(it) }
                doc.close()
                file.length() > 0
            } catch (e: Throwable) { false }
        }
    }

    /** طباعة الصفحة الحالية إلى PDF (نص حقيقي)، مع بديل بالصور إن تعذّر */
    suspend fun printPdf(file: File, attrs: PrintAttributes): Boolean {
        file.parentFile?.mkdirs()
        val r = try {
            withTimeoutOrNull(90_000) {
                suspendCancellableCoroutine<Pair<Boolean, String?>> { c ->
                    web.post {
                        try {
                            val ad = web.createPrintDocumentAdapter(file.nameWithoutExtension)
                            PdfPrinter(attrs).print(ad, file) { ok, err -> if (c.isActive) c.resume(ok to err) }
                        } catch (e: Throwable) { if (c.isActive) c.resume(false to e.toString()) }
                    }
                }
            }
        } catch (e: Throwable) { false to e.toString() }
        if (r?.first == true && file.length() > 0) return true
        return printBitmap(file, attrs)
    }

    /** بديل: رسم الصفحة كصور داخل PDF */
    private suspend fun printBitmap(file: File, attrs: PrintAttributes): Boolean = ui {
        try {
            val ms = attrs.mediaSize ?: PrintAttributes.MediaSize.ISO_A4
            val pw = (ms.widthMils * 72 / 1000)
            val ph = (ms.heightMils * 72 / 1000)
            val viewW = web.width.coerceAtLeast(1)
            val scale = pw.toFloat() / viewW
            val contentH = (web.contentHeight * web.resources.displayMetrics.density).toInt().coerceAtLeast(web.height)
            val pageH = (ph / scale).toInt()
            val doc = PdfDocument()
            var y = 0; var n = 1
            while (y < contentH && n <= 400) {
                val page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, n).create())
                page.canvas.scale(scale, scale)
                page.canvas.translate(0f, -y.toFloat())
                web.draw(page.canvas)
                doc.finishPage(page)
                y += pageH; n++
            }
            FileOutputStream(file).use { doc.writeTo(it) }
            doc.close()
            file.length() > 0
        } catch (e: Throwable) { false }
    }
}
