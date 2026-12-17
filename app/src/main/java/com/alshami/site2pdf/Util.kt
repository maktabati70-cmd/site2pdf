package com.alshami.site2pdf

import java.net.URI
import java.net.URLDecoder
import java.text.Normalizer
import java.util.Locale

const val VERSION = "Android 1.0"
const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
const val DESKTOP_WIDTH = 1280
const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

val DOC_TYPES = mapOf(
    "pdf" to listOf("pdf"), "doc" to listOf("doc"), "docx" to listOf("docx"), "xls" to listOf("xls", "xlsx"),
    "ppt" to listOf("ppt", "pptx"), "odt" to listOf("odt", "ods", "odp"), "rtf" to listOf("rtf"),
    "txt" to listOf("txt"), "epub" to listOf("epub"), "zip" to listOf("zip", "rar", "7z")
)
val MIME_MAP = mapOf(
    "application/pdf" to "pdf", "application/msword" to "doc",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
    "application/vnd.ms-excel" to "xls",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
    "application/vnd.ms-powerpoint" to "ppt",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
    "application/rtf" to "rtf", "application/epub+zip" to "epub", "application/zip" to "zip",
    "application/vnd.oasis.opendocument.text" to "odt"
)
val SKIP_EXT = ("jpg jpeg png gif webp svg ico bmp tif tiff css js json xml rss atom mp3 mp4 m4a wav ogg " +
        "webm avi mov mkv flv wmv zip rar 7z gz tar exe msi apk dmg iso pdf doc docx xls xlsx ppt pptx odt ods odp " +
        "rtf txt epub woff woff2 ttf eot").split(" ").toSet()
val AD_HOSTS = listOf("doubleclick", "googlesyndication", "googleadservices", "adservice", "adnxs", "taboola",
    "outbrain", "criteo", "amazon-adsystem", "adsystem", "pubmatic", "rubiconproject", "openx", "moatads",
    "scorecardresearch", "zedo", "propellerads", "popads", "mgid", "revcontent", "adform", "smartadserver",
    "yieldmo", "teads", "onesignal", "googletagservices", "hotjar")

val CHALLENGE_RE = Regex("(checking your browser|just a moment|confirm you are human|verify you are human|" +
        "i am human|are you a robot|not a robot|attention required|ddos protection|cf-browser-verification|" +
        "security check|enable javascript and cookies|تحقق من أنك إنسان|لست روبوت|التحقق من المتصفح)", RegexOption.IGNORE_CASE)
val ARCHIVE_RE = Regex("/(tag|category|author|page/\\d+|feed|comments|wp-json|attachment|search)(/|$)|\\?(s|p|replytocom|share)=", RegexOption.IGNORE_CASE)

fun safeName(s: String?, maxLen: Int = 80): String {
    var t = (s ?: "").replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001f]"), " ")
    t = t.replace(Regex("\\s+"), " ").trim().trim('.', ' ')
    if (t.length > maxLen) t = t.substring(0, maxLen).trim()
    return t.ifEmpty { "page" }
}

