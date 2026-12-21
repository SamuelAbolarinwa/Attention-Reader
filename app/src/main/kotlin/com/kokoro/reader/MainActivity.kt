package com.kokoro.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kokoro.reader.ui.diagnostics.DiagnosticsScreen
import com.kokoro.reader.ui.diagnostics.DiagnosticsViewModel
import com.kokoro.reader.ui.library.LibraryScreen
import com.kokoro.reader.ui.library.LibraryViewModel
import com.kokoro.reader.ui.models.ModelManagementScreen
import com.kokoro.reader.ui.models.ModelManagementViewModel
import com.kokoro.reader.ui.reader.ReaderScreen
import com.kokoro.reader.ui.reader.ReaderViewModel
import com.kokoro.reader.ui.settings.SettingsScreen
import com.kokoro.reader.ui.settings.SettingsViewModel
import com.kokoro.reader.ui.textinput.TextInputScreen
import com.kokoro.reader.ui.textinput.TextInputViewModel
import com.kokoro.reader.ui.theme.KokoroReaderTheme
import com.kokoro.reader.ui.voices.VoicesScreen
import com.kokoro.reader.ui.voices.VoicesViewModel

class MainActivity : ComponentActivity() {

    private var incomingDocumentUri by mutableStateOf<Uri?>(null)
    private var incomingSharedText by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        handleIntent(intent)

        val app = application as KokoroReaderApp

