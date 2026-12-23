package com.opengazette.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File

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
        return List(arr.length()) { i ->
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

object DocDownloader {
    suspend fun fetchAndSave(
        context: Context,
        library: LibraryStore,
        doc: DocItem
    ): SavedDoc = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "offline_docs").apply { mkdirs() }
        val safeId = doc.id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val ext = if (doc.format == DocFormat.PDF) "pdf" else "txt"
        val target = File(dir, "${doc.sourceId}_$safeId.$ext")

        if (!target.exists() || target.length() == 0L) {
            val downloadUrl = when (doc.sourceId) {
                "dli" -> resolveDliPdf(doc)
                "indiacode" -> resolveIndiaCodePdf(doc)
                else -> error("Downloader not ready for ${doc.sourceName}")
            }
            val temp = File(dir, "${target.name}.tmp")
            val req = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "OpenGazette/0.1 (Android; OpenSource)")
                .build()
            try {
                HttpProvider.client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) error("Download failed (HTTP ${res.code})")
                    val body = res.body ?: error("Empty response")
                    body.byteStream().use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                if (doc.format == DocFormat.PDF) {
                    val header = ByteArray(4)
                    val count = temp.inputStream().use { it.read(header) }
                    if (count < 4 || String(header) != "%PDF") {
                        error("Source returned a webpage instead of a PDF")
                    }
                }
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
        }
        library.save(doc, target.absolutePath)
    }

    private fun resolveDliPdf(doc: DocItem): String {
        val meta = JSONObject(HttpProvider.getText(doc.detailUrl))
        val files = meta.optJSONArray("files") ?: error("No files listed for this item")
        for (i in 0 until files.length()) {
            val name = files.getJSONObject(i).optString("name")
            if (name.endsWith(".pdf", ignoreCase = true)) {
                return "https://archive.org/download/${doc.id}/${Uri.encode(name, "/")}"
            }
        }
        error("No PDF found in this Digital Library record")
    }

    private fun resolveIndiaCodePdf(doc: DocItem): String {
        val html = HttpProvider.getText(doc.detailUrl)
        val parsed = Jsoup.parse(html, "https://www.indiacode.nic.in")
        return parsed.select("a[href*=/bitstream/]")
            .firstOrNull { it.attr("href").contains(".pdf", ignoreCase = true) }
            ?.absUrl("href")
            ?: error("No PDF link found on this Act page")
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
                "No saved documents yet. Open a result from Search to cache it offline.",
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
            val available = saved.exists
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
                            if (available) "${saved.doc.sourceName} • Offline" else "File cleared — re-download from Search",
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

    val pageCount: Int
        get() = synchronized(lock) { if (closed) 0 else renderer.pageCount }

    fun renderPage(index: Int): Bitmap? {
        return synchronized(lock) {
            if (closed || index !in 0 until renderer.pageCount) {
                null
            } else {
                val page = renderer.openPage(index)
                try {
                    val scale = (1400f / page.width).coerceIn(1f, 3f)
                    val w = (page.width * scale).toInt()
                    val h = (page.height * scale).toInt()
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                        bmp.eraseColor(AndroidColor.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                } finally {
                    page.close()
                }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                runCatching { renderer.close() }
                runCatching { pfd.close() }
            }
        }
    }
}


    fun close() = synchronized(lock) {
        if (closed) return
        closed = true
        runCatching { renderer.close() }
        runCatching { pfd.close() }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfReaderScreen(
    saved: SavedDoc,
    mode: PdfMode,
    onModeChange: (PdfMode) -> Unit,
    onClose: () -> Unit
) {
    val file = remember(saved.localPath) { File(saved.localPath) }
    val handleResult = remember(file) { runCatching { PdfHandle(file) } }
    val handle = handleResult.getOrNull()
    val totalPages = handle?.pageCount ?: 0
    var pageIndex by remember(file) { mutableIntStateOf(0) }
    var zoom by remember(pageIndex) { mutableFloatStateOf(1f) }
    var pan by remember(pageIndex) { mutableStateOf(Offset.Zero) }

    DisposableEffect(handle) {
        onDispose { handle?.close() }
    }

    val bitmap by produceState<Bitmap?>(initialValue = null, handle, pageIndex) {
        value = withContext(Dispatchers.IO) { handle?.renderPage(pageIndex) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(saved.doc.title, maxLines = 1) },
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
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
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
                                onClick = { pageIndex-- }
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Previous")
                            }
                            if (totalPages > 1) {
                                Slider(
                                    value = pageIndex.toFloat(),
                                    onValueChange = { pageIndex = it.toInt() },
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
                                onClick = { pageIndex++ }
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Next")
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(pdfBackdrop(mode))
                .clipToBounds()
                .pointerInput(pageIndex) {
                    detectTransformGestures { _, gesturePan, gestureZoom, _ ->
                        val nextZoom = (zoom * gestureZoom).coerceIn(1f, 4f)
                        zoom = nextZoom
                        pan = if (nextZoom > 1f) pan + gesturePan else Offset.Zero
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            when {
                handle == null -> Text(
                    "Could not open PDF: ${handleResult.exceptionOrNull()?.message ?: "unknown error"}",
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.error
                )
                bitmap == null -> CircularProgressIndicator()
                else -> Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = "Page ${pageIndex + 1}",
                    contentScale = ContentScale.Fit,
                    colorFilter = pdfColorFilter(mode),
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = zoom,
                            scaleY = zoom,
                            translationX = pan.x,
                            translationY = pan.y
                        )
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextReaderScreen(
    saved: SavedDoc,
    mode: TextMode,
    onModeChange: (TextMode) -> Unit,
    onClose: () -> Unit
) {
    var fontSize by remember { mutableFloatStateOf(16f) }
    val content by produceState(initialValue = "Loading...", saved.localPath) {
        value = withContext(Dispatchers.IO) {
            runCatching { File(saved.localPath).readText() }
                .getOrElse { "Could not read file: ${it.message}" }
        }
    }

    val bg = if (mode == TextMode.SEPIA) Color(0xFFF3E7CE) else Color(0xFF141312)
    val fg = if (mode == TextMode.SEPIA) Color(0xFF332619) else Color(0xFFE6E0D6)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(saved.doc.title, maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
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
        SelectionContainer {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(bg)
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp)
            ) {
                Text(content, color = fg, fontSize = fontSize.sp, lineHeight = (fontSize * 1.55f).sp)
            }
        }
    }
}
