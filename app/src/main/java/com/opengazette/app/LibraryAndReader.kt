package com.opengazette.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import kotlin.math.roundToInt

data class SavedDoc(
    val doc: DocItem,
    val localPath: String,
    val savedAt: Long
) {
    val key: String get() = "${doc.sourceId}_${doc.id}"
    val exists: Boolean get() = File(localPath).let { it.exists() && it.length() > 0L }
}

class LibraryStore(context: Context) {
    private val prefs = context.getSharedPreferences("open_gazette_library", Context.MODE_PRIVATE)

    fun list(): List<SavedDoc> {
        val raw = prefs.getString("saved_docs", "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        return buildList {
            for (i in 0 until arr.length()) {
                val parsed = runCatching {
                    val obj = arr.getJSONObject(i)
                    val format = runCatching { DocFormat.valueOf(obj.optString("format", "PDF")) }
                        .getOrDefault(DocFormat.PDF)
                    SavedDoc(
                        doc = DocItem(
                            id = obj.getString("id"),
                            sourceId = obj.getString("sourceId"),
                            sourceName = obj.getString("sourceName"),
                            title = obj.getString("title"),
                            subtitle = obj.optString("subtitle"),
                            detailUrl = obj.getString("detailUrl"),
                            format = format
                        ),
                        localPath = obj.getString("localPath"),
                        savedAt = obj.optLong("savedAt", 0L)
                    )
                }.getOrNull()
                if (parsed != null) add(parsed)
            }
        }.sortedByDescending { it.savedAt }
    }

    fun save(doc: DocItem, localPath: String): SavedDoc {
        val item = SavedDoc(doc, localPath, System.currentTimeMillis())
        val updated = list().filterNot { it.key == item.key } + item
        persist(updated)
        return item
    }

    fun remove(target: SavedDoc): List<SavedDoc> {
        runCatching { File(target.localPath).delete() }
        val updated = list().filterNot { it.key == target.key }
        persist(updated)
        return updated
    }

    private fun persist(items: List<SavedDoc>) {
        val arr = JSONArray()
        items.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.doc.id)
                    put("sourceId", s.doc.sourceId)
                    put("sourceName", s.doc.sourceName)
                    put("title", s.doc.title)
                    put("subtitle", s.doc.subtitle)
                    put("detailUrl", s.doc.detailUrl)
                    put("format", s.doc.format.name)
                    put("localPath", s.localPath)
                    put("savedAt", s.savedAt)
                }
            )
        }
        prefs.edit().putString("saved_docs", arr.toString()).apply()
    }
}

private sealed class AssetTarget {
    data class Download(val url: String, val ext: String, val isPdf: Boolean) : AssetTarget()
    data class Text(val content: String) : AssetTarget()
}

private fun readLimitedUtf8(file: File, maxBytes: Int): Pair<String, Boolean> {
    val len = file.length()
    val bytesToRead = minOf(len, maxBytes.toLong()).toInt().coerceAtLeast(0)
    val buf = ByteArray(bytesToRead)
    val read = file.inputStream().use { input ->
        var offset = 0
        while (offset < bytesToRead) {
            val n = input.read(buf, offset, bytesToRead - offset)
            if (n <= 0) break
            offset += n
        }
        offset
    }
    return String(buf, 0, read, Charsets.UTF_8) to (len > maxBytes.toLong())
}

private fun externalWebUrl(doc: DocItem): String? = when {
    doc.sourceId == "dli" || doc.detailUrl.startsWith("https://archive.org/metadata/") ->
        "https://archive.org/details/${doc.id}"
    doc.sourceId == "egazette" && doc.detailUrl.startsWith("http") ->
        doc.detailUrl
    doc.sourceId == "indiacode" ->
        "https://indiacode.gov.in/"
    doc.detailUrl.startsWith("http") ->
        doc.detailUrl
    else -> null
}

private fun extractFirstLabeledUrl(text: String, label: String): String? {
    return Regex("(?im)^${Regex.escape(label)}:\\s*(https?://\\S+)$")
        .find(text.take(4000))
        ?.groupValues
        ?.get(1)
        ?.trim()
}

private fun openExternalUrl(context: Context, url: String) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

