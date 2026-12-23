package com.opengazette.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class DocFormat { PDF, TEXT }

enum class BrowseSort(val label: String) {
    LATEST("Latest"),
    POPULAR("Popular")
}

data class DocItem(
    val id: String,
    val sourceId: String,
    val sourceName: String,
    val title: String,
    val subtitle: String,
    val detailUrl: String,
    val format: DocFormat = DocFormat.PDF
)

interface GovExtension {
    val id: String
    val name: String
    val domain: String
    val summary: String
    val live: Boolean get() = false
    suspend fun browse(
        page: Int = 1,
        sort: BrowseSort = BrowseSort.LATEST,
        apiKey: String = ""
    ): List<DocItem> = emptyList()
    suspend fun search(query: String, apiKey: String = ""): List<DocItem> = emptyList()
}

object HttpProvider {
    private val cookieStore = ConcurrentHashMap<String, List<Cookie>>()

    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val merged = cookieStore[url.host].orEmpty().associateBy { it.name }.toMutableMap()
            cookies.forEach { merged[it.name] = it }
            cookieStore[url.host] = merged.values.toList()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            return cookieStore[url.host].orEmpty().filter { it.expiresAt > now }
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    fun buildRequest(url: String, referer: String? = null): Request {
        return Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,application/pdf;q=0.9,*/*;q=0.8"
            )
            .header("Accept-Language", "en-IN,en;q=0.9")
            .apply {
                if (!referer.isNullOrBlank()) header("Referer", referer)
            }
            .build()
    }

    fun getText(url: String, referer: String? = null): String {
        val req = buildRequest(url, referer)
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("HTTP ${res.code} from ${req.url.host}")
            return res.body?.string().orEmpty()
        }
    }
}

private fun JSONObject.optFirstString(key: String): String {
    return when (val v = opt(key)) {
        is JSONArray -> v.optString(0)
        is String -> v
        else -> ""
    }
}

class DliExtension : GovExtension {
    override val id = "dli"
    override val name = "Digital Library of India"
    override val domain = "archive.org/details/digitallibraryindia"
    override val summary = "Indian public library scans, gazettes, and books"
    override val live = true

    override suspend fun browse(page: Int, sort: BrowseSort, apiKey: String): List<DocItem> {
        val sortExpr = if (sort == BrowseSort.POPULAR) "downloads desc" else "addeddate desc"
        return fetchDocs("collection:digitallibraryindia", sortExpr, page)
    }

    override suspend fun search(query: String, apiKey: String): List<DocItem> {
        return fetchDocs("collection:digitallibraryindia AND ($query)", "downloads desc", 1)
    }

    private suspend fun fetchDocs(q: String, sortExpr: String, page: Int): List<DocItem> =
        withContext(Dispatchers.IO) {
            val url = "https://archive.org/advancedsearch.php".toHttpUrl().newBuilder()
                .addQueryParameter("q", q)
                .addQueryParameter("sort[]", sortExpr)
                .addQueryParameter("fl[]", "identifier")
                .addQueryParameter("fl[]", "title")
                .addQueryParameter("fl[]", "creator")
                .addQueryParameter("fl[]", "date")
                .addQueryParameter("rows", "20")
                .addQueryParameter("page", page.coerceAtLeast(1).toString())
                .addQueryParameter("output", "json")
                .build()

            val docs = JSONObject(HttpProvider.getText(url.toString()))
                .getJSONObject("response")
                .getJSONArray("docs")

            List(docs.length()) { i ->
                val obj = docs.getJSONObject(i)
                val identifier = obj.optString("identifier")
                val creator = obj.optFirstString("creator")
                val title = obj.optFirstString("title").ifBlank { identifier }
                val date = obj.optString("date").take(10)
                DocItem(
                    id = identifier,
                    sourceId = id,
                    sourceName = name,
                    title = title,
                    subtitle = listOf(creator, date).filter { it.isNotBlank() }.joinToString(" • "),
                    detailUrl = "https://archive.org/metadata/$identifier",
                    format = DocFormat.PDF
                )
            }.distinctBy { it.id }
        }
}

class IndiaCodeExtension : GovExtension {
    override val id = "indiacode"
    override val name = "India Code"
    override val domain = "indiacode.nic.in"
    override val summary = "Central and state acts and subordinate legislation"
    override val live = true

    private val base = "https://www.indiacode.nic.in"

    override suspend fun browse(page: Int, sort: BrowseSort, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val offset = ((page.coerceAtLeast(1) - 1) * 20).toString()
            val primary = "$base/handle/123456789/1362/browse".toHttpUrl().newBuilder()
                .addQueryParameter("rpp", "20")
                .addQueryParameter("offset", offset)
                .addQueryParameter("type", if (sort == BrowseSort.POPULAR) "title" else "dateissued")
                .addQueryParameter("order", if (sort == BrowseSort.POPULAR) "ASC" else "DESC")
                .build()
                .toString()

            val html = HttpProvider.getText(primary, referer = "$base/")
            val parsed = parseRows(html, base)
            if (parsed.isNotEmpty()) return@withContext parsed

            val fallback = "$base/handle/123456789/1362/browse".toHttpUrl().newBuilder()
                .addQueryParameter("rpp", "20")
                .addQueryParameter("offset", offset)
                .addQueryParameter("type", "title")
                .addQueryParameter("order", "ASC")
                .build()
                .toString()
            val fallbackHtml = HttpProvider.getText(fallback, referer = "$base/")
            val fallbackItems = parseRows(fallbackHtml, base)
            if (fallbackItems.isNotEmpty()) return@withContext fallbackItems

            val pageTitle = Jsoup.parse(fallbackHtml).title().ifBlank { "no title" }
            error("India Code returned no recognizable items (page: $pageTitle)")
        }

    override suspend fun search(query: String, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val primary = "$base/handle/123456789/1362/simple-search".toHttpUrl().newBuilder()
                .addQueryParameter("query", query)
                .addQueryParameter("rpp", "20")
                .build()
                .toString()

            val html = HttpProvider.getText(primary, referer = "$base/")
            val parsed = parseRows(html, base)
            if (parsed.isNotEmpty()) return@withContext parsed

            val fallback = "$base/simple-search".toHttpUrl().newBuilder()
                .addQueryParameter("query", query)
                .addQueryParameter("rpp", "20")
                .build()
                .toString()
            val fallbackHtml = HttpProvider.getText(fallback, referer = "$base/")
            val fallbackItems = parseRows(fallbackHtml, base)
            if (fallbackItems.isNotEmpty()) return@withContext fallbackItems

            val lower = fallbackHtml.lowercase()
            if (lower.contains("no results") || lower.contains("produced no")) {
                return@withContext emptyList()
            }
            val pageTitle = Jsoup.parse(fallbackHtml).title().ifBlank { "no title" }
            error("India Code search could not parse results (page: $pageTitle)")
        }

    private fun parseRows(html: String, baseUrl: String): List<DocItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val fromTables = doc.select("table tr").mapNotNull { row ->
            val cols = row.select("td")
            if (cols.isEmpty()) return@mapNotNull null
            val linkEl = cols.firstNotNullOfOrNull { col ->
                col.selectFirst("a[href*=/handle/123456789/], a[href*=show-data]")
            } ?: return@mapNotNull null
            val href = linkEl.absUrl("href")
            if (isSkippedLink(href)) return@mapNotNull null

            val texts = cols.map { it.text().trim() }.filter { it.isNotBlank() }
            val linkText = linkEl.text().trim()
            val isGeneric = isGenericLabel(linkText)
            val title = if (!isGeneric && linkText.length > 3) {
                linkText
            } else {
                texts.filterNot { isGenericLabel(it) }.maxByOrNull { it.length }.orEmpty()
            }
            if (title.isBlank()) return@mapNotNull null

            val subtitle = texts
                .filterNot { it == title || isGenericLabel(it) }
                .take(2)
                .joinToString(" • ")

            DocItem(
                id = href.substringAfterLast("/").ifBlank { title.hashCode().toString() },
                sourceId = id,
                sourceName = name,
                title = title,
                subtitle = subtitle,
                detailUrl = href,
                format = DocFormat.PDF
            )
        }
        if (fromTables.isNotEmpty()) return fromTables.distinctBy { it.detailUrl }

        return doc.select("a[href*=/handle/123456789/], a[href*=show-data]")
            .mapNotNull { linkEl ->
                val href = linkEl.absUrl("href")
                val text = linkEl.text().trim()
                if (isSkippedLink(href) || text.length < 4 || isGenericLabel(text)) {
                    return@mapNotNull null
                }
                DocItem(
                    id = href.substringAfterLast("/").ifBlank { text.hashCode().toString() },
                    sourceId = id,
                    sourceName = name,
                    title = text,
                    subtitle = "",
                    detailUrl = href,
                    format = DocFormat.PDF
                )
            }
            .distinctBy { it.detailUrl }
    }

    private fun isGenericLabel(text: String): Boolean {
        return text.equals("View", ignoreCase = true) ||
            text.equals("View...", ignoreCase = true) ||
            text.equals("Read", ignoreCase = true) ||
            text.equals("Details", ignoreCase = true)
    }

    private fun isSkippedLink(href: String): Boolean {
        if (href.isBlank()) return true
        val clean = href.substringBefore("#").trimEnd('/')
        if (clean.endsWith("/handle/123456789/1362")) return true
        return clean.contains("/browse") ||
            clean.contains("/simple-search") ||
            clean.contains("/submit") ||
            clean.contains("logout") ||
            clean.contains("login")
    }
}

class PendingExtension(
    override val id: String,
    override val name: String,
    override val domain: String,
    override val summary: String
) : GovExtension

object ExtensionCatalog {
    val all: List<GovExtension> = listOf(
        DliExtension(),
        IndiaCodeExtension(),
        PendingExtension("egazette", "eGazette of India", "egazette.gov.in", "Notifications, bills, acts, statutory orders"),
        PendingExtension("sansad", "Sansad Digital Library", "elibrary.sansad.in", "Parliamentary debates, committee reports, bills"),
        PendingExtension("ogd", "Open Government Data", "data.gov.in", "Survey datasets, statistics, sector reports"),
        PendingExtension("niti", "NITI Aayog", "niti.gov.in", "Policy papers, analytical surveys, sector studies"),
        PendingExtension("ncrb", "NCRB", "ncrb.gov.in", "Crime in India, Prison Statistics, ADSI reports")
    )
}

class ExtensionStore(context: Context) {
    private val prefs = context.getSharedPreferences("open_gazette_ext", Context.MODE_PRIVATE)

    fun installedIds(): Set<String> =
        prefs.getStringSet("installed", emptySet())?.toSet().orEmpty()

    fun toggle(id: String): Set<String> {
        val next = installedIds().toMutableSet()
        if (!next.add(id)) next.remove(id)
        prefs.edit().putStringSet("installed", next).apply()
        return next
    }
}
