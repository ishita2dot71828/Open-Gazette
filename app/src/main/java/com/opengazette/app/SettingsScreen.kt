package com.opengazette.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File

enum class PdfMode(val label: String) {
    WARM("Warm"),
    SEPIA("Sepia"),
    DARK("Dark"),
    NORMAL("Normal")
}

enum class TextMode(val label: String) {
    DARK("Dark"),
    SEPIA("Sepia")
}

data class AppSettings(
    val dynamicColor: Boolean = true,
    val pdfMode: PdfMode = PdfMode.WARM,
    val textMode: TextMode = TextMode.DARK,
    val ogdApiKey: String = ""
)

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("open_gazette_prefs", Context.MODE_PRIVATE)

    fun load(): AppSettings = AppSettings(
        dynamicColor = prefs.getBoolean("dynamic_color", true),
        pdfMode = runCatching { PdfMode.valueOf(prefs.getString("pdf_mode", "WARM") ?: "WARM") }
            .getOrDefault(PdfMode.WARM),
        textMode = runCatching { TextMode.valueOf(prefs.getString("text_mode", "DARK") ?: "DARK") }
            .getOrDefault(TextMode.DARK),
        ogdApiKey = prefs.getString("ogd_api_key", "").orEmpty()
    )

    fun save(settings: AppSettings) {
        prefs.edit()
            .putBoolean("dynamic_color", settings.dynamicColor)
            .putString("pdf_mode", settings.pdfMode.name)
            .putString("text_mode", settings.textMode.name)
            .putString("ogd_api_key", settings.ogdApiKey)
            .apply()
    }
}

private fun openLink(context: Context, url: String) {
    runCatching {
        val action = if (url.startsWith("mailto:", ignoreCase = true)) {
            Intent.ACTION_SENDTO
        } else {
            Intent.ACTION_VIEW
        }
        val intent = Intent(action, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

@Composable
fun SettingsScreen(
    settings: AppSettings,
    onUpdate: (AppSettings) -> Unit
) {
    val context = LocalContext.current
    var cacheMessage by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Appearance", style = MaterialTheme.typography.titleMedium)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Material You colors", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Use wallpaper accent palette",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.dynamicColor,
                onCheckedChange = { onUpdate(settings.copy(dynamicColor = it)) }
            )
        }

        HorizontalDivider()
        Text("Reader", style = MaterialTheme.typography.titleMedium)

        Text("PDF eye-comfort tint", style = MaterialTheme.typography.bodyMedium)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PdfMode.entries.forEach { mode ->
                FilterChip(
                    selected = settings.pdfMode == mode,
                    onClick = { onUpdate(settings.copy(pdfMode = mode)) },
                    label = { Text(mode.label) }
                )
            }
        }

        Text("Non-PDF text theme", style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextMode.entries.forEach { mode ->
                FilterChip(
                    selected = settings.textMode == mode,
                    onClick = { onUpdate(settings.copy(textMode = mode)) },
                    label = { Text(mode.label) }
                )
            }
        }

        HorizontalDivider()
        Text("Sources & Storage", style = MaterialTheme.typography.titleMedium)

        OutlinedTextField(
            value = settings.ogdApiKey,
            onValueChange = { onUpdate(settings.copy(ogdApiKey = it.trim())) },
            label = { Text("data.gov.in API Key (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedButton(
            onClick = {
                File(context.filesDir, "offline_docs").deleteRecursively()
                cacheMessage = "Offline cache cleared"
            }
        ) {
            Text("Clear downloaded documents")
        }

        if (cacheMessage.isNotEmpty()) {
            Text(
                cacheMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        HorizontalDivider()
        Text("Credits", style = MaterialTheme.typography.titleMedium)
        CreditsCard(onOpenLink = { url -> openLink(context, url) })
    }
}

@Composable
private fun CreditsCard(onOpenLink: (String) -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("OpenGazette — Credits", style = MaterialTheme.typography.titleSmall)
            Text("Developer: Ishita", style = MaterialTheme.typography.bodyMedium)

            CreditLinkRow(
                label = "GitHub",
                value = "https://github.com/ishita2dot71828",
                url = "https://github.com/ishita2dot71828",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "Email",
                value = "ishitaroy.2.71828@gmail.com",
                url = "mailto:ishitaroy.2.71828@gmail.com",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "Repository",
                value = "https://github.com/ishita2dot71828/Open-Gazette",
                url = "https://github.com/ishita2dot71828/Open-Gazette",
                onClick = onOpenLink
            )

            Spacer(Modifier.height(4.dp))
            Text("Active Sources", style = MaterialTheme.typography.titleSmall)
            CreditLinkRow(
                label = "Digital Library of India",
                value = "https://archive.org/details/digitallibraryindia",
                url = "https://archive.org/details/digitallibraryindia",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "Internet Archive API (DLI & Gazette of India)",
                value = "https://archive.org/advancedsearch.php",
                url = "https://archive.org/advancedsearch.php",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "India Code",
                value = "https://indiacode.gov.in",
                url = "https://indiacode.gov.in",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "eGazette of India",
                value = "https://egazette.gov.in/",
                url = "https://egazette.gov.in/",
                onClick = onOpenLink
            )

            Spacer(Modifier.height(4.dp))
            Text("Planned Sources", style = MaterialTheme.typography.titleSmall)
            CreditLinkRow(
                label = "Sansad Digital Library",
                value = "https://elibrary.sansad.in",
                url = "https://elibrary.sansad.in",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "Open Government Data",
                value = "https://data.gov.in",
                url = "https://data.gov.in",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "NITI Aayog",
                value = "https://niti.gov.in",
                url = "https://niti.gov.in",
                onClick = onOpenLink
            )
            CreditLinkRow(
                label = "NCRB",
                value = "https://ncrb.gov.in",
                url = "https://ncrb.gov.in",
                onClick = onOpenLink
            )

            Spacer(Modifier.height(4.dp))
            Text("Libraries & Certificates", style = MaterialTheme.typography.titleSmall)
            Text(
                "OkHttp, Jsoup, Jetpack Compose, Material 3",
                style = MaterialTheme.typography.bodyMedium
            )
            CreditLinkRow(
                label = "Let's Encrypt YR1 Intermediate",
                value = "http://yr1.i.lencr.org/",
                url = "http://yr1.i.lencr.org/",
                onClick = onOpenLink
            )

            Spacer(Modifier.height(4.dp))
            Text(
                "App logo by Ishita using Ibis Paint",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CreditLinkRow(
    label: String,
    value: String,
    url: String,
    onClick: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick(url) }
            .padding(vertical = 4.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary
        )
    }
}
