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

    fun buildRequest(url: String, referer: String? = null, accept: String? = null): Request {
        return Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            .header(
                "Accept",
                accept ?: "text/html,application/xhtml+xml,application/xml;q=0.9,application/pdf;q=0.9,*/*;q=0.8"
            )
            .header("Accept-Language", "en-IN,en;q=0.9")
            .apply {
                if (!referer.isNullOrBlank()) header("Referer", referer)
            }
            .build()
    }

    fun getText(url: String, referer: String? = null, accept: String? = null): String {
        val req = buildRequest(url, referer, accept)
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("HTTP ${res.code} from ${req.url.host}")
            return res.body?.string().orEmpty()
        }
    }

    fun getJson(url: String): JSONObject {
        return JSONObject(
            getText(url, accept = "application/json, application/hal+json, */*")
        )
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
    override val domain = "indiacode.gov.in"
    override val summary = "Central and state acts, rules, and sections"
    override val live = true

    private val base = "https://indiacode.gov.in"
    private val searchEndpoint = "$base/server/api/discover/search/objects"

    override suspend fun browse(page: Int, sort: BrowseSort, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val apiPage = (page - 1).coerceAtLeast(0).toString()
            val primaryUrl = searchEndpoint.toHttpUrl().newBuilder()
                .addQueryParameter("size", "20")
                .addQueryParameter("page", apiPage)
                .apply {
                    if (sort == BrowseSort.POPULAR) {
                        addQueryParameter("f.identifier_collection", "ACT,equals")
                    } else {
                        addQueryParameter("sort", "dc.date.accessioned,DESC")
                    }
                }
                .build()
                .toString()

            val primary = runCatching { fetchObjects(primaryUrl) }
            if (primary.isSuccess) {
                val list = primary.getOrThrow()
                if (list.isNotEmpty() || sort == BrowseSort.POPULAR) return@withContext list
            }

            val fallbackUrl = searchEndpoint.toHttpUrl().newBuilder()
                .addQueryParameter("size", "20")
                .addQueryParameter("page", apiPage)
                .build()
                .toString()
            fetchObjects(fallbackUrl)
        }

    override suspend fun search(query: String, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val url = searchEndpoint.toHttpUrl().newBuilder()
                .addQueryParameter("query", query)
                .addQueryParameter("size", "20")
                .addQueryParameter("page", "0")
                .build()
                .toString()
            fetchObjects(url)
        }

    private fun fetchObjects(url: String): List<DocItem> {
        val objects = HttpProvider.getJson(url)
            .optJSONObject("_embedded")
            ?.optJSONObject("searchResult")
            ?.optJSONObject("_embedded")
            ?.optJSONArray("objects")
            ?: return emptyList()

        return buildList {
            for (i in 0 until objects.length()) {
                val item = objects.optJSONObject(i)
                    ?.optJSONObject("_embedded")
                    ?.optJSONObject("indexableObject")
                    ?: continue

                val uuid = item.optString("uuid").ifBlank { item.optString("id") }
                if (uuid.isBlank()) continue

                val metadata = item.optJSONObject("metadata")
                val collection = metaFirst(metadata, "dc.identifier.collection").orEmpty()
                val rawTitle = item.optString("name")
                    .ifBlank { metaFirst(metadata, "dc.title").orEmpty() }
                    .ifBlank { uuid }
                val sectionNo = metaFirst(metadata, "dc.identifier.section_number")
                val isSectionWithText = collection.equals("SECTION", ignoreCase = true) &&
                    !metaFirst(metadata, "dc.identifier.section_page_note").isNullOrBlank()

                val title = if (collection.equals("SECTION", ignoreCase = true) && !sectionNo.isNullOrBlank()) {
                    "Sec. $sectionNo: $rawTitle"
                } else {
                    rawTitle
                }

                val state = metaFirst(metadata, "dc.identifier.state_name")
                val actName = metaFirst(metadata, "dc.identifier.act_name")?.takeIf { it != rawTitle }
                val year = metaFirst(metadata, "dc.date.act_year")
                    ?: metaFirst(metadata, "dc.date.issued")?.take(4)

                val subtitle = listOfNotNull(
                    collection.ifBlank { null },
                    state,
                    actName,
                    year
                ).joinToString(" • ")

                val detailUrl = item.optJSONObject("_links")
                    ?.optJSONObject("self")
                    ?.optString("href")
                    .orEmpty()
                    .replaceFirst("http://indiacode.gov.in", base)
                    .ifBlank { "$base/server/api/core/items/$uuid" }

                add(
                    DocItem(
                        id = uuid,
                        sourceId = id,
                        sourceName = name,
                        title = title,
                        subtitle = subtitle,
                        detailUrl = detailUrl,
                        format = if (isSectionWithText) DocFormat.TEXT else DocFormat.PDF
                    )
                )
            }
        }.distinctBy { it.id }
    }

    private fun metaFirst(metadata: JSONObject?, key: String): String? {
        return metadata?.optJSONArray(key)
            ?.optJSONObject(0)
            ?.optString("value")
            ?.takeIf { it.isNotBlank() && it != "null" }
    }
}