object DocDownloader {
    private val readableExts = setOf("txt", "html", "htm", "xml", "csv")
    private val archiveIgnoredXml = setOf(
        "_meta.xml", "_files.xml", "_marc.xml", "_scandata.xml", "_djvu.xml", "_abbyy.xml"
    )
    private val externalBinaryExts = setOf(
        "doc", "docx", "rtf", "odt", "xls", "xlsx", "ppt", "pptx", "epub", "djvu", "zip"
    )
    private val indiaCodeHttpRegex =
        Regex("^http://(www\\.)?indiacode\\.gov\\.in", RegexOption.IGNORE_CASE)

    suspend fun fetchAndSave(
        context: Context,
        library: LibraryStore,
        doc: DocItem
    ): SavedDoc = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "offline_docs").apply { mkdirs() }
        val safeId = doc.id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val pdfTarget = File(dir, "${doc.sourceId}_$safeId.pdf")
        val txtTarget = File(dir, "${doc.sourceId}_$safeId.txt")

        if (doc.format == DocFormat.PDF && pdfTarget.exists() && pdfTarget.length() > 0L) {
            return@withContext library.save(doc, pdfTarget.absolutePath)
        }
        if (txtTarget.exists() && txtTarget.length() > 0L) {
            return@withContext library.save(doc.copy(format = DocFormat.TEXT), txtTarget.absolutePath)
        }

        val temp = File(dir, "${doc.sourceId}_$safeId.tmp")
        try {
            val resolved = when {
                doc.sourceId == "indiacode" && doc.format == DocFormat.TEXT -> {
                    val item = HttpProvider.getJson(doc.detailUrl)
                    AssetTarget.Text(buildIndiaCodeText(doc, item))
                }
                doc.sourceId == "indiacode" -> resolveIndiaCodeAsset(doc)
                doc.sourceId == "dli" -> resolveArchiveAsset(doc)
                doc.sourceId == "egazette" -> {
                    if (doc.detailUrl.startsWith("https://archive.org/metadata/")) {
                        resolveArchiveAsset(doc)
                    } else {
                        AssetTarget.Download(doc.detailUrl, "pdf", isPdf = true)
                    }
                }
                else -> error("Downloader not ready for ${doc.sourceName}")
            }

            when (resolved) {
                is AssetTarget.Text -> {
                    temp.writeText(resolved.content, Charsets.UTF_8)
                    moveIntoPlace(temp, txtTarget)
                    library.save(doc.copy(format = DocFormat.TEXT), txtTarget.absolutePath)
                }
                is AssetTarget.Download -> {
                    val referer = when {
                        doc.sourceId == "dli" || doc.detailUrl.startsWith("https://archive.org/metadata/") ->
                            "https://archive.org/details/${doc.id}"
                        doc.sourceId == "egazette" ->
                            "https://egazette.gov.in/"
                        else -> doc.detailUrl
                    }
                    val contentType = downloadToFile(resolved.url, referer, temp)
                    if (resolved.isPdf) {
                        if (containsPdfHeader(temp)) {
                            moveIntoPlace(temp, pdfTarget)
                            library.save(doc.copy(format = DocFormat.PDF), pdfTarget.absolutePath)
                        } else if (doc.sourceId == "indiacode") {
                            temp.delete()
                            val item = HttpProvider.getJson(doc.detailUrl)
                            val fallbackText = buildIndiaCodeText(doc, item, externalUrl = resolved.url)
                            temp.writeText(fallbackText, Charsets.UTF_8)
                            moveIntoPlace(temp, txtTarget)
                            library.save(doc.copy(format = DocFormat.TEXT), txtTarget.absolutePath)
                        } else {
                            val typeNote = contentType.ifBlank { "unknown" }
                            error("Source returned a non-PDF response ($typeNote)")
                        }
                    } else {
                        val (rawText, truncated) = readLimitedUtf8(temp, 2 * 1024 * 1024)
                        val isMarkup = resolved.ext in setOf("html", "htm", "xml") ||
                            contentType.contains("html", ignoreCase = true) ||
                            contentType.contains("xml", ignoreCase = true)
                        val clean = if (isMarkup) {
                            htmlToReadableText(rawText)
                        } else {
                            rawText.replace("\r\n", "\n").trim()
                        }
                        val finalText = if (truncated) {
                            "$clean\n\n[Truncated at 2 MB. Tap Web in the top bar for the full file.]"
                        } else {
                            clean
                        }
                        temp.writeText(finalText.ifBlank { "Empty text file." }, Charsets.UTF_8)
                        moveIntoPlace(temp, txtTarget)
                        library.save(doc.copy(format = DocFormat.TEXT), txtTarget.absolutePath)
                    }
                }
            }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private fun downloadToFile(url: String, referer: String, dest: File): String {
        val req = HttpProvider.buildRequest(url, referer = referer)
        HttpProvider.client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("Download failed (HTTP ${res.code} from ${req.url.host})")
            val body = res.body ?: error("Empty response")
            body.byteStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            return res.header("Content-Type").orEmpty()
        }
    }

    private fun moveIntoPlace(temp: File, target: File) {
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    private fun containsPdfHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 5L) return false
        val len = minOf(file.length(), 1024L).toInt()
        val buf = ByteArray(len)
        val count = file.inputStream().use { it.read(buf) }
        if (count < 5) return false
        return String(buf, 0, count, Charsets.ISO_8859_1).contains("%PDF-")
    }

    private fun resolveArchiveAsset(doc: DocItem): AssetTarget {
        val meta = HttpProvider.getJson(doc.detailUrl)
        val files = meta.optJSONArray("files") ?: return buildArchiveFallback(doc, meta, null)

        data class PdfCandidate(val name: String, val score: Int, val size: Long)
        val pdfCandidates = mutableListOf<PdfCandidate>()
        var djvuTxt: String? = null
        var plainTxt: String? = null
        var htmlFile: String? = null
        var xmlFile: String? = null
        var binaryFile: String? = null

        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val name = f.optString("name")
            if (name.isBlank()) continue
            val lower = name.lowercase()
            val format = f.optString("format")
            val source = f.optString("source")
            val size = f.optString("size").toLongOrNull() ?: 0L

            when {
                lower.endsWith(".pdf") -> {
                    var score = 0
                    if (!lower.contains("_encrypted")) score += 100
                    if (source.equals("original", ignoreCase = true)) score += 20
                    if (format.contains("text pdf", ignoreCase = true)) score += 10
                    if (!lower.endsWith("_meta.pdf")) score += 10
                    pdfCandidates += PdfCandidate(name, score, size)
                }
                lower.endsWith("_djvu.txt") && djvuTxt == null -> djvuTxt = name
                lower.endsWith(".txt") && !lower.endsWith("_meta.txt") && plainTxt == null -> plainTxt = name
                (lower.endsWith(".html") || lower.endsWith(".htm")) && !lower.endsWith("_meta.html") && htmlFile == null ->
                    htmlFile = name
                lower.endsWith(".xml") && archiveIgnoredXml.none { lower.endsWith(it) } && xmlFile == null ->
                    xmlFile = name
                lower.substringAfterLast(".", "") in externalBinaryExts && binaryFile == null ->
                    binaryFile = name
            }
        }

        val bestPdf = pdfCandidates.maxWithOrNull(compareBy<PdfCandidate> { it.score }.thenBy { it.size })
        if (bestPdf != null) {
            return AssetTarget.Download(
                url = "https://archive.org/download/${doc.id}/${Uri.encode(bestPdf.name, "/")}",
                ext = "pdf",
                isPdf = true
            )
        }

        val textPick = djvuTxt ?: plainTxt ?: htmlFile ?: xmlFile
        if (textPick != null) {
            val ext = textPick.substringAfterLast(".", "txt").lowercase()
            return AssetTarget.Download(
                url = "https://archive.org/download/${doc.id}/${Uri.encode(textPick, "/")}",
                ext = ext,
                isPdf = false
            )
        }

        return buildArchiveFallback(doc, meta, binaryFile)
    }

    private fun buildArchiveFallback(doc: DocItem, meta: JSONObject, binaryFile: String?): AssetTarget.Text {
        val m = meta.optJSONObject("metadata")
        val title = optFirst(m, "title").ifBlank { doc.title }
        val creator = optFirst(m, "creator")
        val date = optFirst(m, "date").take(10)
        val rawDesc = when (val v = m?.opt("description")) {
            is JSONArray -> List(v.length()) { j -> v.optString(j) }.joinToString("\n")
            is String -> v
            else -> ""
        }
        val detailsUrl = "https://archive.org/details/${doc.id}"
        val downloadUrl = binaryFile?.let {
            "https://archive.org/download/${doc.id}/${Uri.encode(it, "/")}"
        }
        val text = buildString {
            appendLine(title)
            val metaLine = listOf(creator, date).filter { it.isNotBlank() }.joinToString(" • ")
            if (metaLine.isNotBlank()) appendLine(metaLine)
            appendLine("Source: $detailsUrl")
            if (!downloadUrl.isNullOrBlank()) appendLine("Download: $downloadUrl")
            appendLine()
            if (binaryFile != null) {
                val ext = binaryFile.substringAfterLast(".", "").uppercase()
                appendLine("No PDF or plain-text copy is available. Found $ext file: $binaryFile.")
                appendLine("Tap Web in the top bar to open or download it in your browser.")
            } else {
                appendLine("No PDF or text file is listed for this Archive.org item.")
                appendLine("Tap Web in the top bar to inspect the item page.")
            }
            if (rawDesc.isNotBlank()) {
                appendLine()
                appendLine(htmlToReadableText(rawDesc))
            }
        }
        return AssetTarget.Text(text.trim())
    }

    private fun optFirst(obj: JSONObject?, key: String): String {
        if (obj == null) return ""
        return when (val v = obj.opt(key)) {
            is JSONArray -> v.optString(0)
            is String -> v
            else -> ""
        }
    }

    private fun resolveIndiaCodeAsset(doc: DocItem): AssetTarget {
        val bundlesUrl = normalizeIndiaCodeUrl(doc.detailUrl).substringBefore("?").trimEnd('/') + "/bundles"
        val bundles = runCatching {
            HttpProvider.getJson(bundlesUrl)
                .optJSONObject("_embedded")
                ?.optJSONArray("bundles")
        }.getOrNull()

        var textFallback: AssetTarget.Download? = null
        var externalUrl: String? = null

        if (bundles != null) {
            val candidates = buildList {
                for (i in 0 until bundles.length()) {
                    val b = bundles.optJSONObject(i) ?: continue
                    val name = b.optString("name")
                    if (!name.equals("THUMBNAIL", ignoreCase = true) &&
                        !name.equals("LICENSE", ignoreCase = true)
                    ) {
                        add(b)
                    }
                }
            }.sortedBy {
                when {
                    it.optString("name").equals("ORIGINAL", ignoreCase = true) -> 0
                    it.optString("name").equals("TEXT", ignoreCase = true) -> 2
                    else -> 1
                }
            }

            for (bundle in candidates) {
                val bitstreamsUrl = bundle.optJSONObject("_links")
                    ?.optJSONObject("bitstreams")
                    ?.optString("href")
                    .orEmpty()
                    .let(::normalizeIndiaCodeUrl)
                    .ifBlank {
                        "https://indiacode.gov.in/server/api/core/bundles/${bundle.optString("uuid")}/bitstreams"
                    }

                val bitstreams = runCatching {
                    HttpProvider.getJson(bitstreamsUrl)
                        .optJSONObject("_embedded")
                        ?.optJSONArray("bitstreams")
                }.getOrNull() ?: continue

                for (j in 0 until bitstreams.length()) {
                    val bs = bitstreams.optJSONObject(j) ?: continue
                    val bsName = bs.optString("name")
                    val ext = bsName.substringAfterLast(".", "").lowercase()
                    val contentUrl = bs.optJSONObject("_links")
                        ?.optJSONObject("content")
                        ?.optString("href")
                        .orEmpty()
                        .let(::normalizeIndiaCodeUrl)
                        .ifBlank {
                            "https://indiacode.gov.in/server/api/core/bitstreams/${bs.optString("uuid")}/content"
                        }

                    if (ext == "pdf") {
                        return AssetTarget.Download(contentUrl, "pdf", isPdf = true)
                    }
                    if (textFallback == null && ext in readableExts) {
                        textFallback = AssetTarget.Download(contentUrl, ext, isPdf = false)
                    }
                    if (externalUrl == null &&
                        bundle.optString("name").equals("ORIGINAL", ignoreCase = true) &&
                        ext in externalBinaryExts
                    ) {
                        externalUrl = contentUrl
                    }
                }
            }
        }

        if (textFallback != null) return textFallback

        val item = HttpProvider.getJson(normalizeIndiaCodeUrl(doc.detailUrl))
        return AssetTarget.Text(buildIndiaCodeText(doc, item, externalUrl))
    }

    private fun buildIndiaCodeText(
        doc: DocItem,
        item: JSONObject,
        externalUrl: String? = null
    ): String {
        val metadata = item.optJSONObject("metadata")
        fun first(key: String): String? = metadata
            ?.optJSONArray(key)
            ?.optJSONObject(0)
            ?.optString("value")
            ?.takeIf { it.isNotBlank() && it != "null" }

        fun allValues(key: String): List<String> = buildList {
            val arr = metadata?.optJSONArray(key) ?: return@buildList
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i)?.optString("value")
                if (!v.isNullOrBlank() && v != "null") add(v)
            }
        }

        val actName = first("dc.identifier.act_name")
        val sectionNo = first("dc.identifier.section_number")
        val title = item.optString("name")
            .ifBlank { first("dc.title").orEmpty() }
            .ifBlank { doc.title }
        val state = first("dc.identifier.state_name")
        val ministry = first("dc.contributor.author") ?: first("dc.identifier.ministry")
        val year = first("dc.date.act_year") ?: first("dc.date.issued")?.take(4)
        val rawNote = first("dc.identifier.section_page_note")
        val descriptions = (allValues("dc.description.abstract") + allValues("dc.description")).distinct()
        val handle = item.optString("handle").takeIf { it.isNotBlank() && it != "null" }
        val webUrl = handle?.let { "https://indiacode.gov.in/handle/$it" }
            ?: first("dc.identifier.uri")
                ?.takeIf { it.contains("indiacode.gov.in", ignoreCase = true) }
                ?.let(::normalizeIndiaCodeUrl)
            ?: "https://indiacode.gov.in/"

        val header = buildString {
            if (!actName.isNullOrBlank()) appendLine(actName)
            if (!sectionNo.isNullOrBlank()) append("Section $sectionNo — ")
            appendLine(title)
            val meta = listOfNotNull(ministry, state, year).distinct().joinToString(" • ")
            if (meta.isNotBlank()) appendLine(meta)
            appendLine("Source: $webUrl")
            if (!externalUrl.isNullOrBlank()) appendLine("Download: $externalUrl")
            appendLine()
        }

        val body = when {
            !rawNote.isNullOrBlank() -> htmlToReadableText(rawNote)
            descriptions.isNotEmpty() -> {
                "No PDF is attached to this record. Available summary:\n\n" +
                    descriptions.joinToString("\n\n") { htmlToReadableText(it) }
            }
            !externalUrl.isNullOrBlank() -> {
                "No PDF or plain-text copy is attached to this record. Tap Web in the top bar to download the file in your browser."
            }
            else -> {
                "No PDF or text copy is attached to this India Code record yet. Tap Web in the top bar to view the record on indiacode.gov.in."
            }
        }
        return header + body
    }

    private fun normalizeIndiaCodeUrl(raw: String): String {
        return raw.replaceFirst(indiaCodeHttpRegex, "https://indiacode.gov.in")
    }

    private fun htmlToReadableText(rawHtml: String): String {
        val token = "__OG_NL__"
        val normalized = rawHtml
            .replace(Regex("(?i)<br\\s*/?>"), " $token ")
            .replace(Regex("(?i)<hr[^>]*>"), " $token$token ")
            .replace(Regex("(?i)</?(p|div|li|tr|h[1-6]|table)[^>]*>"), " $token ")
        val parsed = Jsoup.parse(normalized)
        parsed.select("script, style, nav, footer").remove()
        return parsed.text()
            .replace(token, "\n")
            .replace(Regex("[ \\t]*\\n[ \\t]*"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }
}

@Composable
fun LibraryTab(
    items: List<SavedDoc>,
    onOpen: (SavedDoc) -> Unit,
    onDelete: (SavedDoc) -> Unit
) {
    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                "No saved documents yet. Open a result from Search or Browse to cache it offline.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(items, key = { it.key }) { saved ->
            val available = remember(saved.localPath, saved.savedAt) { saved.exists }
            val extLabel = remember(saved.localPath, saved.doc.format) {
                File(saved.localPath).extension.uppercase().ifBlank { saved.doc.format.name }
            }
            ElevatedCard(
                onClick = { if (available) onOpen(saved) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(saved.doc.title, style = MaterialTheme.typography.titleSmall)
                        if (saved.doc.subtitle.isNotBlank()) {
                            Text(
                                saved.doc.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            if (available) "${saved.doc.sourceName} • $extLabel • Offline" else "File cleared — re-download from Search",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (available) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                    }
                    IconButton(onClick = { onDelete(saved) }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Remove")
                    }
                }
            }
        }
    }
}

