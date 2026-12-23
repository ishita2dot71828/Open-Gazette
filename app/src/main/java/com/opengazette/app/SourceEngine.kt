package com.opengazette.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.TimeUnit

enum class DocFormat { PDF, TEXT }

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
    suspend fun search(query: String, apiKey: String = ""): List<DocItem> = emptyList()
}

object HttpProvider {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun getText(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "OpenGazette/0.1 (Android; OpenSource)")
            .build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("HTTP ${res.code}")
            return res.body?.string().orEmpty()
        }
    }
}

class DliExtension : GovExtension {
    override val id = "dli"
    override val name = "Digital Library of India"
    override val domain = "archive.org/details/digitallibraryindia"
    override val summary = "Indian public library scans, gazettes, and books"
    override val live = true

    override suspend fun search(query: String, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val url = "https://archive.org/advancedsearch.php".toHttpUrl().newBuilder()
                .addQueryParameter("q", "collection:digitallibraryindia AND ($query)")
                .addQueryParameter("fl[]", "identifier")
                .addQueryParameter("fl[]", "title")
                .addQueryParameter("fl[]", "creator")
                .addQueryParameter("fl[]", "date")
                .addQueryParameter("rows", "20")
                .addQueryParameter("page", "1")
                .addQueryParameter("output", "json")
                .build()

            val docs = JSONObject(HttpProvider.getText(url.toString()))
                .getJSONObject("response")
                .getJSONArray("docs")

            List(docs.length()) { i ->
                val obj = docs.getJSONObject(i)
                val identifier = obj.optString("identifier")
                val creator = when (val c = obj.opt("creator")) {
                    is JSONArray -> c.optString(0)
                    is String -> c
                    else -> ""
                }
                val date = obj.optString("date").take(10)
                DocItem(
                    id = identifier,
                    sourceId = id,
                    sourceName = name,
                    title = obj.optString("title", identifier),
                    subtitle = listOf(creator, date).filter { it.isNotBlank() }.joinToString(" • "),
                    detailUrl = "https://archive.org/metadata/$identifier",
                    format = DocFormat.PDF
                )
            }
        }
}

class IndiaCodeExtension : GovExtension {
    override val id = "indiacode"
    override val name = "India Code"
    override val domain = "indiacode.nic.in"
    override val summary = "Central and state acts and subordinate legislation"
    override val live = true

    override suspend fun search(query: String, apiKey: String): List<DocItem> =
        withContext(Dispatchers.IO) {
            val base = "https://www.indiacode.nic.in"
            val url = "$base/handle/123456789/1362/simple-search".toHttpUrl().newBuilder()
                .addQueryParameter("query", query)
                .addQueryParameter("rpp", "20")
                .build()

            val doc = Jsoup.parse(HttpProvider.getText(url.toString()), base)
            doc.select("table.table tbody tr").mapNotNull { row ->
                val cols = row.select("td")
                if (cols.size < 4) return@mapNotNull null
                val link = cols[3].selectFirst("a")?.absUrl("href") ?: return@mapNotNull null
                DocItem(
                    id = link.substringAfterLast("/"),
                    sourceId = id,
                    sourceName = name,
                    title = cols[2].text().trim(),
                    subtitle = "${cols[1].text().trim()} • ${cols[0].text().trim()}",
                    detailUrl = link,
                    format = DocFormat.PDF
                )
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