class EGazetteExtension : GovExtension {
    override val id = "egazette"
    override val name = "eGazette of India"
    override val domain = "egazette.gov.in"
    override val summary = "Central Extraordinary & Weekly notifications"
    override val live = true

    private val homeUrl = "https://egazette.gov.in/"
    private val gazetteIdRegex = Regex("CG-[A-Z]{2}-[EW]-(\\d{2})(\\d{2})(\\d{4})-(\\d{5,7})")
    private val sizeRegex = Regex("\\d+(?:\\.\\d+)?\\s*[KMG]?B", RegexOption.IGNORE_CASE)
    private val dateRegex = Regex("\\d{2}-[A-Za-z]{3}-\\d{4}")

    override suspend fun browse(page: Int, sort: BrowseSort, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val sortExpr = if (sort == BrowseSort.POPULAR) "downloads desc" else "addeddate desc"
            if (page == 1 && sort == BrowseSort.LATEST) {
                val liveResult = runCatching { fetchHomepageGazettes() }
                val archiveResult = runCatching {
                    fetchArchive("collection:gazetteofindia AND identifier:in.gazette.central*", sortExpr, 1)
                        .ifEmpty { fetchArchive("collection:gazetteofindia", sortExpr, 1) }
                }
                val liveItems = liveResult.getOrDefault(emptyList())
                val archiveItems = archiveResult.getOrDefault(emptyList())
                if (liveItems.isEmpty() && archiveItems.isEmpty()) {
                    val err = liveResult.exceptionOrNull() ?: archiveResult.exceptionOrNull()
                    if (err != null) throw err
                }
                val seenNumIds = liveItems.map { it.id }.toSet()
                return@withContext (liveItems + archiveItems.filterNot {
                    it.id.substringAfterLast(".") in seenNumIds
                }).distinctBy { it.id }
            }

            fetchArchive("collection:gazetteofindia AND identifier:in.gazette.central*", sortExpr, page)
                .ifEmpty { fetchArchive("collection:gazetteofindia", sortExpr, page) }
        }

    override suspend fun search(query: String, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            val centralHits = fetchArchive(
                "collection:gazetteofindia AND identifier:in.gazette.central* AND ($trimmed)",
                "addeddate desc",
                1
            )
            val archiveHits = centralHits.ifEmpty {
                fetchArchive("collection:gazetteofindia AND ($trimmed)", "addeddate desc", 1)
            }
            val liveHits = runCatching { fetchHomepageGazettes() }
                .getOrDefault(emptyList())
                .filter {
                    it.title.contains(trimmed, ignoreCase = true) ||
                        it.subtitle.contains(trimmed, ignoreCase = true)
                }
            val seenNumIds = liveHits.map { it.id }.toSet()
            (liveHits + archiveHits.filterNot {
                it.id.substringAfterLast(".") in seenNumIds
            }).distinctBy { it.id }
        }

    private fun fetchHomepageGazettes(): List<DocItem> {
        val html = HttpProvider.getText(homeUrl)
        val doc = Jsoup.parse(html, homeUrl)
        val fromRows = doc.select("tr")
            .filter { row ->
                row.select("tr").size <= 1 && gazetteIdRegex.containsMatchIn(row.text())
            }
            .mapNotNull { row ->
                val match = gazetteIdRegex.find(row.text()) ?: return@mapNotNull null
                val cells = row.select("> td")
                    .map { it.text().trim() }
                    .filter { it.isNotBlank() }
                    .ifEmpty { row.select("td").map { it.text().trim() }.filter { it.isNotBlank() } }
                buildLiveItem(match, cells)
            }

        val parsed = if (fromRows.isNotEmpty()) {
            fromRows
        } else {
            gazetteIdRegex.findAll(doc.body()?.text().orEmpty())
                .map { match -> buildLiveItem(match, emptyList()) }
                .toList()
        }
        return parsed.distinctBy { it.id }
    }

