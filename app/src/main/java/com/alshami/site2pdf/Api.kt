package com.alshami.site2pdf

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

interface Host {
    fun openFolder(dir: File)
    fun shareFile(f: File, mime: String)
}

/** نفس واجهة برنامج الكمبيوتر (/api/...) لكن داخل التطبيق */
object Api {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var host: Host? = null

    private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")
    private fun err(msg: String) = JSONObject().put("error", msg).toString()
    private fun ok() = JSONObject().put("ok", true).toString()

    fun handle(method: String, path: String, body: String): String = try {
        val q = path.substringAfter('?', "")
        val parts = path.substringBefore('?').removePrefix("/api/").split("/").map { dec(it) }
        val b = if (body.isNotBlank()) JSONObject(body) else JSONObject()
        route(method.uppercase(), parts, b, q)
    } catch (e: Throwable) { err("${e.javaClass.simpleName}: ${e.message}") }

    private fun route(m: String, p: List<String>, b: JSONObject, q: String): String = when {
        p[0] == "start" -> start(p[1], b)
        p[0] == "job" && p.size == 2 -> Jobs.map[p[1]]?.toJson()?.toString() ?: err("غير موجود")
        p[0] == "job" && p.size == 3 -> jobAction(p[1], p[2])
        p[0] == "projects" -> projects()
        p[0] == "project" && p.size == 2 && m == "DELETE" -> deleteProject(p[1])
        p[0] == "project" && p.size == 3 && p[2] == "files" -> projectFiles(p[1], q.contains("pages=1"))
        p[0] == "project" && p.size == 3 && p[2] == "file" && m == "DELETE" -> deleteFile(p[1], param(q, "rel"))
        p[0] == "project" && p.size == 3 && p[2] == "open" -> { host?.openFolder(Store.projDir(p[1])); ok() }
        p[0] == "project" && p.size == 3 && p[2] == "zip" -> { zipAndShare(listOf(Store.projDir(p[1])), p[1]); ok() }
        p[0] == "sources" -> JSONObject().put("sources", JSONArray()).put("presets", JSONArray()).toString()
        p[0] == "env" -> JSONObject().put("android", true).put("root", Store.root.absolutePath).put("allFiles", Store.hasAllFiles()).toString()
        else -> err("هذه الميزة غير متاحة في هذه النسخة")
    }

    private fun param(q: String, k: String) = q.split("&").firstOrNull { it.startsWith("$k=") }?.substringAfter("=")?.let { dec(it) } ?: ""

    private fun start(kind: String, b: JSONObject): String {
        val runner: (suspend (Job) -> Unit) = when (kind) {
            "pdf" -> { j -> PdfJob.run(j) }
            "discover" -> { j -> PdfJob.discover(j) }
            "docs" -> { j -> DocsJob.run(j) }
            "batch" -> { j -> runBatch(j) }
            "mergesel" -> { j -> runMergeSel(j) }
            else -> return err("هذه الميزة غير متاحة في هذه النسخة")
        }
        val job = Job(kind, b)
        scope.launch { runner(job) }
        return JSONObject().put("id", job.id).put("project", job.project).toString()
    }

    private fun jobAction(id: String, action: String): String {
        val j = Jobs.map[id] ?: return err("غير موجود")
        when (action) {
            "stop" -> { j.stop = true; j.setPaused(false); j.log("طلب إيقاف...") }
            "pause" -> j.setPaused(!j.paused)
            "clear" -> j.clearLog()
            "open" -> host?.openFolder(j.folder)
            "zip" -> zipAndShare(if (j.kind == "batch") j.projects.map { Store.projDir(it) } else listOf(j.folder), j.project.ifEmpty { "batch" })
        }
        return JSONObject().put("ok", true).put("paused", j.paused).toString()
    }

    private suspend fun runBatch(job: Job) {
        val p = job.params
        try {
            val lines = p.optString("sites").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            val task = p.optString("task", "pdf")
            job.total = lines.size
            job.log("Site2PDF $VERSION — دفعة من ${lines.size} موقع (${if (task == "pdf") "تحويل إلى PDF" else "تنزيل الوثائق"})")
            for ((i, line) in lines.withIndex()) {
                job.waitPause(); if (job.stop) break
                var name = ""; var url = line
                if ("|" in line) {
                    val a = line.split("|", limit = 2).map { it.trim() }
                    if (a[0].startsWith("http")) { url = a[0]; name = a[1] } else { name = a[0]; url = a[1] }
                }
                val cp = JSONObject((p.optJSONObject(if (task == "pdf") "pdf" else "docs") ?: JSONObject()).toString())
                cp.put("url", url).put("project", name)
                listOf("items", "urls", "url_list", "scan_only").forEach { cp.remove(it) }
                if (task == "pdf") cp.put("mode", "site")
                val child = Job(task, cp, job)
                job.projects.add(child.project)
                job.log("════ (${i + 1}/${lines.size}) $url  →  مجلد: ${child.project}")
                if (task == "pdf") PdfJob.run(child) else DocsJob.run(child)
                if (child.status == "error") job.log("  ✖ فشل هذا الموقع — أنتقل للتالي")
                job.done = i + 1
            }
            job.finish("انتهت الدفعة ✅ — ${job.done} موقع")
        } catch (e: Throwable) { job.fail(e) }
    }

