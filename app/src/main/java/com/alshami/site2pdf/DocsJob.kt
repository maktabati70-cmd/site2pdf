package com.alshami.site2pdf

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.ZipFile

object DocsJob {

    data class Hint(val text: String, val ctx: String, val ptitle: String) {
        fun json(): JSONObject = JSONObject().put("text", text).put("ctx", ctx).put("ptitle", ptitle)
        companion object {
            fun of(o: JSONObject?): Hint? = o?.let { Hint(it.optString("text"), it.optString("ctx"), it.optString("ptitle")) }
        }
    }

    /** اسم مرشح للوثيقة من نص الرابط وما حوله في الصفحة */
    fun linkHint(el: Element, pageTitle: String): Hint {
        val img = el.selectFirst("img")
        val cands = listOf(el.text(), el.attr("title"), el.attr("aria-label"), el.attr("download"), img?.attr("alt") ?: "")
            .map { cleanHint(it) }.filter { it.isNotEmpty() }
        var ctx = ""
        var par = el.parent()
        repeat(5) {
            if (ctx.isNotEmpty() || par == null || par!!.tagName() in listOf("body", "html", "#root")) return@repeat
            val p = par!!
            val h = p.select("h1,h2,h3,h4,h5,h6,strong,b").firstOrNull { it != el && !el.parents().contains(it) }
            if (h != null) ctx = cleanHint(h.text())
            if (ctx.isEmpty()) {
                for (cls in listOf("title", "name", "heading", "caption")) {
                    val x = p.select("[class*=$cls]").firstOrNull { it != el }
                    if (x != null) { ctx = cleanHint(x.text()); if (ctx.isNotEmpty()) break }
                }
            }
            if (ctx.isEmpty()) { val pt = p.text(); if (pt.length in 6..160) ctx = cleanHint(pt) }
            par = p.parent()
        }
        return Hint(cands.firstOrNull() ?: "", ctx, cleanHint(pageTitle))
    }

    private fun pdfMetaTitle(f: File): String = try {
        PdfOps.init()
        PDDocument.load(f).use { d ->
            var t = (d.documentInformation?.title ?: "").replace(Regex("^Microsoft (Word|PowerPoint|Excel) - "), "").trim()
            t = cleanHint(t)
            if (t.isNotEmpty() && !isGenericName(t)) t
            else {
                val st = PDFTextStripper().apply { startPage = 1; endPage = 1 }
                st.getText(d).lines().map { it.trim() }.firstOrNull { l ->
                    l.split(" ").size in 3..18 && l.length in 10..140 && Regex("[A-Za-z\\u0600-\\u06FF]{3}").containsMatchIn(l)
                }?.let { cleanHint(it) } ?: ""
            }
        }
    } catch (e: Throwable) { "" }

    private fun officeMetaTitle(f: File): String = try {
        ZipFile(f).use { z ->
            listOf("docProps/core.xml", "meta.xml").firstNotNullOfOrNull { n ->
                z.getEntry(n)?.let { e -> Regex("<dc:title>([^<]+)</dc:title>").find(z.getInputStream(e).bufferedReader().readText())?.groupValues?.get(1) }
            }?.let { cleanHint(org.jsoup.parser.Parser.unescapeEntities(it, false)) } ?: ""
        }
    } catch (e: Exception) { "" }

    fun smartTitle(f: File, h: Hint?): String {
        h?.text?.takeIf { it.isNotEmpty() }?.let { return it }
        h?.ctx?.takeIf { it.isNotEmpty() }?.let { return it }
        val ext = f.extension.lowercase()
        val t = if (ext == "pdf") pdfMetaTitle(f) else if (ext in listOf("docx", "xlsx", "pptx", "odt")) officeMetaTitle(f) else ""
        return t.ifEmpty { h?.ptitle ?: "" }
    }

    fun smartRename(f: File, h: Hint?, used: MutableSet<String>?): File {
        if (!isGenericName(f.nameWithoutExtension)) return f
        val t = smartTitle(f, h).ifEmpty { return f }
        val stem = safeName(t, 110); val ext = if (f.extension.isNotEmpty()) "." + f.extension else ""
        var np = File(f.parentFile, stem + ext); var k = 2
        while (np.exists() || (used?.contains(np.name.lowercase()) == true)) { np = File(f.parentFile, "$stem ($k)$ext"); k++ }
        return if (f.renameTo(np)) { used?.add(np.name.lowercase()); np } else f
    }