    private fun buildLiveItem(match: MatchResult, cells: List<String>): DocItem {
        val gazetteId = match.value
        val dd = match.groupValues[1]
        val mm = match.groupValues[2]
        val year = match.groupValues[3]
        val numId = match.groupValues[4]
        val kind = if (gazetteId.contains("-W-")) "Weekly" else "Extraordinary"

        val sizeText = cells.firstOrNull { sizeRegex.matches(it) }
        val cleanParts = cells.filterNot { cell ->
            cell.contains(gazetteId) ||
                cell.equals("Download", ignoreCase = true) ||
                cell.equals("View", ignoreCase = true) ||
                sizeRegex.matches(cell) ||
                dateRegex.matches(cell) ||
                cell.startsWith("This Gazette may contain", ignoreCase = true)
        }.distinct()

        val title = when {
            cleanParts.size >= 2 -> cleanParts.maxByOrNull { it.length }.orEmpty()
            cleanParts.size == 1 -> cleanParts[0]
            else -> "$kind Gazette ($dd-$mm-$year)"
        }
        val extra = cleanParts.filterNot { it == title }.firstOrNull()
        val subtitle = listOfNotNull(
            "Live • $kind",
            extra,
            "$dd-$mm-$year",
            gazetteId,
            sizeText
        ).distinct().joinToString(" • ")

        return DocItem(
            id = numId,
            sourceId = id,
            sourceName = name,
            title = title,
            subtitle = subtitle,
            detailUrl = "https://egazette.gov.in/WriteReadData/$year/$numId.pdf",
            format = DocFormat.PDF
        )
    }

    private val archiveFieldNames =
        "Date|Ministry|Department|Subject|Office|Gazette Source|Gazette ID|Issue ID"

    private fun fetchArchive(q: String, sortExpr: String, page: Int): List<DocItem> {
        val url = "https://archive.org/advancedsearch.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("sort[]", sortExpr)
            .addQueryParameter("fl[]", "identifier")
            .addQueryParameter("fl[]", "title")
            .addQueryParameter("fl[]", "creator")
            .addQueryParameter("fl[]", "date")
            .addQueryParameter("fl[]", "description")
            .addQueryParameter("rows", "20")
            .addQueryParameter("page", page.coerceAtLeast(1).toString())
            .addQueryParameter("output", "json")
            .build()

        val docs = HttpProvider.getJson(url.toString())
            .optJSONObject("response")
            ?.optJSONArray("docs")
            ?: return emptyList()

        return List(docs.length()) { i ->
            val obj = docs.getJSONObject(i)
            val identifier = obj.optString("identifier")
            val baseTitle = obj.optFirstString("title").ifBlank { identifier }
            val creator = obj.optFirstString("creator")
            val date = obj.optString("date").take(10)

            val rawDesc = when (val v = obj.opt("description")) {
                is JSONArray -> List(v.length()) { j -> v.optString(j) }.joinToString(" ")
                is String -> v
                else -> ""
            }
            val flatDesc = Jsoup.parse(rawDesc.replace(Regex("(?i)<br\\s*/?>"), " "))
                .text()
                .replace(Regex("\\s+"), " ")
                .trim()
                .replace(Regex("(?i)\\s+(?=(?:$archiveFieldNames)\\s*:)"), "\n")

            val ministry = extractField(flatDesc, "Ministry")
                ?: creator.takeIf { it.isNotBlank() }
            val department = extractField(flatDesc, "Department")
            val office = extractField(flatDesc, "Office")
            val subject = extractField(flatDesc, "Subject")
            val gazetteNo = extractField(flatDesc, "Gazette ID")
                ?: extractField(flatDesc, "Issue ID")
                ?: identifier.substringAfterLast(".").takeIf { it != identifier }
                ?: identifier

            val title = subject ?: baseTitle
            val subtitle = listOfNotNull(
                ministry,
                department?.takeIf { !it.equals(ministry, ignoreCase = true) },
                office?.takeIf { !it.equals(department, ignoreCase = true) },
                date.ifBlank { null },
                gazetteNo
            ).distinct().joinToString(" • ")

            DocItem(
                id = identifier,
                sourceId = id,
                sourceName = name,
                title = title,
                subtitle = subtitle,
                detailUrl = "https://archive.org/metadata/$identifier",
                format = DocFormat.PDF
            )
        }.distinctBy { it.id }
    }

    private fun extractField(text: String, field: String): String? {
        return Regex("(?im)^${Regex.escape(field)}\\s*:\\s*(.+)$")
            .find(text)
            ?.groupValues
            ?.get(1)
            ?.trim()
            ?.takeIf {
                it.isNotBlank() &&
                    !it.equals("URL", ignoreCase = true) &&
                    !it.equals("Not Applicable", ignoreCase = true) &&
                    !it.equals("NOT available", ignoreCase = true) &&
                    !it.startsWith("This Gazette may contain", ignoreCase = true)
            }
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
        EGazetteExtension(),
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
