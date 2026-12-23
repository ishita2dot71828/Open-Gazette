package com.opengazette.app

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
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
    var activeSource by remember { mutableStateOf<GovExtension?>(null) }
    var selected by remember { mutableIntStateOf(1) }

    BackHandler(enabled = activeDoc != null || activeSource != null) {
        if (activeDoc != null) activeDoc = null else activeSource = null
    }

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
        val currentDoc = activeDoc
        val currentSource = activeSource
        when {
            currentDoc != null -> {
                if (currentDoc.doc.format == DocFormat.PDF) {
                    PdfReaderScreen(
                        saved = currentDoc,
                        mode = settings.pdfMode,
                        onModeChange = { next ->
                            settings = settings.copy(pdfMode = next)
                            settingsStore.save(settings)
                        },
                        onClose = { activeDoc = null }
                    )
                } else {
                    TextReaderScreen(
                        saved = currentDoc,
                        mode = settings.textMode,
                        onModeChange = { next ->
                            settings = settings.copy(textMode = next)
                            settingsStore.save(settings)
                        },
                        onClose = { activeDoc = null }
                    )
                }
            }

            currentSource != null -> {
                SourceBrowserScreen(
                    source = currentSource,
                    apiKey = settings.ogdApiKey,
                    library = libraryStore,
                    onOpened = { saved ->
                        savedDocs = libraryStore.list()
                        activeDoc = saved
                    },
                    onBack = { activeSource = null }
                )
            }

            else -> {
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
                                onToggle = { id ->
                                    installed = extensionStore.toggle(id)
                                    if (activeSource?.id == id && id !in installed) {
                                        activeSource = null
                                    }
                                },
                                onOpenSource = { activeSource = it }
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
}

@Composable
fun ExtensionsTab(
    installed: Set<String>,
    onToggle: (String) -> Unit,
    onOpenSource: (GovExtension) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(ExtensionCatalog.all, key = { it.id }) { ext ->
            val isAdded = ext.id in installed
            ElevatedCard(
                onClick = { if (isAdded && ext.live) onOpenSource(ext) },
                enabled = isAdded && ext.live,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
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
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilledTonalButton(onClick = { onOpenSource(ext) }) {
                                Text("Browse")
                            }
                            TextButton(onClick = { onToggle(ext.id) }) {
                                Text("Remove")
                            }
                        }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceBrowserScreen(
    source: GovExtension,
    apiKey: String,
    library: LibraryStore,
    onOpened: (SavedDoc) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var sort by remember(source.id) { mutableStateOf(BrowseSort.LATEST) }
    var queryInput by remember(source.id) { mutableStateOf("") }
    var activeQuery by remember(source.id) { mutableStateOf("") }
    var page by remember(source.id, sort, activeQuery) { mutableIntStateOf(1) }
    var items by remember(source.id) { mutableStateOf<List<DocItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Loading ${source.name}...") }

    LaunchedEffect(source.id, sort, activeQuery, page) {
        loading = true
        status = if (activeQuery.isBlank()) {
            "Loading ${sort.label.lowercase()} (page $page)..."
        } else {
            "Searching \"$activeQuery\"..."
        }
        runCatching {
            if (activeQuery.isBlank()) {
                source.browse(page, sort, apiKey)
            } else {
                source.search(activeQuery, apiKey)
            }
        }.onSuccess { found ->
            items = found.distinctBy { "${it.sourceId}_${it.id}" }
            status = if (items.isEmpty()) {
                "No items returned. Try the search bar above."
            } else {
                "${items.size} items — tap any card to read offline"
            }
        }.onFailure { err ->
            items = emptyList()
            status = "Load error: ${err.message}"
        }
        loading = false
    }

    val submitSearch = {
        activeQuery = queryInput.trim()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(source.name, maxLines = 1)
                        Text(
                            source.domain,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        bottomBar = {
            if (activeQuery.isBlank()) {
                Surface(tonalElevation = 2.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        TextButton(
                            enabled = !loading && page > 1,
                            onClick = { page-- }
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Prev")
                        }
                        Text("Page $page", style = MaterialTheme.typography.labelMedium)
                        TextButton(
                            enabled = !loading && items.size >= 20,
                            onClick = { page++ }
                        ) {
                            Text("Next")
                            Spacer(Modifier.width(4.dp))
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            OutlinedTextField(
                value = queryInput,
                onValueChange = { queryInput = it },
                label = { Text("Filter inside ${source.name}") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (queryInput.isNotEmpty() || activeQuery.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    queryInput = ""
                                    activeQuery = ""
                                }
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = "Clear")
                            }
                        }
                        IconButton(enabled = !loading, onClick = submitSearch) {
                            Icon(Icons.Filled.Search, contentDescription = "Search")
                        }
                    }
                }
            )

            Spacer(Modifier.height(8.dp))

            if (activeQuery.isBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BrowseSort.entries.forEach { option ->
                        FilterChip(
                            selected = sort == option,
                            onClick = { sort = option },
                            label = { Text(option.label) }
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
            }

            if (loading || downloading) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(items, key = { "${it.sourceId}_${it.id}" }) { doc ->
                    ElevatedCard(
                        onClick = {
                            if (!downloading) {
                                scope.launch {
                                    downloading = true
                                    status = "Downloading ${doc.title}..."
                                    runCatching { DocDownloader.fetchAndSave(context, library, doc) }
                                        .onSuccess {
                                            status = "Opened offline copy"
                                            onOpened(it)
                                        }
                                        .onFailure { status = "Download error: ${it.message}" }
                                    downloading = false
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

    val runGlobalSearch = {
        if (!busy && query.isNotBlank() && activeSources.isNotEmpty()) {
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
                results = found.distinctBy { "${it.sourceId}_${it.id}" }
                status = when {
                    results.isNotEmpty() -> "${results.size} results — tap any card to read offline"
                    errors.isNotEmpty() -> errors.joinToString("\n")
                    else -> "No matching documents found"
                }
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search across ${activeSources.size} active source(s)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { runGlobalSearch() }),
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = {
                IconButton(
                    enabled = !busy && query.isNotBlank() && activeSources.isNotEmpty(),
                    onClick = { runGlobalSearch() }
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
