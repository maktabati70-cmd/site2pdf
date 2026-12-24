package com.alshami.site2pdf

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

object PdfJob {

    /** اكتشاف المقالات للمعاينة والاختيار */
    suspend fun discover(job: Job) {
        val p = job.params
        try {
            var url = normUrl(p.optString("url"))
            if (!url.startsWith("http")) url = "https://$url"
            val include = splitKw(p.optString("include")); val exclude = splitKw(p.optString("exclude"))
            val maxPages = p.optInt("max_pages", 1000)
            job.log("Site2PDF $VERSION — اكتشاف مقالات: $url  (مجلد: ${job.project})")
            var found = Discover.site(url, job, p.optString("order", "asc"), p.optBoolean("with_pages", true))
            if (found.isEmpty()) { job.log("لم أجد قائمة جاهزة — زحف على الروابط..."); found = Discover.quickCrawl(url, job, maxPages, include, exclude) }
            if (include.isNotEmpty()) found = found.filter { f -> include.any { f.url.contains(it) } }
            if (exclude.isNotEmpty()) found = found.filter { f -> exclude.none { f.url.contains(it) } }
            found = found.take(maxPages)
            val sp = Store.loadState(job.folder).getJSONObject("pages")
            val out = JSONArray()
            for (f in found) {
                val nu = normUrl(f.url)
                val e = sp.optJSONObject(nu)
                val ex = e != null && File(job.folder, e.optString("file")).exists()
                out.put(JSONObject().put("url", nu).put("title", f.title).put("date", f.date.take(10))
                    .put("section", f.section.ifEmpty { "عام" }).put("exists", ex))
            }
            job.found = out
            job.total = out.length(); job.done = out.length()
            val secs = (0 until out.length()).map { out.getJSONObject(it).optString("section") }.toSortedSet()
            job.log("الأقسام (${secs.size}): " + secs.take(40).joinToString("، "))
            val newN = (0 until out.length()).count { !out.getJSONObject(it).optBoolean("exists") }
            job.log("✔ وُجد ${out.length()} صفحة — منها $newN جديدة و ${out.length() - newN} محوّلة سابقاً. اختر ما تريد ثم اضغط «تحويل المحدد».")
            job.finish()
        } catch (e: Exception) { job.fail(e) }
    }

    suspend fun run(job: Job) {
        val p = job.params
        if (!Renderer.acquire(job)) { job.finish(); return }
        try { runInner(job, p) } catch (e: Throwable) { job.fail(e) } finally { Renderer.release() }
    }

