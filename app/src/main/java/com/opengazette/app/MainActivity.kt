package com.opengazette.app

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { OpenGazetteApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OpenGazetteApp() {
    val context = LocalContext.current
    val settingsStore = remember { SettingsStore(context) }
    val extensionStore = remember { ExtensionStore(context) }
    val libraryStore = remember { LibraryStore(context) }

    var settings by remember { mutableStateOf(settingsStore.load()) }
    var installed by remember { mutableStateOf(extensionStore.installedIds()) }
    var savedDocs by remember { mutableStateOf(libraryStore.list()) }
    var activeDoc by remember { mutableStateOf<SavedDoc?>(null) }
    var selected by remember { mutableIntStateOf(1) }

    BackHandler(enabled = activeDoc != null) { activeDoc = null }

    val colors = if (settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        dynamicDarkColorScheme(context)
    } else {
        darkColorScheme()
    }

    val tabs = listOf(
        "Library" to Icons.Filled.Bookmarks,
        "Extensions" to Icons.Filled.Extension,
        "Search" to Icons.Filled.Search,
        "Settings" to Icons.Filled.Settings
    )

    MaterialTheme(colorScheme = colors) {
        val current = activeDoc
        if (current != null) {
            if (current.doc.format == DocFormat.PDF) {
                PdfReaderScreen(
                    saved = current,
                    mode = settings.pdfMode,
                    onModeChange = { next ->
                        settings = settings.copy(pdfMode = next)
                        settingsStore.save(settings)
                    },
                    onClose = { activeDoc = null }
                )
            } else {
                TextReaderScreen(
                    saved = current,
                    mode = settings.textMode,
                    onModeChange = { next ->
                        settings = settings.copy(textMode = next)
                        settingsStore.save(settings)
                    },
                    onClose = { activeDoc = null }
                )
            }
        } else {
            Scaffold(
                topBar = { TopAppBar(title = { Text("OpenGazette") }) },
                bottomBar = {
                    NavigationBar {
                        tabs.forEachIndexed { index, (label, icon) ->
                            NavigationBarItem(
                                selected = selected == index,
                                onClick = {
                                    selected = index
                                    if (index == 0) savedDocs = libraryStore.list()
                                },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    when (selected) {
                        0 -> LibraryTab(
                            items = savedDocs,
                            onOpen = { activeDoc = it },
                            onDelete = { savedDocs = libraryStore.remove(it) }
                        )
                        1 -> ExtensionsTab(
                            installed = installed,
                            onToggle = { installed = extensionStore.toggle(it) }
                        )
                        2 -> SearchTab(
                            installed = installed,
                            apiKey = settings.ogdApiKey,
                            library = libraryStore,
                            onOpened = { saved ->
                                savedDocs = libraryStore.list()
                                activeDoc = saved
                            }
                        )
                        3 -> SettingsScreen(
                            settings = settings,
                            onUpdate = {
                                settings = it
                                settingsStore.save(it)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ExtensionsTab(installed: Set<String>, onToggle: (String) -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(ExtensionCatalog.all, key = { it.id }) { ext ->
            val isAdded = ext.id in installed
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(ext.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            ext.domain,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            ext.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    if (isAdded) {
                        OutlinedButton(onClick = { onToggle(ext.id) }) { Text("Remove") }
                    } else {
                        Button(onClick = { onToggle(ext.id) }, enabled = ext.live) {
                            Text(if (ext.live) "Install" else "Soon")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SearchTab(
    installed: Set<String>,
    apiKey: String,
    library: LibraryStore,
    onOpened: (SavedDoc) -> Unit
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<DocItem>>(emptyList()) }
    var status by remember { mutableStateOf("Install extensions, then search.") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val activeSources = remember(installed) {
        ExtensionCatalog.all.filter { it.id in installed && it.live }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search across ${activeSources.size} active source(s)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = {
                IconButton(
                    enabled = !busy && query.isNotBlank() && activeSources.isNotEmpty(),
                    onClick = {
                        scope.launch {
                            busy = true
                            status = "Searching..."
                            val found = mutableListOf<DocItem>()
                            val errors = mutableListOf<String>()
                            for (source in activeSources) {
                                runCatching { source.search(query.trim(), apiKey) }
                                    .onSuccess { found += it }
                                    .onFailure { errors += "${source.name}: ${it.message}" }
                            }
                            results = found
                            status = when {
                                found.isNotEmpty() -> "${found.size} results — tap any card to read offline"
                                errors.isNotEmpty() -> errors.joinToString("\n")
                                else -> "No matching documents found"
                            }
                            busy = false
                        }
                    }
                ) {
                    Icon(Icons.Filled.Search, contentDescription = "Search")
                }
            }
        )

        Spacer(Modifier.height(10.dp))
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(results, key = { "${it.sourceId}_${it.id}" }) { doc ->
                ElevatedCard(
                    onClick = {
                        if (!busy) {
                            scope.launch {
                                busy = true
                                status = "Downloading ${doc.title}..."
                                runCatching { DocDownloader.fetchAndSave(context, library, doc) }
                                    .onSuccess {
                                        status = "Opened offline copy"
                                        onOpened(it)
                                    }
                                    .onFailure { status = "Download error: ${it.message}" }
                                busy = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(doc.title, style = MaterialTheme.typography.titleSmall)
                        if (doc.subtitle.isNotBlank()) {
                            Text(
                                doc.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            doc.sourceName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}
