package com.alshami.site2pdf

import android.content.Context
import android.os.Build
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

const val PAGES_DIR = "صفحات"
const val DOCS_DIR = "وثائق"

object Store {
    lateinit var root: File
    lateinit var app: Context

    fun init(ctx: Context) {
        app = ctx.applicationContext
        root = pickRoot()
        root.mkdirs()
    }

    fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true

    fun pickRoot(): File {
        val pub = File(Environment.getExternalStorageDirectory(), "Site2PDF")
        if (hasAllFiles()) {
            pub.mkdirs()
            if (pub.canWrite()) return pub
        }
        return File(app.getExternalFilesDir(null), "Site2PDF")
    }

    fun projDir(name: String) = File(root, safeName(name, 60))

    fun projectName(p: JSONObject): String {
        var name = p.optString("project").trim()
        if (name.isEmpty()) {
            var u = p.optString("url")
            if (u.isEmpty()) p.optJSONArray("items")?.optJSONObject(0)?.let { u = it.optString("url") }
            if (u.isEmpty()) p.optJSONArray("urls")?.optJSONObject(0)?.let { u = it.optString("url") }
            if (u.isEmpty()) u = p.optString("url_list").trim().lines().firstOrNull() ?: ""
            if (u.isNotEmpty() && !u.startsWith("http")) u = "https://$u"
            name = if (u.isNotEmpty()) hostKey(u) else ""
        }
        return safeName(name.ifEmpty { "مشروع" }, 60)
    }

    private val stateLock = Any()

    fun loadState(folder: File): JSONObject {
        val f = File(folder, "_state.json")
        val d = try { JSONObject(f.readText()) } catch (e: Exception) { JSONObject() }
        if (!d.has("pages")) d.put("pages", JSONObject())
        if (!d.has("docs")) d.put("docs", JSONObject())
        return d
    }

    fun saveState(folder: File, st: JSONObject) = synchronized(stateLock) {
        folder.mkdirs()
        val tmp = File(folder, "_state.json.tmp")
        tmp.writeText(st.toString(1))
        tmp.renameTo(File(folder, "_state.json"))
    }

    fun rel(folder: File, f: File): String = f.absolutePath.removePrefix(folder.absolutePath).trimStart('/')

    fun fileUrl(project: String, rel: String): String =
        "/proj/" + enc(project) + "/" + rel.split("/").joinToString("/") { enc(it) }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun now(fmt: String = "HH:mm:ss"): String = SimpleDateFormat(fmt, Locale.US).format(Date())
}

class Job(val kind: String, var params: JSONObject, val parent: Job? = null) {
    val id: String = SimpleDateFormat("yyyyMMdd_HHmmss_", Locale.US).format(Date()) + Integer.toHexString((Math.random() * 65535).toInt())
    @Volatile var status = "running"
    private val logs = ArrayList<String>()
    @Volatile var done = 0
    @Volatile var total = 0
    val files = ArrayList<JSONObject>()
    var found = JSONArray()
    var mainFile: JSONObject? = null
    @Volatile private var stopFlag = false
    @Volatile var paused = false
    val projects = ArrayList<String>()
    val project: String
    val folder: File

    private val started = System.currentTimeMillis()
    @Volatile var ended = 0L
    private var pausedTotal = 0L
    private var pauseStart = 0L
    @Volatile var bytes = 0L
    @Volatile var bytesTotal = 0L
    private val samples = ArrayDeque<Pair<Long, Long>>()

    init {
        if (kind == "batch") { project = ""; folder = Store.root }
        else { project = Store.projectName(params); folder = Store.projDir(project); folder.mkdirs() }
        Jobs.map[id] = this
    }

    var stop: Boolean
        get() = stopFlag || (parent?.stop ?: false)
        set(v) { stopFlag = v }

    fun isPaused(): Boolean = paused || (parent?.isPaused() ?: false)