    private suspend fun runInner(job: Job, p: JSONObject) {
        job.log("Site2PDF $VERSION — مجلد المشروع: ${job.project}")
        var mode = p.optString("mode", "single")
        var startUrl = normUrl(p.optString("url"))
        if (startUrl.isNotEmpty() && !startUrl.startsWith("http")) startUrl = "https://$startUrl"
        val maxPages = maxOf(1, p.optInt("max_pages", 1000))
        val maxDepth = p.optInt("depth", 2)
        val delayMs = (p.optDouble("delay", 0.5) * 1000).toLong()
        val include = splitKw(p.optString("include")); val exclude = splitKw(p.optString("exclude")).toMutableList()
        val samePath = p.optBoolean("same_path"); val onlyNew = p.optBoolean("only_new", true)
        val split = p.optBoolean("split_sections", true); val headed = p.optBoolean("headed", true)
        val pagesDir = File(job.folder, PAGES_DIR).apply { mkdirs() }
        val st = Store.loadState(job.folder); val sp = st.getJSONObject("pages")
        if (startUrl.isNotEmpty()) st.put("site", startUrl)
        fun exists(u: String) = sp.optJSONObject(u)?.let { File(job.folder, it.optString("file")).exists() } ?: false

        val meta = HashMap<String, Triple<String, String, String>>()
        var orderList = ArrayList<String>()
        val items = p.optJSONArray("items")
        if (items != null && items.length() > 0) {
            for (i in 0 until items.length()) {
                val it = items.getJSONObject(i); val u = normUrl(it.optString("url"))
                orderList.add(u); meta[u] = Triple(it.optString("date").take(10), it.optString("title"), it.optString("section"))
            }
            mode = "list"
        } else if (mode == "site") {
            job.log("البحث عن كل مقالات وصفحات الموقع...")
            var found = Discover.site(startUrl, job, p.optString("order", "asc"), p.optBoolean("with_pages", true))
            if (include.isNotEmpty()) found = found.filter { f -> include.any { f.url.contains(it) } }
            if (exclude.isNotEmpty()) found = found.filter { f -> exclude.none { f.url.contains(it) } }
            if (found.isNotEmpty()) {
                for (f in found.take(maxPages)) { val u = normUrl(f.url); orderList.add(u); meta[u] = Triple(f.date.take(10), f.title, f.section) }
                mode = "list"
            } else {
                job.log("لم أجد قائمة مقالات — سأزحف على روابط الموقع بدلاً من ذلك")
                mode = "crawl"
                exclude += listOf("/tag/", "/category/", "/author/", "/page/", "?share=", "/feed", "#comments")
            }
        } else if (mode == "list") {
            orderList = ArrayList(p.optString("url_list").lines().map { it.trim() }.filter { it.startsWith("http") }.map { normUrl(it) })
        } else if (mode == "single") {
            orderList = arrayListOf(startUrl); mode = "list"
        }

        val queue = ArrayDeque<Pair<String, Int>>()
        val baseHost: String
        if (mode == "list") {
            val todo = orderList.filter { !(onlyNew && exists(it)) }
            if (todo.size < orderList.size) job.log("⏭ ${orderList.size - todo.size} صفحة محوّلة سابقاً — سيتم تحويل الجديد فقط (${todo.size})")
            todo.forEach { queue.addLast(it to 0) }
            job.total = todo.size
            baseHost = orderList.firstOrNull()?.let { hostKey(it) } ?: ""
        } else {
            queue.addLast(startUrl to 0); job.total = maxPages; baseHost = hostKey(startUrl)
        }
        val basePath = urlPath(startUrl).substringBeforeLast("/") + "/"
        val seen = queue.map { it.first }.toHashSet()
        var nextIdx = (sp.keys().asSequence().map { sp.getJSONObject(it).optInt("idx", 0) }.maxOrNull() ?: 0) + 1
        var newCount = 0; var processed = 0; var blockedRun = 0

        val opts = JSONObject().put("reader", p.optBoolean("reader")).put("ads", p.optBoolean("ads")).put("chrome", p.optBoolean("chrome"))
            .put("popups", p.optBoolean("popups")).put("noimg", p.optBoolean("noimg")).put("custom", p.optString("custom").trim())
        Renderer.blockAds = p.optBoolean("ads"); Renderer.blockImages = p.optBoolean("noimg")
        val attrs = PdfOps.attrs(p)
        val look = p.optString("look", "desktop")
        val desktopLook = look == "desktop"
        val readLook = look == "read"
        val fontSize = p.optInt("font_size", 20).coerceIn(12, 40)
        val textDir = p.optString("dir", "auto")
        Renderer.setDesktop(desktopLook)
        if (desktopLook) job.log("🖥 شكل الصفحة: مطابق للموقع كما يظهر على الكمبيوتر")
        if (readLook) job.log("📖 شكل الصفحة: نص وصور بخط ${fontSize}px")
        val fmt = p.optString("num_format", "dash"); val pos = p.optString("num_pos", "bottom-center")
        if (headed) job.log("🖥 وضع «أنا إنسان»: إذا ظهرت صفحة تحقق يظهر المتصفح أسفل الشاشة لتكملها بنفسك")

        while (queue.isNotEmpty() && processed < maxPages && !job.stop) {
            job.waitPause(); if (job.stop) break
            val (url, depth) = queue.removeFirst(); processed++
            val already = onlyNew && exists(url)
            job.log("($processed/${job.total}) ${if (already) "جمع روابط" else "فتح"}: $url")
            try {
                Renderer.load(url, p.optLong("timeout", 45) * 1000)
                if (!Renderer.passChallenge(job, headed)) {
                    blockedRun++
                    job.log("  ✖ لم يتم تجاوز صفحة التحقق — لم تُحفظ هذه الصفحة")
                    if (blockedRun >= 3) {
                        job.log("⛔ الموقع يحجب المتصفح الآلي. فعّل خيار «أنا إنسان» وأعد التشغيل — سيكمل من حيث توقف.")
                        job.stop = true
                    }
                    delay(delayMs); continue
                }
                blockedRun = 0
                val links = if (mode == "crawl" && depth < maxDepth) Renderer.links() else emptyList()
                if (!already) {
                    if (desktopLook) Renderer.fitDesktop()
                    Renderer.scrollAll()
                    var title = Renderer.title().trim().ifEmpty { urlPath(url).trim('/').ifEmpty { hostKey(url) } }
                    val (mdate, mtitle, msec) = meta[url] ?: Triple("", "", "")
                    if (mtitle.isNotEmpty()) title = mtitle
                    val section = if (split) msec.ifEmpty { urlSection(url) } else ""
                    Renderer.inject()
                    Renderer.evalRaw("window.__s2p.clean($opts)")
                    if (textDir == "rtl" || textDir == "ltr") Renderer.evalRaw("window.__s2p.setDir('$textDir')")
                    if (desktopLook || p.optString("media", "screen") != "print") Renderer.evalRaw("window.__s2p.screenMode()")
                    val sc = p.optDouble("scale", 1.0)
                    if (sc != 1.0) Renderer.evalRaw("document.documentElement.style.zoom='$sc'")
                    if (!p.optBoolean("background", true)) Renderer.evalRaw("(function(){const s=document.createElement('style');s.textContent='*{background:transparent!important;-webkit-print-color-adjust:economy!important}';document.head.appendChild(s)})()")
                    delay(300)
                    val artHtml = (Renderer.eval("window.__s2p.article()") as? String) ?: ""
                    val idx = sp.optJSONObject(url)?.optInt("idx", 0)?.takeIf { it > 0 }
                        ?: if (mode == "list" && url in orderList && (items == null || items.length() == 0)) orderList.indexOf(url) + 1 else nextIdx
                    nextIdx = maxOf(nextIdx, idx) + 1
                    val ep = titleNumber(title)
                    val num = if (ep != null && p.optBoolean("num_from_title", true)) ep else idx
                    val datePart = if (mdate.isNotEmpty() && p.optBoolean("date_in_name", true)) "$mdate - " else ""
                    val fname = (if (p.optBoolean("number_files", true)) String.format("%04d - ", num) else "") + datePart + safeName(title, 70) + ".pdf"
                    val sdir = if (section.isNotEmpty()) File(pagesDir, safeName(section, 50)) else pagesDir
                    val f = File(sdir, fname)
                    val printed = if (readLook && artHtml.length > 50) {
                        Renderer.loadHtml(readerPage(title, artHtml, url, fontSize, textDir))
                        Renderer.waitImages()
                        Renderer.printPdf(f, attrs)
                    } else if (desktopLook) {
                        delay(500)
                        Renderer.printSnapshot(f, attrs).also { if (!it) job.log("  ⚠ تعذّر الرسم المطابق — استخدام طريقة الطباعة") } || Renderer.printPdf(f, attrs)
                    } else Renderer.printPdf(f, attrs)
                    if (!printed) throw IllegalStateException("تعذّر إنشاء PDF لهذه الصفحة")
                    val nPages = PdfOps.pageCount(f)
                    var rawRel: String? = null
                    if (p.optBoolean("number_each") && fmt != "none") {
                        val raw = File(File(sdir, "_raw"), fname); raw.parentFile?.mkdirs(); f.copyTo(raw, true)
                        PdfOps.stampFile(f, fmt, pos); rawRel = Store.rel(job.folder, raw)
                    }
                    var htmlRel: String? = null
                    if (artHtml.isNotEmpty()) {
                        val hp = File(File(job.folder, "_html").apply { mkdirs() }, UUID.nameUUIDFromBytes(url.toByteArray()).toString().take(16) + ".html")
                        hp.writeText(artHtml); htmlRel = Store.rel(job.folder, hp)
                    }
                    sp.put(url, JSONObject().put("file", Store.rel(job.folder, f)).put("raw", rawRel ?: JSONObject.NULL)
                        .put("html", htmlRel ?: JSONObject.NULL).put("title", title).put("date", mdate).put("pages", nPages)
                        .put("idx", idx).put("ep", ep ?: JSONObject.NULL).put("section", section))
                    Store.saveState(job.folder, st)
                    newCount++; job.done = newCount
                    job.addFile(f, url)
                    job.log("  ✔ $fname  ($nPages صفحة)")
                }
                for (l0 in links) {
                    val l = normUrl(l0)
                    if (!l.startsWith("http") || l in seen) continue
                    if (!sameSite(l, baseHost, p.optBoolean("subdomains", true)) || urlExt(l) in SKIP_EXT) continue
                    if (samePath && !urlPath(l).startsWith(basePath)) continue
                    if (include.isNotEmpty() && include.none { l.contains(it) }) continue
                    if (exclude.any { l.contains(it) }) continue
                    if (Regex("(logout|login|signin|wp-admin|/feed|\\?replytocom=|/share|mailto:|javascript:)", RegexOption.IGNORE_CASE).containsMatchIn(l)) continue
                    seen.add(l); queue.addLast(l to depth + 1)
                }
                if (mode == "crawl") job.total = minOf(maxPages, processed + queue.size)
            } catch (e: Exception) {
                job.log("  ✖ فشل: ${e.javaClass.simpleName}: ${e.message}")
            }
            delay(delayMs)
        }
        if (queue.isEmpty() && processed == 0) job.log("لا توجد صفحات جديدة للتحويل.")

        // صفحة HTML واحدة لكل المقالات
        val hpage = File(job.folder, "${job.project} - كل المقالات.html")
        if (p.optBoolean("html_page", true) && sp.length() > 0 && (newCount > 0 || !hpage.exists() || p.optBoolean("rebuild"))) {
            try {
                val n = buildHtmlPage(job, sp, hpage, p.optString("book_title").ifEmpty { job.project }, p.optString("order", "asc"))
                if (n > 0) {
                    job.addFile(hpage, "صفحة كل المقالات")
                    job.log("📃 صفحة واحدة لكل المقالات: ${hpage.name} ($n مقال)")
                    if (job.mainFile == null) job.mainFile = JSONObject().put("name", hpage.name).put("url", Store.fileUrl(job.project, hpage.name))
                }
            } catch (e: Exception) { job.log("  ⚠ تعذر بناء صفحة HTML: ${e.message}") }
        }
        // كتاب مدموج (يُطلب من صفحة المشاريع، أو من إعادة الترقيم)
        if (p.optBoolean("merge", false) && sp.length() > 0) {
            val book = File(job.folder, "${job.project} - كامل.pdf")
            val entries = sortedEntries(job.folder, sp, p.optString("order", "asc")).map { (u, e) ->
                val path = File(job.folder, e.optString("raw").takeIf { it.isNotEmpty() && it != "null" && File(job.folder, it).exists() } ?: e.optString("file"))
                Entry(e.optString("title") + (e.optString("date").takeIf { it.isNotEmpty() }?.let { "  ($it)" } ?: ""), u, path, e.optInt("pages").takeIf { it > 0 } ?: PdfOps.pageCount(path))
            }
            job.log("بناء الكتاب المدموج من ${entries.size} صفحة...")
            val n = PdfOps.buildBook(job, entries, book, p.optString("book_title").ifEmpty { job.project }, p)
            job.addFile(book, "كتاب مدموج")
            job.mainFile = JSONObject().put("name", book.name).put("url", Store.fileUrl(job.project, book.name))
            job.log("✔ الكتاب: ${book.name}  ($n صفحة)")
        }
        if (sp.length() == 0) throw IllegalStateException("لم يتم تحويل أي صفحة")
        job.finish("انتهت العملية ✅ — $newCount صفحة جديدة")
    }

