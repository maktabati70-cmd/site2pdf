package com.alshami.site2pdf

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

class MainActivity : Activity(), Host {
    private lateinit var ui: WebView
    private lateinit var browser: WebView
    private lateinit var panel: LinearLayout
    private lateinit var panelMsg: TextView
    private lateinit var root: FrameLayout
    private var browserShown = false

    private val loader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/proj/") { path -> serveProj("/proj/$path") }
            .build()
    }

    private fun serveProj(path: String): WebResourceResponse? {
        val f = Api.projFile(path) ?: return null
        return WebResourceResponse(mime(f), "utf-8", f.inputStream())
    }

    private fun mime(f: File): String = when (f.extension.lowercase()) {
        "html", "htm" -> "text/html"; "txt", "csv" -> "text/plain"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        WebView.enableSlowWholeDocumentDraw()
        super.onCreate(savedInstanceState)
        Store.init(this)
        Api.host = this

        root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0A0F1D")) }
        browser = WebView(this)
        Renderer.attach(browser)
        root.addView(browser, FrameLayout.LayoutParams(-1, -1))

        ui = WebView(this)
        with(ui.settings) {
            javaScriptEnabled = true; domStorageEnabled = true
            setSupportMultipleWindows(false); allowFileAccess = false
        }
        ui.setBackgroundColor(Color.parseColor("#0A0F1D"))
        ui.addJavascriptInterface(Bridge(), "Android")
        ui.webChromeClient = WebChromeClient()
        ui.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, req: WebResourceRequest?): WebResourceResponse? =
                req?.url?.let { loader.shouldInterceptRequest(it) }
            override fun shouldOverrideUrlLoading(view: WebView?, req: WebResourceRequest?): Boolean {
                val u = req?.url ?: return false
                if (u.host == "appassets.androidplatform.net") {
                    val p = u.encodedPath ?: ""
                    when {
                        p.startsWith("/proj/") -> Api.projFile(p)?.let { f -> if (u.getQueryParameter("dl") == "1") shareFile(f, mime(f)) else openFile(f) }
                        p.startsWith("/api/") -> Api.scope.launch { Api.handle("POST", p, "") }
                        else -> return false
                    }
                    return true
                }
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: ActivityNotFoundException) {}
                return true
            }
        }
        root.addView(ui, FrameLayout.LayoutParams(-1, -1))

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#111A2E")); setPadding(24, 12, 24, 12); visibility = View.GONE
        }
        panelMsg = TextView(this).apply { setTextColor(Color.parseColor("#F3D48B")); textSize = 13f; text = "🌐 متصفح التطبيق" }
        panel.addView(panelMsg, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(Button(this).apply { text = "إخفاء"; setOnClickListener { setBrowser(false) } })
        root.addView(panel, FrameLayout.LayoutParams(-1, -2))
        setContentView(root)

        Renderer.onShow = { v, msg -> runOnUiThread { setBrowser(v, msg) } }
        ui.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")
        askStorage()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent?) { super.onNewIntent(intent); handleShare(intent) }

    /** رابط مُشارك من تطبيق آخر يوضع في خانة الرابط */
    private fun handleShare(i: Intent?) {
        val t = i?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = Regex("https?://\\S+").find(t)?.value ?: return
        ui.postDelayed({ ui.evaluateJavascript("window.__shared && __shared(${JSONObject.quote(url)})", null) }, 1200)
    }

    private fun setBrowser(show: Boolean, msg: String = "") {
        browserShown = show
        if (show) {
            val h = root.height
            val lp = FrameLayout.LayoutParams(-1, (h * 0.55).toInt(), Gravity.BOTTOM)
            browser.layoutParams = lp
            panel.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = lp.height }
            panelMsg.text = "🌐 " + msg.ifEmpty { "متصفح التطبيق — ما يفتحه العمل الجاري" }
            panel.visibility = View.VISIBLE
            browser.bringToFront(); panel.bringToFront()
        } else {
            browser.layoutParams = FrameLayout.LayoutParams(-1, -1)
            panel.visibility = View.GONE
            ui.bringToFront()
        }
        root.requestLayout()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (browserShown) { setBrowser(false); return }
        if (Jobs.map.values.any { it.status == "running" }) {
            AlertDialog.Builder(this).setMessage("يوجد عمل جارٍ. الخروج يوقفه — هل تريد الخروج؟")
                .setPositiveButton("خروج") { _, _ -> finish() }.setNegativeButton("بقاء", null).show()
            return
        }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        val r = Store.pickRoot()
        if (r != Store.root) { Store.root = r; r.mkdirs() }
    }

    private fun askStorage() {
        if (Build.VERSION.SDK_INT < 30 || Store.hasAllFiles()) return
        AlertDialog.Builder(this).setTitle("مكان حفظ الملفات")
            .setMessage("ليحفظ التطبيق مشاريعك في مجلد «Site2PDF» الظاهر في مدير الملفات، اسمح له بالوصول إلى الملفات.\nبدون السماح تُحفظ داخل مجلد التطبيق فقط.")
            .setPositiveButton("السماح") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                catch (e: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }.setNegativeButton("لاحقاً", null).show()
    }

    private fun uriOf(f: File): Uri = FileProvider.getUriForFile(this, "$packageName.files", f)

    private fun openFile(f: File) {
        if (f.extension.lowercase() in listOf("html", "htm", "txt", "csv")) { viewInApp(f); return }
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uriOf(f), mime(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, f.name)) } catch (e: Exception) { toast("لا يوجد تطبيق يفتح هذا الملف") }
    }

    private fun viewInApp(f: File) {
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val w = WebView(this)
        w.settings.javaScriptEnabled = false
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, req: WebResourceRequest?) = req?.url?.let { loader.shouldInterceptRequest(it) }
            override fun shouldOverrideUrlLoading(view: WebView?, req: WebResourceRequest?): Boolean {
                val u = req?.url ?: return false
                if (u.host == "appassets.androidplatform.net") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) {}
                return true
            }
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(Button(this).apply { text = "✖ إغلاق — " + f.name; setOnClickListener { d.dismiss() } }, LinearLayout.LayoutParams(-1, -2))
        box.addView(w, LinearLayout.LayoutParams(-1, 0, 1f))
        d.setContentView(box)
        d.setOnDismissListener { w.destroy() }
        d.show()
        val proj = findProject(f)
        w.loadUrl("https://appassets.androidplatform.net" + Store.fileUrl(proj, Store.rel(Store.projDir(proj), f)))
    }

    private fun findProject(f: File): String {
        var p: File = f
        while (p.parentFile != null && p.parentFile != Store.root) p = p.parentFile!!
        return p.name
    }

    override fun shareFile(f: File, mime: String) = runOnUiThread {
        val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uriOf(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, "مشاركة ${f.name}")) } catch (e: Exception) { toast("تعذّرت المشاركة") }
    }

    override fun openFolder(dir: File) = runOnUiThread {
        val ext = android.os.Environment.getExternalStorageDirectory().absolutePath
        if (dir.absolutePath.startsWith(ext)) {
            val docId = "primary:" + dir.absolutePath.removePrefix(ext).trimStart('/')
            val u = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)
            try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, DocumentsContract.Document.MIME_TYPE_DIR).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); return@runOnUiThread }
            catch (e: Exception) {}
        }
        AlertDialog.Builder(this).setTitle("مكان الملفات").setMessage(dir.absolutePath).setPositiveButton("حسناً", null).show()
    }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    inner class Bridge {
        @JavascriptInterface
        fun api(id: Int, method: String, path: String, body: String) {
            Api.scope.launch {
                val res = Api.handle(method, path, body)
                if (path.startsWith("/api/start/")) KeepAlive.start(this@MainActivity)
                runOnUiThread { ui.evaluateJavascript("__apiDone($id, ${JSONObject.quote(res)})", null) }
            }
        }

        @JavascriptInterface fun showBrowser() = runOnUiThread { setBrowser(!browserShown) }
        @JavascriptInterface fun version(): String = VERSION
    }

    override fun onDestroy() {
        if (isFinishing) Jobs.map.values.forEach { it.stop = true }
        super.onDestroy()
    }
}