    private suspend fun runMergeSel(job: Job) {
        val p = job.params
        try {
            val rels = p.optJSONArray("files") ?: JSONArray()
            val files = (0 until rels.length()).map { File(job.folder, rels.getString(it)) }.filter { it.extension.equals("pdf", true) && it.exists() }
            if (files.size < 2) throw IllegalArgumentException("اختر ملفين على الأقل للدمج")
            job.total = files.size
            val entries = ArrayList<Entry>()
            for (f in files) {
                job.waitPause(); if (job.stop) break
                val n = PdfOps.pageCount(f)
                if (n > 0) {
                    var t = f.nameWithoutExtension
                    if (p.optBoolean("strip_numbers", true)) t = t.replace(Regex("^\\d{2,5}\\s*-\\s*"), "")
                    entries.add(Entry(t, "", f, n))
                } else job.log("  ⚠ تخطي ${f.name}")
                job.done++
            }
            val name = safeName(p.optString("out_name").ifEmpty { "${job.project} - دمج" }, 100)
            var out = File(job.folder, "$name.pdf"); var k = 2
            while (out.exists()) { out = File(job.folder, "$name ($k).pdf"); k++ }
            if (!Renderer.acquire(job)) { job.finish(); return }
            try {
                job.log("📚 دمج ${entries.size} ملف في «${out.name}»...")
                val n = PdfOps.buildBook(job, entries, out, p.optString("out_name").ifEmpty { job.project }, p)
                job.addFile(out, "دمج")
                job.mainFile = JSONObject().put("name", out.name).put("url", Store.fileUrl(job.project, out.name))
                job.finish("✔ تم الدمج: ${out.name} — $n صفحة (${humanSize(out.length())})")
            } finally { Renderer.release() }
        } catch (e: Throwable) { job.fail(e) }
    }

    private fun projects(): String {
        val out = JSONArray()
        val dirs = Store.root.listFiles()?.filter { it.isDirectory && !it.name.startsWith("_") }?.sortedByDescending { it.lastModified() } ?: emptyList()
        for (d in dirs) {
            val st = Store.loadState(d)
            val size = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val book = File(d, "${d.name} - كامل.pdf")
            out.put(JSONObject().put("name", d.name).put("site", st.optString("site")).put("pages", st.getJSONObject("pages").length())
                .put("docs", st.getJSONObject("docs").length()).put("size", humanSize(size)).put("indexed", 0)
                .put("updated", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(d.lastModified())))
                .put("book", if (book.exists()) Store.fileUrl(d.name, book.name) else "").put("mdocs", ""))
        }
        return out.toString()
    }

    private val LIST_EXT = setOf("pdf", "epub", "doc", "docx", "djvu", "mobi", "rtf", "odt", "txt", "zip", "rar", "7z", "xls", "xlsx", "ppt", "pptx", "html", "csv")

    private fun projectFiles(name: String, pages: Boolean): String {
        val d = Store.projDir(name); val out = JSONArray()
        if (!d.isDirectory) return out.toString()
        d.walkTopDown().onEnter { it == d || (!it.name.startsWith("_") && (pages || it.name != PAGES_DIR)) }
            .filter { it.isFile && !it.name.startsWith("_") && it.extension.lowercase() in LIST_EXT }
            .sortedBy { it.absolutePath }
            .forEach { f ->
                val rel = Store.rel(d, f)
                out.put(JSONObject().put("rel", rel).put("name", f.name).put("dir", rel.substringBeforeLast('/', "")).put("ext", f.extension.lowercase())
                    .put("size", humanSize(f.length())).put("bytes", f.length()).put("scanned", JSONObject.NULL)
                    .put("has_ocr", false).put("is_ocr", false).put("has_comp", false)
                    .put("url", Store.fileUrl(name, rel)).put("mtime", f.lastModified() / 1000))
            }
        return out.toString()
    }

    private fun deleteProject(name: String): String {
        val d = Store.projDir(name)
        if (!d.isDirectory || d == Store.root) return err("غير موجود")
        if (Jobs.map.values.any { it.project == name && it.status == "running" }) return err("يوجد عمل جارٍ على هذا المشروع — أوقفه أولاً")
        d.deleteRecursively()
        return JSONObject().put("ok", !d.exists()).toString()
    }

    private fun deleteFile(name: String, rel: String): String {
        val d = Store.projDir(name); val f = File(d, rel).canonicalFile
        if (!f.path.startsWith(d.canonicalPath + "/") || !f.exists()) return err("غير موجود")
        if (f.isDirectory) f.deleteRecursively() else f.delete()
        val st = Store.loadState(d)
        for (sect in listOf("docs", "pages")) {
            val o = st.getJSONObject(sect)
            o.keys().asSequence().toList().filter { File(d, o.getJSONObject(it).optString("file")).canonicalPath.startsWith(f.path) }.forEach { o.remove(it) }
        }
        Store.saveState(d, st)
        return ok()
    }

    fun zipAndShare(dirs: List<File>, name: String) {
        scope.launch {
            val zip = File(Store.app.cacheDir, safeName(name, 60) + ".zip")
            ZipOutputStream(zip.outputStream().buffered()).use { z ->
                for (d in dirs) d.walkTopDown().onEnter { it == d || !it.name.startsWith("_") }.filter { it.isFile && !it.name.startsWith("_") }.forEach { f ->
                    z.putNextEntry(ZipEntry(d.name + "/" + Store.rel(d, f))); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
                }
            }
            host?.shareFile(zip, "application/zip")
        }
    }

    /** ملف داخل المشاريع من رابط /proj/... (مع التحقق من عدم الخروج من المجلد) */
    fun projFile(path: String): File? {
        val parts = path.removePrefix("/proj/").split("/").map { dec(it) }
        if (parts.size < 2) return null
        val d = Store.projDir(parts[0])
        val f = File(d, parts.drop(1).joinToString("/")).canonicalFile
        return if (f.path.startsWith(d.canonicalPath + "/") && f.isFile) f else null
    }
}