    /** صفحة قراءة: نص المقال وصوره بالخط والاتجاه المختارين */
    fun readerPage(title: String, art: String, url: String, fs: Int, dir0: String): String {
        val plain = art.replace(Regex("<[^>]+>"), " ")
        val dir = if (dir0 == "rtl" || dir0 == "ltr") dir0
            else if (Regex("[\u0600-\u06FF]").findAll(plain).count() >= Regex("[A-Za-z]").findAll(plain).count()) "rtl" else "ltr"
        val h1 = if (Regex("<h1", RegexOption.IGNORE_CASE).containsMatchIn(art)) "" else "<h1>${esc(title)}</h1>"
        return """<!DOCTYPE html><html dir="$dir"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><base href="${esc(url)}"><style>
body{margin:0;padding:0 2px;font-family:'Noto Naskh Arabic','Noto Sans Arabic',serif;font-size:${fs}px;line-height:1.9;color:#111;background:#fff;direction:$dir;text-align:start}
*{direction:$dir;max-width:100%!important;float:none!important;position:static!important}
h1{font-size:1.5em;line-height:1.4;margin:0 0 .6em}h2{font-size:1.3em}h3{font-size:1.15em}p{margin:0 0 .8em}
img,video,svg,picture{max-width:100%!important;height:auto!important;display:block;margin:.6em auto;page-break-inside:avoid}
table{border-collapse:collapse}td,th{border:1px solid #ccc;padding:4px}
pre,code,pre *{direction:ltr!important;text-align:left;white-space:pre-wrap;font-size:.8em}a{color:#1a4f8b;text-decoration:none}
.src{font-size:12px;color:#777;direction:ltr;text-align:left;margin-top:2em;border-top:1px solid #ddd;padding-top:6px;word-break:break-all}
</style></head><body>$h1$art<div class="src">${esc(url)}</div></body></html>"""
    }

