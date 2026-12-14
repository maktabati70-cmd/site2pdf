package com.alshami.site2pdf

import android.print.PrintAttributes
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitWidthDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Entry(val title: String, val url: String, val file: File, var pages: Int)

object PdfOps {
    @Volatile private var ready = false
    fun init() { if (!ready) { PDFBoxResourceLoader.init(Store.app); ready = true } }

    fun pageCount(f: File): Int = try { init(); PDDocument.load(f).use { it.numberOfPages } } catch (e: Exception) { 0 }

    private val MARGINS = mapOf("none" to 0, "small" to 236, "normal" to 551, "wide" to 866)

    fun attrs(p: JSONObject): PrintAttributes {
        var ms = when (p.optString("paper", "A4")) {
            "A3" -> PrintAttributes.MediaSize.ISO_A3
            "A5" -> PrintAttributes.MediaSize.ISO_A5
            "Letter" -> PrintAttributes.MediaSize.NA_LETTER
            "Legal" -> PrintAttributes.MediaSize.NA_LEGAL
            else -> PrintAttributes.MediaSize.ISO_A4
        }
        if (p.optBoolean("landscape")) ms = ms.asLandscape()
        val m = MARGINS[p.optString("margin", "small")] ?: 236
        return PrintAttributes.Builder().setMediaSize(ms)
            .setResolution(PrintAttributes.Resolution("pdf", "pdf", 300, 300))
            .setMinMargins(PrintAttributes.Margins(m, m, m, m))
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()
    }

    fun tocAttrs(p: JSONObject): PrintAttributes = attrs(JSONObject().put("paper", p.optString("paper", "A4")).put("margin", "normal"))

    /** يضيف أرقام الصفحات فوق كل صفحة */
    fun stampNumbers(doc: PDDocument, start: Int, fmt: String, pos: String, skipFirst: Int = 0) {
        val font = PDType1Font.HELVETICA_BOLD
        val total = doc.numberOfPages
        for (i in skipFirst until total) {
            val page = doc.getPage(i)
            val w = page.mediaBox.width; val h = page.mediaBox.height
            val n = start + i - skipFirst; val tot = start + total - skipFirst - 1
            val txt = when (fmt) { "dash" -> "- $n -"; "of" -> "$n / $tot"; "page" -> "Page $n of $tot"; else -> "$n" }
            val fs = 9.5f
            val tw = font.getStringWidth(txt) / 1000f * fs
            val parts = pos.split("-")
            val y = if (parts[0] == "bottom") 14f else h - 22f
            val x = when (parts.getOrElse(1) { "center" }) { "left" -> 24f; "right" -> w - tw - 24f; else -> (w - tw) / 2 }
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                cs.setNonStrokingColor(1f, 1f, 1f)
                cs.addRect(x - 6, y - 4, tw + 12, fs + 7)
                cs.fill()
                cs.beginText()
                cs.setNonStrokingColor(0.15f, 0.15f, 0.15f)
                cs.setFont(font, fs)
                cs.newLineAtOffset(x, y)
                cs.showText(txt)
                cs.endText()
            }
        }
    }

    fun stampFile(f: File, fmt: String, pos: String) {
        init()
        val tmp = File(f.parentFile, f.name + ".tmp")
        PDDocument.load(f).use { d -> stampNumbers(d, 1, fmt, pos); d.save(tmp) }
        tmp.renameTo(f)
    }

    fun tocHtml(entries: List<Triple<String, String, Int>>, title: String): String {
        val rows = entries.mapIndexed { k, e ->
            "<tr><td class='i'>${k + 1}</td><td class='t'>${esc(e.first)}<div class='u'>${esc(e.second)}</div></td><td class='p'>${e.third}</td></tr>"
        }.joinToString("")
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return """<!DOCTYPE html><html dir="rtl" lang="ar"><head><meta charset="utf-8"><style>
body{font-family:sans-serif;margin:0;padding:10px 4px;color:#111}
h1{text-align:center;font-size:22px;margin:0 0 4px}.s{text-align:center;color:#666;font-size:11px;margin-bottom:14px;direction:ltr}
table{width:100%;border-collapse:collapse;font-size:12.5px}td{border-bottom:1px dotted #bbb;padding:6px 4px;vertical-align:top}
.i{width:34px;color:#888}.p{width:50px;text-align:left;font-weight:bold}.u{color:#888;font-size:9.5px;direction:ltr;text-align:right;word-break:break-all}
tr{page-break-inside:avoid}</style></head><body><h1>فهرس المحتويات</h1><div class="s">${esc(title)} — $today</div><table>$rows</table></body></html>"""
    }

    /** يدمج ملفات PDF في كتاب واحد مع فهرس أول الكتاب وعلامات مرجعية وترقيم */
    suspend fun buildBook(job: Job, entries: List<Entry>, out: File, title: String, p: JSONObject): Int {
        init()
        val fmt = p.optString("num_format", "dash")
        val pos = p.optString("num_pos", "bottom-center")
        val start = p.optInt("num_start", 1)
        var tocFile: File? = null
        if (p.optBoolean("toc", true) && entries.size > 1) {
            tocFile = File(out.parentFile, "_toc.pdf")
            var tocPages = 0
            for (pass in 0 until 4) {
                var cur = start + tocPages
                val rows = entries.map { e -> Triple(e.title, e.url, cur).also { cur += e.pages } }
                Renderer.loadHtml(tocHtml(rows, title))
                Renderer.printPdf(tocFile, tocAttrs(p))
                val n = pageCount(tocFile)
                if (n == tocPages) break
                tocPages = n
            }
        }
        val outDoc = PDDocument()
        val sources = ArrayList<PDDocument>()
        val outline = PDDocumentOutline()
        try {
            fun addFrom(f: File, label: String) {
                val src = PDDocument.load(f); sources.add(src)
                val first = outDoc.numberOfPages
                for (pg in src.pages) outDoc.importPage(pg)
                if (outDoc.numberOfPages > first) {
                    val item = PDOutlineItem()
                    item.title = label.take(120)
                    item.destination = PDPageFitWidthDestination().apply { page = outDoc.getPage(first) }
                    outline.addLast(item)
                }
            }
            tocFile?.let { addFrom(it, "فهرس المحتويات") }
            for (e in entries) {
                try { addFrom(e.file, e.title) } catch (ex: Exception) { job.log("  ⚠ تخطي ملف تالف: ${e.file.name}") }
            }
            outDoc.documentCatalog.documentOutline = outline
            if (fmt != "none") stampNumbers(outDoc, start, fmt, pos)
            outDoc.documentInformation.title = title
            outDoc.documentInformation.creator = "Site2PDF - تطوير أبو عبدالله الشامي"
            outDoc.save(out)
            return outDoc.numberOfPages
        } finally {
            outDoc.close(); sources.forEach { it.close() }
            tocFile?.delete()
        }
    }
}
