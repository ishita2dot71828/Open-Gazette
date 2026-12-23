package com.opengazette.app

import android.content.Context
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
    }
}