    suspend fun run(job: Job) {
        val human = job.params.optBoolean("human", true)
        if (!human) { try { runInner(job, false) } catch (e: Throwable) { job.fail(e) }; return }
        job.log("Site2PDF $VERSION — الموقع: ${job.params.optString("url")}  ← مجلد: ${job.project}")
        if (!Renderer.acquire(job)) { job.finish(); return }
        try { runInner(job, true) } catch (e: Throwable) { job.fail(e) } finally { Renderer.release() }
    }

    private suspend fun runInner(job: Job, human: Boolean) {
        val p = job.params
        val scanOnly = p.optBoolean("scan_only")
        val given = p.optJSONArray("urls")
        val onlyNew = p.optBoolean("only_new", true)
        var start = normUrl(p.optString("url").ifEmpty { given?.optJSONObject(0)?.optString("url") ?: "" })
        if (!start.startsWith("http")) start = "https://$start"
        val baseHost = hostKey(start)
        val maxPages = p.optInt("max_pages", 300); val maxDepth = p.optInt("depth", 4)
        val delayMs = (p.optDouble("delay", 0.3) * 1000).toLong()
        val maxBytes = (p.optDouble("max_mb", 200.0) * 1024 * 1024).toLong()
        val insecure = p.optBoolean("insecure"); val allowExt = p.optBoolean("external_docs", true)
        val headCheck = p.optBoolean("head_check"); val subs = p.optBoolean("subdomains", true)
        val split = p.optBoolean("split_sections", true); val smart = p.optBoolean("smart_names", true)
        val wanted = HashSet<String>()
        val types = p.optJSONArray("types")
        (if (types != null && types.length() > 0) (0 until types.length()).map { types.getString(it) } else listOf("pdf", "doc", "docx"))
            .forEach { wanted.addAll(DOC_TYPES[it] ?: listOf(it)) }
        val docsDir = File(job.folder, DOCS_DIR).apply { mkdirs() }
        val st = Store.loadState(job.folder); val sd = st.getJSONObject("docs")
        if (p.optString("url").isNotEmpty()) st.put("site", start)
        fun exists(u: String) = sd.optJSONObject(u)?.let { File(job.folder, it.optString("file")).exists() } ?: false
        if (human) job.log("🛡 وضع «أنا إنسان»: إذا ظهرت صفحة تحقق يظهر المتصفح أسفل الشاشة لتكملها، والتنزيل يستعمل نفس الدخول")

        val used = HashSet<String>()
        docsDir.walkTopDown().filter { it.isFile }.forEach { used.add(it.name.lowercase()) }
        val pool = Executors.newFixedThreadPool(p.optInt("workers", 4).coerceIn(1, 12))
        val futures = ArrayList<Future<*>>()
        val seenDocs = HashSet<String>(); val hints = HashMap<String, Hint>()
        var newN = 0; var skipN = 0
        val lock = Any()

        fun download(durl: String, src: String) {
            try {
                job.waitPause(); if (job.stop) return
                if (onlyNew && exists(durl)) { synchronized(lock) { skipN++ }; return }
                Net.get(durl, insecure, 600).use { r ->
                    if (r.code != 200) { job.log("  ✖ (${r.code}) $durl"); return }
                    val ctype = (r.header("Content-Type") ?: "").substringBefore(";").trim().lowercase()
                    if (ctype.startsWith("text/html")) { job.log("  ✖ ليس وثيقة (صفحة HTML/تسجيل دخول): $durl"); return }
                    val clen = r.body?.contentLength() ?: -1L
                    if (clen > maxBytes) { job.log("  ⏭ تجاوز الحجم الأقصى (${humanSize(clen)}): $durl"); return }
                    val cd = r.header("Content-Disposition") ?: ""
                    var name = (Regex("filename\\*=(?:UTF-8'')?([^;]+)", RegexOption.IGNORE_CASE).find(cd)
                        ?: Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd))?.groupValues?.get(1)?.trim()?.trim('"')?.let { unq(it) } ?: ""
                    if (name.isNotEmpty()) try { name = String(name.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).takeIf { !it.contains('�') } ?: name } catch (e: Exception) {}
                    val finalUrl = r.request.url.toString()
                    if (name.isEmpty()) name = unq(urlPath(finalUrl).substringAfterLast('/')).ifEmpty { "document" }
                    val ext = urlExt("x/$name").ifEmpty { urlExt(finalUrl) }.ifEmpty { MIME_MAP[ctype] ?: "bin" }
                    val stem = safeName(name.replace(Regex("\\.[A-Za-z0-9]{2,5}$"), ""), 100)
                    val sec = if (split) (if (src.startsWith("http")) urlSection(src) else "عام") else ""
                    val sub = if (sec.isNotEmpty()) File(File(docsDir, safeName(sec, 50)), ext.uppercase()) else File(docsDir, ext.uppercase())
                    sub.mkdirs()
                    var fn = ""
                    synchronized(lock) {
                        fn = "$stem.$ext"; var k = 2
                        while (fn.lowercase() in used) { fn = "$stem ($k).$ext"; k++ }
                        used.add(fn.lowercase())
                    }
                    var f = File(sub, fn)
                    var size = 0L
                    r.body!!.byteStream().use { ins ->
                        f.outputStream().use { out ->
                            val buf = ByteArray(65536)
                            while (true) {
                                if (job.stop) break
                                while (job.isPaused() && !job.stop) Thread.sleep(500)
                                val n = ins.read(buf); if (n < 0) break
                                out.write(buf, 0, n); job.addBytes(n.toLong()); size += n
                                if (size > maxBytes) break
                            }
                        }
                    }
                    if (job.stop || size > maxBytes) { f.delete(); return }
                    if (smart) f = synchronized(lock) { smartRename(f, hints[durl], used) }
                    synchronized(lock) {
                        sd.put(durl, JSONObject().put("file", Store.rel(job.folder, f)).put("size", size).put("src", src)
                            .put("date", Store.now("yyyy-MM-dd")).put("hint", hints[durl]?.json() ?: JSONObject.NULL))
                        Store.saveState(job.folder, st); newN++
                    }
                    job.addFile(f, src)
                    job.log("  ⬇ ${f.name}  (${humanSize(size)})")
                }
            } catch (e: Exception) {
                job.log("  ✖ فشل تنزيل $durl: ${e.message}")
            } finally { synchronized(lock) { job.done++ } }
        }