private class PdfHandle(file: File) {
    private val lock = Any()
    private var closed = false
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(pfd)
    private val ratios = mutableMapOf<Int, Float>()
    val defaultRatio: Float

    private val maxCacheKb = (Runtime.getRuntime().maxMemory() / 1024L / 8L)
        .toInt()
        .coerceIn(16 * 1024, 64 * 1024)

    private val cache = object : LruCache<Int, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: Int, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    init {
        defaultRatio = if (renderer.pageCount > 0) {
            val first = renderer.openPage(0)
            try {
                (first.width.toFloat() / first.height.toFloat()).coerceIn(0.3f, 3f)
            } finally {
                first.close()
            }
        } else {
            0.707f
        }
    }

    val pageCount: Int
        get() = synchronized(lock) { if (closed) 0 else renderer.pageCount }

    fun aspectRatio(index: Int): Float {
        return synchronized(lock) { ratios[index] ?: defaultRatio }
    }

    fun renderPage(index: Int): Bitmap? {
        return synchronized(lock) {
            if (closed || index !in 0 until renderer.pageCount) {
                null
            } else {
                cache.get(index) ?: run {
                    val page = renderer.openPage(index)
                    try {
                        ratios[index] = (page.width.toFloat() / page.height.toFloat())
                            .coerceIn(0.3f, 3f)
                        val scale = (1400f / page.width).coerceIn(1f, 3f)
                        val w = (page.width * scale).toInt()
                        val h = (page.height * scale).toInt()
                        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                            bmp.eraseColor(AndroidColor.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            cache.put(index, bmp)
                        }
                    } finally {
                        page.close()
                    }
                }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                cache.evictAll()
                runCatching { renderer.close() }
                runCatching { pfd.close() }
            }
        }
    }
}

