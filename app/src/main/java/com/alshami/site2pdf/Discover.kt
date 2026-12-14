package com.alshami.site2pdf

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

data class Found(val date: String, val url: String, val title: String, val type: String, val section: String)

/** اكتشاف كل مقالات الموقع مرتبة: WordPress.com ← WordPress REST ← خريطة الموقع ← زحف سريع */
object Discover {
    private fun unescape(s: String) = Parser.unescapeEntities(s, false)

    private fun json(url: String): Pair<Any?, Map<String, String>> = try {
        Net.get(url).use { r ->
            val ct = r.header("Content-Type") ?: ""
            if (r.code != 200 || !ct.contains("json")) null to emptyMap()
            else {
                val t = r.body?.string() ?: ""
                val v = if (t.trimStart().startsWith("[")) JSONArray(t) else JSONObject(t)
                v to mapOf("pages" to (r.header("X-WP-TotalPages") ?: "1"))
            }
        }
    } catch (e: Exception) { null to emptyMap() }

    fun site(start: String, job: Job, order: String, wantPages: Boolean): List<Found> {
        val host = uri(start)?.host ?: ""
        val root = "${uri(start)?.scheme ?: "https"}://$host"
        val items = ArrayList<Found>()
        val types = if (wantPages) listOf("post", "page") else listOf("post")

        // 1) WordPress.com
        try {
            for (typ in types) {
                var page = 1
                while (!job.stop) {
                    val (d, _) = json("https://public-api.wordpress.com/rest/v1.1/sites/$host/posts?number=100&page=$page&order_by=date&order=ASC&type=$typ&fields=URL,date,title,categories")
                    val posts = (d as? JSONObject)?.optJSONArray("posts") ?: break
                    if (posts.length() == 0) break
                    for (i in 0 until posts.length()) {
                        val x = posts.getJSONObject(i)
                        val cats = x.optJSONObject("categories")?.keys()?.asSequence()?.toList() ?: emptyList()
                        val sec = if (typ == "page") "صفحات ثابتة" else cats.firstOrNull()?.let { unescape(it) } ?: ""
                        items.add(Found(x.optString("date"), x.optString("URL"), unescape(x.optString("title")), typ, sec))
                    }
                    job.log("  WordPress.com: ${items.size} / ${(d as JSONObject).opt("found") ?: "?"}")
                    if (posts.length() < 100) break
                    page++
                }
            }
            if (items.isNotEmpty()) job.log("✔ تم جلب قائمة المقالات من WordPress.com API (${items.size})")
        } catch (e: Exception) { job.log("  (WordPress.com API غير متاح)") }

        // 2) WordPress REST
        if (items.isEmpty()) {
            val catMap = HashMap<Int, String>()
            var cp = 1
            while (cp < 20) {
                val (d, h) = json("$root/wp-json/wp/v2/categories?per_page=100&page=$cp&_fields=id,name")
                val a = d as? JSONArray ?: break
                for (i in 0 until a.length()) a.getJSONObject(i).let { catMap[it.optInt("id")] = unescape(it.optString("name")) }
                if (cp >= (h["pages"]?.toIntOrNull() ?: 1)) break
                cp++
            }
            for ((typ, ep) in if (wantPages) listOf("post" to "posts", "page" to "pages") else listOf("post" to "posts")) {
                var page = 1
                while (!job.stop) {
                    val (d, h) = json("$root/wp-json/wp/v2/$ep?per_page=100&page=$page&orderby=date&order=asc&_fields=link,date,title,categories")
                    val a = d as? JSONArray ?: break
                    for (i in 0 until a.length()) {
                        val x = a.getJSONObject(i)
                        val t = x.optJSONObject("title")?.optString("rendered") ?: x.optString("title")
                        val cid = x.optJSONArray("categories")?.optInt(0, -1) ?: -1
                        val sec = if (typ == "page") "صفحات ثابتة" else catMap[cid] ?: ""
                        items.add(Found(x.optString("date"), x.optString("link"), unescape(t), typ, sec))
                    }
                    val tp = h["pages"]?.toIntOrNull() ?: 1
                    job.log("  WP REST ($ep): صفحة $page/$tp — ${items.size}")
                    if (page >= tp) break
                    page++
                }
            }
            if (items.isNotEmpty()) job.log("✔ تم جلب قائمة المقالات من WordPress REST (${items.size})")
        }

        // 3) خريطة الموقع
        if (items.isEmpty()) {
            val cands = ArrayList<String>()
            try { Regex("(?im)^sitemap:\\s*(\\S+)").findAll(Net.text("$root/robots.txt").body).forEach { cands.add(it.groupValues[1]) } } catch (e: Exception) {}
            cands.addAll(listOf("$root/wp-sitemap.xml", "$root/sitemap.xml", "$root/sitemap_index.xml"))
            val seen = HashSet<String>(); val found = LinkedHashMap<String, String>()
            val stack = ArrayDeque(cands.distinct())
            while (stack.isNotEmpty() && seen.size < 200 && !job.stop) {
                val sm = stack.removeFirst()
                if (!seen.add(sm)) continue
                try {
                    val pg = Net.text(sm)
                    if (pg.status != 200 || !pg.body.trimStart().startsWith("<")) continue
                    val doc = Jsoup.parse(pg.body, sm, Parser.xmlParser())
                    doc.select("sitemap > loc").forEach { l ->
                        val u = l.text().trim()
                        if (u.isNotEmpty() && !Regex("(tag|category|author|user|taxonom)", RegexOption.IGNORE_CASE).containsMatchIn(u)) stack.addLast(u)
                    }
                    doc.select("url").forEach { ue ->
                        val u = ue.selectFirst("loc")?.text()?.trim() ?: return@forEach
                        found.putIfAbsent(u, ue.selectFirst("lastmod")?.text()?.trim() ?: "")
                    }
                    job.log("  sitemap: $sm — ${found.size} رابط")
                } catch (e: Exception) {}
            }
            for ((u, d) in found) {
                if (urlExt(u) in SKIP_EXT || ARCHIVE_RE.containsMatchIn(u)) continue
                val m = Regex("/(\\d{4})/(\\d{2})(?:/(\\d{2}))?/").find(u)
                val date = if (m != null) "${m.groupValues[1]}-${m.groupValues[2]}-${m.groupValues[3].ifEmpty { "01" }}" else d
                items.add(Found(date, u, "", "post", ""))
            }
            if (items.isNotEmpty()) job.log("✔ تم جلب الروابط من خريطة الموقع (${items.size})")
        }

        val uniq = LinkedHashMap<String, Found>()
        items.forEach { uniq.putIfAbsent(normUrl(it.url), it) }
        val posts = uniq.values.filter { it.type == "post" }.sortedBy { it.date.ifEmpty { "9999" } }.let { if (order == "desc") it.reversed() else it }
        val pages = uniq.values.filter { it.type != "post" }.sortedBy { it.title }
        val all = if (order == "pages_first") pages + posts else posts + pages
        return all.map { it.copy(section = it.section.ifEmpty { urlSection(it.url) }) }
    }