    fun epKey(e: JSONObject): Int = if (e.has("ep") && !e.isNull("ep")) e.optInt("ep", 99999) else titleNumber(e.optString("title")) ?: 99999

    fun sortedEntries(folder: File, sp: JSONObject, order: String): List<Pair<String, JSONObject>> {
        val ents = sp.keys().asSequence().map { it to sp.getJSONObject(it) }.filter { File(folder, it.second.optString("file")).exists() }.toList()
        val hasDate = ents.any { it.second.optString("date").isNotEmpty() }
        val s = ents.sortedWith(compareBy({ if (hasDate) it.second.optString("date").ifEmpty { "9999" } else "" }, { epKey(it.second) }, { it.second.optInt("idx") }))
        return if (order == "desc") s.reversed() else s
    }

    fun buildHtmlPage(job: Job, sp: JSONObject, out: File, title: String, order: String): Int {
        val ents = sortedEntries(job.folder, sp, order).filter { (_, e) -> e.optString("html").let { it.isNotEmpty() && it != "null" && File(job.folder, it).exists() } }
        if (ents.isEmpty()) return 0
        val groups = LinkedHashMap<String, MutableList<Pair<String, JSONObject>>>()
        ents.forEach { groups.getOrPut(it.second.optString("section")) { mutableListOf() }.add(it) }
        val toc = StringBuilder(); val body = StringBuilder(); var k = 0
        val multi = groups.size > 1
        for ((sec, list) in groups) {
            if (multi) {
                toc.append("<li class='sec'>${esc(sec.ifEmpty { "عام" })} <small>(${list.size})</small></li>")
                body.append("<h1 class='sech'>${esc(sec.ifEmpty { "عام" })}</h1>")
            }
            for ((u, e) in list) {
                k++
                val content = File(job.folder, e.optString("html")).readText()
                val d = e.optString("date").takeIf { it.isNotEmpty() }?.let { "<span class='dt'>${esc(it)}</span>" } ?: ""
                toc.append("<li><a href='#a$k'>${esc(e.optString("title"))}</a> $d</li>")
                body.append("<article id='a$k'><div class='meta'><span class='n'>$k</span>$d<a class='src' href='${esc(u)}' target='_blank'>المصدر</a> <a class='top' href='#toc'>↑ الفهرس</a></div>" +
                        "<h2 class='at'>${esc(e.optString("title"))}</h2><div class='content'>$content</div></article>")
            }
        }
        out.writeText("""<!DOCTYPE html><html lang="ar" dir="rtl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${esc(title)}</title><style>
body{margin:0;background:#f6f3ec;color:#1d1d1d;font-family:'Segoe UI',Tahoma,'Noto Naskh Arabic',Arial,sans-serif;line-height:1.9;font-size:17px}
.wrap{max-width:860px;margin:0 auto;padding:24px 14px}header{text-align:center;padding:26px 10px;border-bottom:3px double #b08d3c;margin-bottom:20px}
header h1{margin:0;font-size:28px;color:#5a4410}header p{color:#7a6a4a;margin:6px 0 0}
#toc{background:#fff;border:1px solid #e3dccb;border-radius:12px;padding:16px 22px;margin-bottom:28px}#toc ol{margin:0;padding-right:20px}#toc li{margin:4px 0}
#toc li.sec{list-style:none;margin:14px -20px 4px 0;font-weight:bold;color:#8a6a1c}#toc a{color:#1d3d6b;text-decoration:none}
.dt{color:#8a8070;font-size:13px;direction:ltr;display:inline-block}.sech{text-align:center;color:#8a6a1c;border-bottom:2px solid #d8c79c;padding-bottom:8px;margin-top:50px}
.wrap>article{background:#fff;border:1px solid #e3dccb;border-radius:12px;padding:20px 22px;margin:22px 0}
.content>h1:first-child,.content>:first-child>h1:first-child{display:none}
.meta{display:flex;gap:12px;align-items:center;font-size:13px;color:#8a8070;border-bottom:1px dashed #e3dccb;padding-bottom:8px}
.meta .n{background:#b08d3c;color:#fff;border-radius:20px;padding:0 9px}.meta a{color:#8a8070}.meta .top{margin-right:auto}
.at{color:#2b2b2b;margin:12px 0}.content img{max-width:100%;height:auto;border-radius:6px}
.content table{border-collapse:collapse;max-width:100%}.content td,.content th{border:1px solid #ddd;padding:4px 8px}
footer{text-align:center;color:#8a8070;font-size:13px;padding:24px}
</style></head><body><div class="wrap"><header><h1>${esc(title)}</h1><p>$k مقال</p></header>
<nav id="toc"><b>الفهرس</b><ol>$toc</ol></nav>$body<footer>Site2PDF — تطوير أبو عبدالله الشامي</footer></div></body></html>""")
        return k
    }
}
