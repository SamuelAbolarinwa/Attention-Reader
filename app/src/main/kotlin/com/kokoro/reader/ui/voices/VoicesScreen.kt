package com.kokoro.reader.ui.voices

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.preferences.ReaderSettings
import com.kokoro.reader.ui.components.PreviewPhase
import com.kokoro.reader.ui.components.VoiceManagementContent
import com.kokoro.reader.util.SingleFlightExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class VoicesViewModel(private val app: KokoroReaderApp) : ViewModel() {

    private val singleFlight = SingleFlightExecutor()
    private var previewJob: Job? = null

    val settings: StateFlow<ReaderSettings> = app.preferences.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReaderSettings()
    )

    private val _previewingVoiceId = MutableStateFlow<String?>(null)
    val previewingVoiceId: StateFlow<String?> = _previewingVoiceId.asStateFlow()

    private val _previewPhase = MutableStateFlow(PreviewPhase.IDLE)
    val previewPhase: StateFlow<PreviewPhase> = _previewPhase.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun consumeMessage() {
        _message.value = null
    }

    fun setDefaultVoice(voice: KokoroVoice) {
        viewModelScope.launch {
            app.preferences.updateDefaultVoice(voice.id)
            _message.value = "Default voice updated."
        }
    }

    fun toggleFavourite(voiceId: String) {
        viewModelScope.launch {
            app.preferences.toggleFavouriteVoice(voiceId)
        }
    }

    fun setVoicePitch(voiceId: String, semitones: Float) {
        val snapped = ((semitones.coerceIn(-3f, 2f) * 2f).toInt() / 2f)
        viewModelScope.launch {
            app.preferences.updateVoicePitch(voiceId, snapped)
        }
    }

    fun stopPreview() {
        val wasPreviewing = _previewingVoiceId.value != null || _previewPhase.value != PreviewPhase.IDLE
        previewJob?.cancel()
        previewJob = null
        if (wasPreviewing) {
            app.playerEngine.stop()
            _previewingVoiceId.value = null
            _previewPhase.value = PreviewPhase.IDLE
            app.narrationCoordinator.endPreview()
        }
    }

    fun previewVoice(voice: KokoroVoice) {
        if (_previewingVoiceId.value == voice.id && _previewPhase.value != PreviewPhase.IDLE) {
            stopPreview()
            return
        }
        previewJob?.cancel()
        app.playerEngine.stop()

        previewJob = viewModelScope.launch(Dispatchers.Default) {
            singleFlight.executeGuarded("global_preview_${voice.id}") {
                try {
                    _previewingVoiceId.value = voice.id
                    _previewPhase.value = PreviewPhase.LOADING
                    app.narrationCoordinator.beginPreview()

                    val pitch = settings.value.pitchForVoice(voice.id)
                    app.playerEngine.setPitchSemitones(pitch)

                    val cached = app.cacheManager.getCachedVoicePreview(voice.id)
                    if (cached != null) {
                        _previewPhase.value = PreviewPhase.PLAYING
                        app.playerEngine.playPcmChunk(
                            pcm16Bytes = cached,
                            segmentIndex = -1,
                            durationMs = (cached.size / 2 / 24).toLong()
                        )
                        return@executeGuarded
                    }

                    if (!app.ensureTtsInitialized()) {
                        _message.value = "Voice engine is still loading. Try again in a moment."
                        return@executeGuarded
                    }

                    val gen = app.ttsEngine.generate(
                        text = KokoroVoice.PREVIEW_SAMPLE_TEXT,
                        voice = voice,
                        speed = 1.0f,
                        wordTokens = emptyList()
                    ).getOrThrow()

                    app.cacheManager.putCachedVoicePreview(voice.id, gen.pcm16Bytes)
                    _previewPhase.value = PreviewPhase.PLAYING
                    app.playerEngine.playPcmChunk(
                        pcm16Bytes = gen.pcm16Bytes,
                        segmentIndex = -1,
                        durationMs = gen.durationMs
                    )
                } catch (_: CancellationException) {
                    // Normal cancel when user taps Stop or selects another preview
                } catch (e: Exception) {
                    Log.e("PhononTTS", "Global voice preview failed", e)
                    _message.value = "Preview failed: ${e.message}"
                } finally {
                    if (_previewingVoiceId.value == voice.id) {
                        _previewingVoiceId.value = null
                        _previewPhase.value = PreviewPhase.IDLE
                    }
                    app.narrationCoordinator.endPreview()
                }
            }
        }
    }

    override fun onCleared() {
        stopPreview()
        super.onCleared()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoicesScreen(
    viewModel: VoicesViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings by viewModel.settings.collectAsState()
    val previewingVoiceId by viewModel.previewingVoiceId.collectAsState()
    val previewPhase by viewModel.previewPhase.collectAsState()
    val message by viewModel.message.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    var focusedVoiceId by remember { mutableStateOf<String?>(null) }
    val selectedId = focusedVoiceId ?: settings.defaultVoiceId

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeMessage()
        }
    }

    DisposableEffect(Unit) {
        onDispose { viewModel.stopPreview() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Voices", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = {
                        viewModel.stopPreview()
                        onNavigateBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        VoiceManagementContent(
            selectedVoiceId = selectedId,
            defaultVoiceId = settings.defaultVoiceId,
            previewingVoiceId = previewingVoiceId,
            previewPhase = previewPhase,
            favouriteVoiceIds = settings.favouriteVoiceIds,
            recentVoiceIds = settings.recentVoiceIds,
            currentPitchSemitones = settings.pitchForVoice(selectedId),
            showHeaderTitle = false,
            onVoiceRowTap = { voice -> focusedVoiceId = voice.id },
            onSetDefaultVoice = { voice ->
                focusedVoiceId = voice.id
                viewModel.setDefaultVoice(voice)
            },
            onPreviewVoice = { voice -> viewModel.previewVoice(voice) },
            onToggleFavourite = { id -> viewModel.toggleFavourite(id) },
            onPitchChanged = { id, st -> viewModel.setVoicePitch(id, st) },
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
        )
    }
}