    fun quickCrawl(start: String, job: Job, maxPages: Int, include: List<String>, exclude: List<String>): List<Found> {
        val base = hostKey(start)
        val queue = ArrayDeque(listOf(start)); val seen = hashSetOf(start); val out = ArrayList<Found>()
        while (queue.isNotEmpty() && out.size < maxPages && !job.stop) {
            job.waitPause()
            val u = queue.removeFirst()
            try {
                val pg = Net.text(u, timeoutSec = 20)
                if (!pg.contentType.contains("html")) continue
                val doc = Jsoup.parse(pg.body, pg.url)
                out.add(Found("", u, doc.title(), "post", urlSection(u)))
                for (a in doc.select("a[href]")) {
                    val l = normUrl(a.absUrl("href"))
                    if (!l.startsWith("http") || l in seen || !sameSite(l, base) || urlExt(l) in SKIP_EXT || ARCHIVE_RE.containsMatchIn(l)) continue
                    if (Regex("(login|logout|wp-admin|mailto:)", RegexOption.IGNORE_CASE).containsMatchIn(l)) continue
                    if (include.isNotEmpty() && include.none { l.contains(it) }) continue
                    if (exclude.any { l.contains(it) }) continue
                    seen.add(l); queue.addLast(l)
                }
                if (out.size % 10 == 0) job.log("  زحف: ${out.size} صفحة | بالانتظار ${queue.size}")
            } catch (e: Exception) {}
        }
        return out
    }
}

fun splitKw(s: String?): List<String> = (s ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