fun unq(s: String): String = try { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (e: Exception) { s }

fun normUrl(u: String): String {
    var x = u.trim()
    val h = x.indexOf('#'); if (h >= 0) x = x.substring(0, h)
    return x.replace(Regex("/index\\.(html?|php|aspx?)$", RegexOption.IGNORE_CASE), "/")
}

fun uri(u: String): URI? = try { URI(u.replace(" ", "%20")) } catch (e: Exception) { null }

fun hostKey(u: String): String {
    val h = (uri(u)?.host ?: "").lowercase(Locale.ROOT)
    return if (h.startsWith("www.")) h.substring(4) else h
}

fun sameSite(u: String, base: String, subdomains: Boolean = true): Boolean {
    val h = hostKey(u); if (h.isEmpty()) return false
    return h == base || (subdomains && h.endsWith(".$base"))
}

fun urlPath(u: String): String = uri(u)?.rawPath ?: ""
fun urlQuery(u: String): String = uri(u)?.rawQuery ?: ""

fun urlExt(u: String): String {
    val p = unq(urlPath(u)).lowercase(Locale.ROOT)
    Regex("\\.([a-z0-9]{2,5})$").find(p)?.let { return it.groupValues[1] }
    val q = unq(urlQuery(u)).lowercase(Locale.ROOT)
    return Regex("\\.([a-z0-9]{2,5})(?:&|$)").find(q)?.groupValues?.get(1) ?: ""
}

fun joinUrl(base: String, href: String): String = try { URI(base.replace(" ", "%20")).resolve(href.trim().replace(" ", "%20")).toString() } catch (e: Exception) { href }

fun humanSize(n0: Long): String {
    var n = n0.toDouble()
    for (u in listOf("B", "KB", "MB", "GB")) {
        if (n < 1024) return if (u == "B") "${n.toLong()} $u" else String.format(Locale.US, "%.1f %s", n, u)
        n /= 1024
    }
    return String.format(Locale.US, "%.1f TB", n)
}

private val AR_DIAC = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u06D6-\\u06ED\\u0640]")
fun normAr(s: String?): String {
    var t = Normalizer.normalize(s ?: "", Normalizer.Form.NFKC)
    t = AR_DIAC.replace(t, "")
    t = t.replace(Regex("[أإآٱ]"), "ا").replace('ى', 'ي').replace('ة', 'ه')
    return t.replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
}

fun urlSection(u: String): String {
    val segs = urlPath(u).split("/").filter { it.isNotEmpty() }.map { unq(it) }
    if (segs.size < 2) return "عام"
    for (s in segs.dropLast(1)) {
        if (Regex("\\d+|[a-z]{2}(-[a-z]{2})?|index\\.\\w+|category|categories|section|cat", RegexOption.IGNORE_CASE).matches(s)) continue
        return safeName(s, 50)
    }
    return "عام"
}

// ---------- رقم الحلقة من العنوان
private val AR_DIG = mapOf('٠' to '0', '١' to '1', '٢' to '2', '٣' to '3', '٤' to '4', '٥' to '5', '٦' to '6', '٧' to '7', '٨' to '8', '٩' to '9')
private val UNITS = mapOf("اول" to 1, "اولي" to 1, "حادي" to 1, "حاديه" to 1, "واحد" to 1, "ثاني" to 2, "ثانيه" to 2, "ثالث" to 3,
    "ثالثه" to 3, "رابع" to 4, "رابعه" to 4, "خامس" to 5, "خامسه" to 5, "سادس" to 6, "سادسه" to 6, "سابع" to 7, "سابعه" to 7,
    "ثامن" to 8, "ثامنه" to 8, "تاسع" to 9, "تاسعه" to 9, "عاشر" to 10, "عاشره" to 10)
private val TENS = mapOf("عشرون" to 20, "عشرين" to 20, "ثلاثون" to 30, "ثلاثين" to 30, "اربعون" to 40, "اربعين" to 40,
    "خمسون" to 50, "خمسين" to 50, "ستون" to 60, "ستين" to 60, "سبعون" to 70, "سبعين" to 70, "ثمانون" to 80, "ثمانين" to 80,
    "تسعون" to 90, "تسعين" to 90)
private const val KW = "(?:الحلقه|حلقه|الجزء|جزء|الدرس|درس|المحاضره|محاضره|الفصل|فصل|المجلس|مجلس|العدد|عدد|رقم|الحصه|الباب|part|episode|ep\\.?|lesson|chapter|no\\.?|#)"