        fun addDoc(durl: String, src: String, h: Hint?) {
            if (h != null) hints.putIfAbsent(durl, h)
            if (!seenDocs.add(durl)) return
            job.total++
            if (scanOnly) {
                job.done++
                val fname = unq(urlPath(durl).substringAfterLast('/')).ifEmpty { durl }
                val hh = hints[durl]
                val nice = if (isGenericName(fname.substringBeforeLast('.'))) (hh?.text?.ifEmpty { hh.ctx } ?: "") else ""
                job.found.put(JSONObject().put("url", durl).put("src", src).put("ext", urlExt(durl).ifEmpty { "?" }.uppercase())
                    .put("section", if (src.startsWith("http")) urlSection(src) else "عام").put("title", nice.ifEmpty { fname }).put("exists", exists(durl)))
            } else futures.add(pool.submit(Runnable { download(durl, src) }))
        }

        if (given != null && given.length() > 0) {
            for (i in 0 until given.length()) given.getJSONObject(i).let { addDoc(it.optString("url"), it.optString("src"), Hint.of(it.optJSONObject("hint"))) }
        } else {
            val queue = ArrayDeque(listOf(start to 0)); val seenPages = hashSetOf(start); var pagesDone = 0
            while (queue.isNotEmpty() && pagesDone < maxPages && !job.stop) {
                job.waitPause(); if (job.stop) break
                val (url, depth) = queue.removeFirst()
                try {
                    val pg: Page
                    if (human) {
                        if (urlExt(url) in wanted) { addDoc(url, "رابط مباشر", null); pagesDone++; continue }
                        Renderer.load(url, 60000)
                        if (!Renderer.passChallenge(job, true)) { job.log("  ✖ لم يتم اجتياز صفحة التحقق: $url"); continue }
                        pg = Page(200, "text/html", Renderer.currentUrl(), Renderer.html())
                    } else {
                        pg = Net.text(url, insecure)
                        if (pg.status in listOf(403, 429, 503) && CHALLENGE_RE.containsMatchIn(pg.body.take(5000))) {
                            job.log("🛡 الموقع يعرض صفحة تحقق «أنا إنسان» ويمنع الفحص الآلي: $url")
                            if (pagesDone == 0) job.log("  فعّل خيار «🛡 تحقق أنا إنسان» في هذا التبويب وأعد التشغيل.")
                            pagesDone++; continue
                        }
                        if (!pg.contentType.contains("html")) {
                            val ext = MIME_MAP[pg.contentType.substringBefore(";").trim()]
                            if (ext != null && ext in wanted) addDoc(url, "رابط مباشر", null)
                            pagesDone++; continue
                        }
                    }
                    pagesDone++
                    val doc = Jsoup.parse(pg.body, pg.url)
                    val ptitle = doc.title()
                    var found = 0
                    for ((tag, attr) in listOf("a" to "href", "iframe" to "src", "embed" to "src", "object" to "data", "link" to "href", "source" to "src")) {
                        for (el in doc.select("$tag[$attr]")) {
                            val v = el.attr(attr)
                            if (v.isEmpty() || v.startsWith("mailto:") || v.startsWith("javascript:") || v.startsWith("tel:") || v.startsWith("#")) continue
                            var absu = normUrl(el.absUrl(attr).ifEmpty { joinUrl(pg.url, v) })
                            Regex("[?&](?:file|url|src|doc)=([^&]+)", RegexOption.IGNORE_CASE).find(absu)?.let { m ->
                                if (urlExt(unq(m.groupValues[1])) in wanted) absu = joinUrl(pg.url, unq(m.groupValues[1]))
                            }
                            if (!absu.startsWith("http")) continue
                            val ext = urlExt(absu)
                            val internal = sameSite(absu, baseHost, subs)
                            if (ext in wanted) {
                                if (internal || allowExt) { addDoc(absu, url, linkHint(el, ptitle)); found++ }
                            } else if (internal && ext !in SKIP_EXT && tag == "a") {
                                if (headCheck && Regex("(download|file|attach|getfile|document|uploads|dl)", RegexOption.IGNORE_CASE).containsMatchIn(absu) && absu !in seenPages) {
                                    try {
                                        val ht = Net.get(absu, insecure, 15).use { it.header("Content-Type") ?: "" }.substringBefore(";").trim().lowercase()
                                        val e2 = MIME_MAP[ht]
                                        if (e2 != null && (e2 in wanted || e2.take(3) in wanted)) { seenPages.add(absu); addDoc(absu, url, linkHint(el, ptitle)); found++; continue }
                                    } catch (e: Exception) {}
                                }
                                if (depth < maxDepth && absu !in seenPages && !Regex("(logout|signout|wp-admin|/feed|replytocom|/wp-json)", RegexOption.IGNORE_CASE).containsMatchIn(absu)) {
                                    seenPages.add(absu); queue.addLast(absu to depth + 1)
                                }
                            }
                        }
                    }
                    job.log("[$pagesDone] فحص: $url  → $found وثيقة | بالانتظار: ${queue.size}")
                } catch (e: Exception) { job.log("✖ تعذر فتح $url: ${e.message}") }
                delay(delayMs)
            }
            job.log("انتهى الزحف: $pagesDone صفحة، ${seenDocs.size} وثيقة.")
        }

        if (scanOnly) {
            pool.shutdown()
            val n = (0 until job.found.length()).count { !job.found.getJSONObject(it).optBoolean("exists") }
            job.log("✔ وُجد ${job.found.length()} وثيقة — منها $n جديدة. اختر ما تريد ثم اضغط «تنزيل المحدد».")
            job.finish(); return
        }
        job.log("بانتظار اكتمال التنزيلات...")
        futures.forEach { try { it.get() } catch (e: Exception) {} }
        pool.shutdown()
        if (skipN > 0) job.log("⏭ $skipN وثيقة موجودة مسبقاً تم تخطيها")
        if (sd.length() > 0) {
            val sb = StringBuilder("﻿الملف,الحجم,تاريخ التنزيل,رابط الوثيقة,الصفحة المصدر\n")
            fun csv(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
            sd.keys().forEach { u -> val e = sd.getJSONObject(u)
                sb.append(listOf(e.optString("file"), humanSize(e.optLong("size")), e.optString("date"), u, e.optString("src")).joinToString(",") { csv(it) }).append("\n") }
            File(job.folder, "تقرير الوثائق.csv").writeText(sb.toString())
        }
        job.finish("انتهت العملية ✅ — $newN وثيقة جديدة")
    }
}