        setContent {
            val settings by app.preferences.settingsFlow.collectAsState(initial = com.kokoro.reader.data.preferences.ReaderSettings())
            val currentTheme = settings.themeMode

            KokoroReaderTheme(themeMode = currentTheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    KokoroAppNavHost(
                        app = app,
                        incomingUri = incomingDocumentUri,
                        incomingText = incomingSharedText,
                        onClearIncomingIntent = {
                            incomingDocumentUri = null
                            incomingSharedText = null
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                intent.data?.let { uri ->
                    incomingDocumentUri = uri
                }
            }
            Intent.ACTION_SEND -> {
                if (intent.type == "text/plain") {
                    intent.getStringExtra(Intent.EXTRA_TEXT)?.let { text ->
                        incomingSharedText = text
                    }
                }
            }
        }
    }
}

@Composable
fun KokoroAppNavHost(
    app: KokoroReaderApp,
    incomingUri: Uri?,
    incomingText: String?,
    onClearIncomingIntent: () -> Unit
) {
    var currentScreen by remember { mutableStateOf<Screen>(Screen.Library) }
    var activeDocumentId by remember { mutableStateOf<String?>(null) }

    val libraryViewModel: LibraryViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LibraryViewModel(app.documentRepository, app.cacheManager) as T
            }
        }
    )

    val textInputViewModel: TextInputViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return TextInputViewModel(app.documentRepository) as T
            }
        }
    )

    val settingsViewModel: SettingsViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(app.preferences, app.cacheManager) as T
            }
        }
    )

    val modelManagementViewModel: ModelManagementViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ModelManagementViewModel(app) as T
            }
        }
    )

    val diagnosticsViewModel: DiagnosticsViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return DiagnosticsViewModel(app) as T
            }
        }
    )

    // Handle incoming SAF "Open with" URI
    LaunchedEffect(incomingUri) {
        incomingUri?.let { uri ->
            libraryViewModel.importDocument(uri) { docId ->
                activeDocumentId = docId
                currentScreen = Screen.Reader(docId)
                onClearIncomingIntent()
            }
        }
    }

    // Handle incoming shared text / links (Chrome -> Share -> Attention Reader)
    var pendingSharedAmbiguous by remember { mutableStateOf<com.kokoro.reader.web.SharedContentAnalysis?>(null) }
    var pendingSharedUrl by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(incomingText) {
        incomingText?.let { text ->
            val analysis = com.kokoro.reader.web.WebUrlSafety.extractUrlFromSharedText(text)
            when {
                analysis.isAmbiguous -> {
                    pendingSharedAmbiguous = analysis
                }
                analysis.extractedUrl != null -> {
                    pendingSharedUrl = analysis.extractedUrl
                    currentScreen = Screen.Library
                }
                else -> {
                    textInputViewModel.onTextChanged(text)
                    currentScreen = Screen.TextInput
                }
            }
            onClearIncomingIntent()
        }
    }

    LaunchedEffect(pendingSharedUrl) {
        val url = pendingSharedUrl ?: return@LaunchedEffect
        libraryViewModel.openWebImportDialog(url)
        pendingSharedUrl = null
    }

    pendingSharedAmbiguous?.let { ambiguous ->
        AlertDialog(
            onDismissRequest = { pendingSharedAmbiguous = null },
            title = { Text("Import shared content") },
            text = { Text("This share contains both a link and article text. Which would you like to import?") },
            confirmButton = {
                TextButton(onClick = {
                    val url = ambiguous.extractedUrl
                    pendingSharedAmbiguous = null
                    if (url != null) {
                        currentScreen = Screen.Library
                        libraryViewModel.openWebImportDialog(url)
                    }
                }) {
                    Text("Import link")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    val prose = ambiguous.rawText
                    pendingSharedAmbiguous = null
                    textInputViewModel.onTextChanged(prose)
                    currentScreen = Screen.TextInput
                }) {
                    Text("Import text")
                }
            }
        )
    }

    if (currentScreen !is Screen.Library) {
        BackHandler {
            currentScreen = when (val s = currentScreen) {
                is Screen.Voices -> if (s.returnToSettings) Screen.Settings else Screen.Library
                else -> Screen.Library
            }
        }
    }

    Crossfade(targetState = currentScreen, label = "ScreenTransition") { screen ->
        when (screen) {
            is Screen.Library -> {
                LibraryScreen(
                    viewModel = libraryViewModel,
                    narrationCoordinator = app.narrationCoordinator,
                    onOpenDocument = { docId ->
                        activeDocumentId = docId
                        currentScreen = Screen.Reader(docId)
                    },
                    onNavigateToPasteText = { currentScreen = Screen.TextInput },
                    onNavigateToVoices = { currentScreen = Screen.Voices(returnToSettings = false) },
                    onNavigateToSettings = { currentScreen = Screen.Settings }
                )
            }
            is Screen.Reader -> {
                val docId = screen.documentId
                val readerViewModel: ReaderViewModel = viewModel(
                    key = docId,
                    factory = object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            val vm = ReaderViewModel(
                                app.documentRepository,
                                app.narrationCoordinator,
                                app.playerEngine,
                                app.preferences,
                                app
                            )
                            vm.loadDocument(docId)
                            return vm as T
                        }
                    }
                )

                ReaderScreen(
                    viewModel = readerViewModel,
                    onNavigateBack = { currentScreen = Screen.Library },
                    onNavigateToSettings = { currentScreen = Screen.Settings },
                    onNavigateToDiagnostics = { currentScreen = Screen.Diagnostics },
                    onOpenDocument = { newId ->
                        activeDocumentId = newId
                        currentScreen = Screen.Reader(newId)
                    }
                )
            }
            is Screen.TextInput -> {
                TextInputScreen(
                    viewModel = textInputViewModel,
                    onNavigateBack = { currentScreen = Screen.Library },
                    onStartReading = { docId ->
                        activeDocumentId = docId
                        currentScreen = Screen.Reader(docId)
                    }
                )
            }
            is Screen.Settings -> {
                SettingsScreen(
                    viewModel = settingsViewModel,
                    onNavigateBack = { currentScreen = Screen.Library },
                    onNavigateToVoices = { currentScreen = Screen.Voices(returnToSettings = true) }
                )
            }
            is Screen.Voices -> {
                val voicesViewModel: VoicesViewModel = viewModel(
                    factory = object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>): T {
                            return VoicesViewModel(app) as T
                        }
                    }
                )
                VoicesScreen(
                    viewModel = voicesViewModel,
                    onNavigateBack = {
                        currentScreen = if (screen.returnToSettings) Screen.Settings else Screen.Library
                    }
                )
            }
            is Screen.ModelManagement -> {
                ModelManagementScreen(
                    viewModel = modelManagementViewModel,
                    onNavigateBack = { currentScreen = Screen.Library }
                )
            }
            is Screen.Diagnostics -> {
                DiagnosticsScreen(
                    viewModel = diagnosticsViewModel,
                    onNavigateBack = {
                        val docId = activeDocumentId
                        if (docId != null) {
                            currentScreen = Screen.Reader(docId)
                        } else {
                            currentScreen = Screen.Library
                        }
                    }
                )
            }
        }
    }
}