fun titleNumber(title: String?): Int? {
    if (title.isNullOrBlank()) return null
    val t0 = normAr(title).map { AR_DIG[it] ?: it }.joinToString("")
    val t = t0.replace(Regex("[^\\p{L}\\p{N}\\s#.]"), " ")
    val U = UNITS.keys.sortedByDescending { it.length }.joinToString("|")
    val T = TENS.keys.sortedByDescending { it.length }.joinToString("|")
    fun words(seg: String): Int? {
        Regex("(?:^|\\s)(?:ال)?($U)\\s+و\\s*(?:ال)?($T)(?=\\s|$)").find(seg)?.let { return UNITS[it.groupValues[1]]!! + TENS[it.groupValues[2]]!! }
        Regex("(?:^|\\s)(?:ال)?($U)\\s+(?:عشر|عشره)(?=\\s|$)").find(seg)?.let { return UNITS[it.groupValues[1]]!! + 10 }
        Regex("(?:^|\\s)(?:ال)?($T)(?=\\s|$)").find(seg)?.let { return TENS[it.groupValues[1]]!! }
        Regex("(?:^|\\s)(?:ال)?($U)(?=\\s|$)").find(seg)?.let { return UNITS[it.groupValues[1]]!! }
        return null
    }
    for (m in Regex(KW, RegexOption.IGNORE_CASE).findAll(t)) {
        val seg = t.substring(m.range.last + 1, minOf(t.length, m.range.last + 61)).trim()
        Regex("^(\\d{1,4})\\b").find(seg)?.let { return it.groupValues[1].toInt() }
        val n = words(" " + seg.take(45))
        if (n != null) return if (Regex("بعد\\s+(?:ال)?(?:مائه|مئه)").containsMatchIn(seg)) n + 100 else n
    }
    (Regex("[(\\[]\\s*(\\d{1,4})\\s*[)\\]]").find(t0) ?: Regex("^\\s*(\\d{1,3})\\s*[-–.:]").find(t0))?.let { return it.groupValues[1].toInt() }
    return null
}

// ---------- التسمية الذكية للوثائق
private val GENERIC_TEXT = Regex("^\\s*(تحميل|تنزيل|حمل|حمّل|اضغط هنا|انقر هنا|هنا|اقرأ|اقرا|اقرأ المزيد|المزيد|عرض|استعراض|اطلع|" +
        "الملف|ملف|مرفق|المرفق|download|view|open|click here|here|more|read more|pdf|doc|docx|word|file|attachment|link|رابط|" +
        "تصفح|معاينة|preview|التفاصيل|details)\\s*([:\\-–(]|\\b|$)", RegexOption.IGNORE_CASE)
private val GENERIC_NAME = Regex("^(document|documents|file|files|download|downloads|untitled|attachment|attachments|getfile|" +
        "get_file|view|viewer|pdf|doc|docx|index|content|blob|unknown|item|media|default|export|print|report|fichier|datei|" +
        "[0-9a-f]{8}-[0-9a-f-]{20,}|[0-9a-f]{16,}|[\\d_\\-\\s.]+|.{1,3})[\\s_\\-]*\\d*(\\s*\\(\\d+\\))?$", RegexOption.IGNORE_CASE)

fun isGenericName(stem: String?): Boolean {
    val st = (stem ?: "").trim().replace(Regex("\\s*\\(\\d+\\)$"), "")
    if (GENERIC_NAME.matches(st)) return true
    return Regex("[A-Za-z\\u0600-\\u06FF]").findAll(st).count() < 4
}

fun cleanHint(t0: String?): String {
    var t = (t0 ?: "").replace(Regex("\\s+"), " ").trim(' ', '-', '–', '|', ':', '•', '·')
    t = t.replace(Regex("\\(?\\s*\\d+(\\.\\d+)?\\s*(kb|mb|كيلوبايت|ميجابايت|ك\\.ب|م\\.ب)\\s*\\)?", RegexOption.IGNORE_CASE), "").trim(' ', '-', '–', '|', ':', '(', ')')
    t = t.replace(Regex("^(تحميل|تنزيل|download)\\s*[:\\-–]?\\s*", RegexOption.IGNORE_CASE), "")
    t = t.replace(Regex("\\s*\\.(pdf|docx?|xlsx?|pptx?)$", RegexOption.IGNORE_CASE), "")
    if (t.length < 4 || GENERIC_TEXT.matches(t) || (GENERIC_TEXT.containsMatchIn(t) && GENERIC_TEXT.find(t)!!.range.first == 0 && t.length < 18)) return ""
    return t.take(150)
}

fun esc(s: Any?): String = (s?.toString() ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