    fun setPaused(v: Boolean) {
        if (v && !paused) pauseStart = System.currentTimeMillis()
        else if (!v && paused && pauseStart > 0) { pausedTotal += System.currentTimeMillis() - pauseStart; pauseStart = 0 }
        paused = v
    }

    fun waitPause() {
        var told = false
        while (isPaused() && !stop) {
            if (!told) { log("⏸ متوقف مؤقتاً..."); told = true }
            Thread.sleep(500)
        }
        if (told && !stop) log("▶ استئناف")
    }

    fun log(msg: String) {
        val line = "[${Store.now()}] $msg"
        synchronized(logs) { logs.add(line); if (logs.size > 2000) logs.subList(0, 500).clear() }
        parent?.let { p -> synchronized(p.logs) { p.logs.add(line) } }
    }

    fun clearLog() = synchronized(logs) { logs.clear() }

    fun addBytes(n: Long) { bytes += n; parent?.addBytes(n) }

    fun addFile(f: File, src: String = "") {
        val item = JSONObject().put("name", f.name).put("url", Store.fileUrl(project, Store.rel(folder, f)))
            .put("size", humanSize(f.length())).put("src", src)
        synchronized(files) { files.add(item) }
        parent?.let { p -> synchronized(p.files) { p.files.add(item) } }
    }

    fun finish(msg: String = "انتهت العملية ✅") {
        status = if (stop) "stopped" else "done"
        log(if (!stop) msg else "⏹ تم الإيقاف — حُفظ ما تم إنجازه")
    }

    fun fail(e: Throwable) {
        status = "error"
        log("خطأ: ${e.javaClass.simpleName}: ${e.message}")
        e.stackTrace.take(4).forEach { log("    at $it") }
    }

    private fun stats(): JSONObject {
        val now = System.currentTimeMillis()
        val end = if (ended > 0) ended else now
        val active = maxOf(1L, end - started - pausedTotal - (if (pauseStart > 0) now - pauseStart else 0)) / 1000.0
        synchronized(samples) {
            samples.addLast(now to bytes)
            while (samples.size > 2 && now - samples.first().first > 8000) samples.removeFirst()
        }
        var speed = 0.0
        if (ended == 0L && pauseStart == 0L && samples.size >= 2) {
            val (t0, b0) = samples.first(); val (t1, b1) = samples.last()
            if (t1 - t0 > 500) speed = (b1 - b0) * 1000.0 / (t1 - t0)
        }
        if (ended > 0 && bytes > 0) speed = bytes / active
        var eta: Double? = null
        if (ended == 0L) {
            if (bytesTotal > 0 && speed > 0) eta = (bytesTotal - bytes) / speed
            else if (total > 0 && done > 0 && total > done) eta = (total - done) * (active / done)
        }
        val rate = if (done > 0) done / active * 60 else 0.0
        return JSONObject().put("elapsed", active.toLong()).put("eta", eta?.toLong() ?: JSONObject.NULL)
            .put("speed", speed).put("bytes", bytes).put("bytes_total", bytesTotal).put("rate", Math.round(rate * 10) / 10.0)
    }

    fun toJson(): JSONObject {
        if (status != "running" && ended == 0L) ended = System.currentTimeMillis()
        val st = if (status == "running" && isPaused()) "paused" else status
        val lg = synchronized(logs) { JSONArray(logs.takeLast(400)) }
        val fs = synchronized(files) { JSONArray(files.takeLast(500)) }
        return JSONObject().put("id", id).put("kind", kind).put("status", st).put("done", done).put("total", total)
            .put("logs", lg).put("files", fs).put("nfiles", files.size).put("main", mainFile ?: JSONObject.NULL)
            .put("project", project).put("found", if (status != "running") found else JSONArray())
            .put("scan", params.optBoolean("scan_only")).put("stats", stats())
    }
}

object Jobs {
    val map = ConcurrentHashMap<String, Job>()
}