private fun pdfColorFilter(mode: PdfMode): ColorFilter? = when (mode) {
    PdfMode.NORMAL -> null
    PdfMode.WARM -> ColorFilter.colorMatrix(
        ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, 0f,
                0f, 0.94f, 0f, 0f, 0f,
                0f, 0f, 0.80f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )
    PdfMode.SEPIA -> ColorFilter.colorMatrix(
        ColorMatrix(
            floatArrayOf(
                0.92f, 0f, 0f, 0f, 12f,
                0f, 0.80f, 0f, 0f, 6f,
                0f, 0f, 0.60f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )
    PdfMode.DARK -> ColorFilter.colorMatrix(
        ColorMatrix(
            floatArrayOf(
                -0.82f, 0f, 0f, 0f, 232f,
                0f, -0.80f, 0f, 0f, 224f,
                0f, 0f, -0.78f, 0f, 214f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )
}

private fun pdfBackdrop(mode: PdfMode): Color = when (mode) {
    PdfMode.NORMAL -> Color(0xFF1E1E1E)
    PdfMode.WARM -> Color(0xFFEDE0C8)
    PdfMode.SEPIA -> Color(0xFFE7D3B1)
    PdfMode.DARK -> Color(0xFF17140F)
}

@Composable
private fun PdfScrollPage(
    handle: PdfHandle,
    index: Int,
    mode: PdfMode
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, handle, index) {
        value = withContext(Dispatchers.IO) { handle.renderPage(index) }
    }
    val ratio = bitmap?.let {
        (it.width.toFloat() / it.height.toFloat()).coerceIn(0.3f, 3f)
    } ?: handle.aspectRatio(index)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(ratio)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        val bmp = bitmap
        if (bmp == null) {
            CircularProgressIndicator(strokeWidth = 2.dp)
        } else {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Page ${index + 1}",
                contentScale = ContentScale.Fit,
                colorFilter = pdfColorFilter(mode),
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfReaderScreen(
    saved: SavedDoc,
    mode: PdfMode,
    onModeChange: (PdfMode) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("open_gazette_prefs", Context.MODE_PRIVATE) }
    val file = remember(saved.localPath) { File(saved.localPath) }
    val handleResult = remember(file) { runCatching { PdfHandle(file) } }
    val handle = handleResult.getOrNull()
    val totalPages = handle?.pageCount ?: 0
    val scope = rememberCoroutineScope()
    val webUrl = remember(saved.doc) { externalWebUrl(saved.doc) }

    var scrollMode by remember { mutableStateOf(prefs.getBoolean("pdf_scroll_mode", true)) }
    var pageIndex by remember(file) { mutableIntStateOf(0) }
    var isSliding by remember { mutableStateOf(false) }
    var scrollZoom by remember(file) { mutableFloatStateOf(1f) }
    var pageZoom by remember(pageIndex) { mutableFloatStateOf(1f) }
    var pagePan by remember(pageIndex) { mutableStateOf(Offset.Zero) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = pageIndex)

    val setScrollMode: (Boolean) -> Unit = { next ->
        scrollMode = next
        prefs.edit().putBoolean("pdf_scroll_mode", next).apply()
    }

    LaunchedEffect(listState, scrollMode, totalPages) {
        if (scrollMode && totalPages > 0) {
            listState.scrollToItem(pageIndex.coerceIn(0, totalPages - 1))
            snapshotFlow { listState.firstVisibleItemIndex }
                .collect { first ->
                    if (!isSliding && first in 0 until totalPages) {
                        pageIndex = first
                    }
                }
        }
    }

    DisposableEffect(handle) {
        onDispose { handle?.close() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(saved.doc.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = scrollMode,
                            onClick = { setScrollMode(true) },
                            label = { Text("Scroll") }
                        )
                        FilterChip(
                            selected = !scrollMode,
                            onClick = { setScrollMode(false) },
                            label = { Text("Page") }
                        )
                        Spacer(Modifier.width(4.dp))
                        PdfMode.entries.forEach { option ->
                            FilterChip(
                                selected = mode == option,
                                onClick = { onModeChange(option) },
                                label = { Text(option.label) }
                            )
                        }
                    }
                    if (totalPages > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                enabled = pageIndex > 0,
                                onClick = {
                                    val target = (pageIndex - 1).coerceAtLeast(0)
                                    pageIndex = target
                                    if (scrollMode) {
                                        scope.launch { listState.animateScrollToItem(target) }
                                    }
                                }
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Previous")
                            }
                            if (totalPages > 1) {
                                Slider(
                                    value = pageIndex.coerceIn(0, totalPages - 1).toFloat(),
                                    onValueChange = {
                                        isSliding = true
                                        pageIndex = it.roundToInt().coerceIn(0, totalPages - 1)
                                    },
                                    onValueChangeFinished = {
                                        if (scrollMode) {
                                            scope.launch {
                                                listState.scrollToItem(pageIndex.coerceIn(0, totalPages - 1))
                                                isSliding = false
                                            }
                                        } else {
                                            isSliding = false
                                        }
                                    },
                                    valueRange = 0f..(totalPages - 1).toFloat(),
                                    modifier = Modifier.weight(1f)
                                )
                            } else {
                                Spacer(Modifier.weight(1f))
                            }
                            Text(
                                "${pageIndex + 1}/$totalPages",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )
                            IconButton(
                                enabled = pageIndex < totalPages - 1,
                                onClick = {
                                    val target = (pageIndex + 1).coerceAtMost(totalPages - 1)
                                    pageIndex = target
                                    if (scrollMode) {
                                        scope.launch { listState.animateScrollToItem(target) }
                                    }
                                }
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Next")
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        if (handle == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(pdfBackdrop(mode)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "Could not open PDF: ${handleResult.exceptionOrNull()?.message ?: "unknown error"}",
                        color = MaterialTheme.colorScheme.error
                    )
                    if (webUrl != null) {
                        OutlinedButton(onClick = { openExternalUrl(context, webUrl) }) {
                            Text("Open in Browser")
                        }
                    }
                }
            }
        } else if (scrollMode) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(pdfBackdrop(mode))
                    .clipToBounds()
            ) {
                val viewportWidth = maxWidth
                val hScroll = rememberScrollState()
                LaunchedEffect(scrollZoom) {
                    if (scrollZoom <= 1.01f) hScroll.scrollTo(0)
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                do {
                                    val event = awaitPointerEvent()
                                    if (event.changes.count { it.pressed } >= 2) {
                                        val zoomChange = event.calculateZoom()
                                        if (zoomChange != 1f) {
                                            scrollZoom = (scrollZoom * zoomChange).coerceIn(1f, 3.5f)
                                            event.changes.forEach { it.consume() }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        }
                        .horizontalScroll(hScroll, enabled = scrollZoom > 1.01f)
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(viewportWidth * scrollZoom),
                        contentPadding = PaddingValues(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(count = totalPages, key = { it }) { index ->
                            PdfScrollPage(handle = handle, index = index, mode = mode)
                        }
                    }
                }
            }
        } else {
            val bitmap by produceState<Bitmap?>(initialValue = null, handle, pageIndex) {
                value = withContext(Dispatchers.IO) { handle.renderPage(pageIndex) }
            }
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(pdfBackdrop(mode))
                    .clipToBounds()
            ) {
                val maxW = constraints.maxWidth.toFloat()
                val maxH = constraints.maxHeight.toFloat()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(pageIndex, maxW, maxH) {
                            detectTransformGestures { _, gesturePan, gestureZoom, _ ->
                                val nextZoom = (pageZoom * gestureZoom).coerceIn(1f, 4f)
                                val maxX = maxW * (nextZoom - 1f) / 2f
                                val maxY = maxH * (nextZoom - 1f) / 2f
                                pageZoom = nextZoom
                                pagePan = if (nextZoom > 1f) {
                                    Offset(
                                        x = (pagePan.x + gesturePan.x).coerceIn(-maxX, maxX),
                                        y = (pagePan.y + gesturePan.y).coerceIn(-maxY, maxY)
                                    )
                                } else {
                                    Offset.Zero
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (bitmap == null) {
                        CircularProgressIndicator()
                    } else {
                        Image(
                            bitmap = bitmap!!.asImageBitmap(),
                            contentDescription = "Page ${pageIndex + 1}",
                            contentScale = ContentScale.Fit,
                            colorFilter = pdfColorFilter(mode),
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = pageZoom,
                                    scaleY = pageZoom,
                                    translationX = pagePan.x,
                                    translationY = pagePan.y
                                )
                        )
                    }
                }
            }
        }
    }
}

private fun chunkTextForLazy(text: String, maxChunkLen: Int = 2500): List<String> {
    if (text.isEmpty()) return emptyList()
    val result = mutableListOf<String>()
    for (para in text.split("\n\n")) {
        if (para.length <= maxChunkLen) {
            result += para
        } else {
            var start = 0
            while (start < para.length) {
                val tentativeEnd = (start + maxChunkLen).coerceAtMost(para.length)
                val end = if (tentativeEnd < para.length) {
                    val lastBreak = para.lastIndexOf('\n', tentativeEnd)
                        .takeIf { it > start + maxChunkLen / 2 }
                        ?: para.lastIndexOf(' ', tentativeEnd)
                            .takeIf { it > start + maxChunkLen / 2 }
                    lastBreak ?: tentativeEnd
                } else {
                    tentativeEnd
                }
                result += para.substring(start, end).trimEnd()
                start = end
                while (start < para.length && para[start].isWhitespace()) start++
            }
        }
    }
    return result
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextReaderScreen(
    saved: SavedDoc,
    mode: TextMode,
    onModeChange: (TextMode) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    var fontSize by remember { mutableFloatStateOf(16f) }
    val content by produceState(initialValue = "Loading...", saved.localPath) {
        value = withContext(Dispatchers.IO) {
            runCatching { readLimitedUtf8(File(saved.localPath), 500_000) }
                .map { (text, truncated) ->
                    if (truncated) {
                        "$text\n\n[Truncated to keep reading smooth. Tap Web in the top bar for the full file.]"
                    } else {
                        text
                    }
                }
                .getOrElse { "Could not read file: ${it.message}" }
        }
    }
    val webUrl = remember(content, saved.doc) {
        extractFirstLabeledUrl(content, "Source")
            ?: extractFirstLabeledUrl(content, "Download")
            ?: externalWebUrl(saved.doc)
    }
    val chunks = remember(content) {
        if (content.length > 80_000) chunkTextForLazy(content) else emptyList()
    }

    val bg = if (mode == TextMode.SEPIA) Color(0xFFF3E7CE) else Color(0xFF141312)
    val fg = if (mode == TextMode.SEPIA) Color(0xFF332619) else Color(0xFFE6E0D6)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(saved.doc.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (webUrl != null) {
                        TextButton(onClick = { openExternalUrl(context, webUrl) }) {
                            Text("Web")
                        }
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextMode.entries.forEach { option ->
                        FilterChip(
                            selected = mode == option,
                            onClick = { onModeChange(option) },
                            label = { Text(option.label) }
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { fontSize = (fontSize - 2f).coerceAtLeast(12f) }) { Text("A-") }
                    TextButton(onClick = { fontSize = (fontSize + 2f).coerceAtMost(28f) }) { Text("A+") }
                }
            }
        }
    ) { padding ->
        if (content.length <= 80_000) {
            SelectionContainer {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .background(bg)
                        .verticalScroll(rememberScrollState())
                        .padding(18.dp)
                ) {
                    Text(
                        content,
                        color = fg,
                        fontSize = fontSize.sp,
                        lineHeight = (fontSize * 1.55f).sp
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(bg),
                contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                itemsIndexed(chunks, key = { index, _ -> index }) { _, chunk ->
                    SelectionContainer {
                        Text(
                            chunk,
                            color = fg,
                            fontSize = fontSize.sp,
                            lineHeight = (fontSize * 1.55f).sp
                        )
                    }
                }
            }
        }
    }
}
