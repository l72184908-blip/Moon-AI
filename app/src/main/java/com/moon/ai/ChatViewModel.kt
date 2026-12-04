package com.moon.ai

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    enum class ModelStatus { NO_MODEL, ADDING, LOADING, READY }

    data class UiState(
        val status: ModelStatus = ModelStatus.NO_MODEL,
        val addProgress: Int = 0, // 0..100 while copying a picked model
        val errorMessage: String? = null,
        val isGenerating: Boolean = false
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val engine = LlmEngine(application)
    private var addJob: Job? = null
    private var loadJob: Job? = null

    // Settings can be opened while a reply is still generating. A
    // model change/delete noticed then must not close or reload the
    // native engine under the running decode; remember to refresh
    // as soon as generation finishes instead.
    private var refreshAfterGeneration = false

    // Likewise, a refresh noticed while a model is loading is
    // applied after that load finishes, rather than starting a
    // second concurrent native initialize/close cycle.
    private var refreshAfterLoad = false

    // Identifies the model file the engine has loaded (or tried to
    // load), so returning from Settings does not reload the same
    // model again — but a changed/deleted model is picked up.
    private var loadedModelKey: String? = null
    private var loadingModelKey: String? = null
    private var failedModelKey: String? = null

    init {
        refreshModelState()
    }

    private fun modelKey(file: File): String =
        "${file.absolutePath}|${file.length()}|${file.lastModified()}"

    /**
     * Re-checks the model file (called on start, on resume, and when
     * returning from Settings). Loads the model when one exists and
     * is not loaded yet; shows the Add model screen when none does.
     */
    fun refreshModelState() {
        if (_uiState.value.isGenerating) {
            refreshAfterGeneration = true
            return
        }
        val status = _uiState.value.status
        if (status == ModelStatus.ADDING) return
        if (status == ModelStatus.LOADING || loadJob?.isActive == true) {
            refreshAfterLoad = true
            return
        }
        val app = getApplication<Application>()
        val file = ModelManager.activeModelFile(app)
        if (file == null) {
            if (engine.isReady) engine.close()
            loadedModelKey = null
            loadingModelKey = null
            failedModelKey = null
            _uiState.update {
                it.copy(status = ModelStatus.NO_MODEL, addProgress = 0, errorMessage = null)
            }
            return
        }
        val key = modelKey(file)
        if (key == loadedModelKey && status == ModelStatus.READY) return
        if (key == loadingModelKey && status == ModelStatus.LOADING) return
        // This exact file already failed to load: stay on the Add
        // model screen instead of retrying on every resume.
        if (key == failedModelKey && status == ModelStatus.NO_MODEL) return
        loadEngine(file, deleteOnFailure = false)
    }

    /** Copies the picked .litertlm file in, then loads it. */
    fun addModel(uri: Uri) {
        val status = _uiState.value.status
        if (status == ModelStatus.ADDING || status == ModelStatus.LOADING) return
        if (_uiState.value.isGenerating) return
        val app = getApplication<Application>()
        _uiState.update {
            it.copy(status = ModelStatus.ADDING, addProgress = 0, errorMessage = null)
        }
        addJob = viewModelScope.launch {
            try {
                val file = ModelImporter.importModel(app, uri) { copied, total ->
                    val pct = if (total > 0) ((copied * 100) / total).toInt() else 0
                    _uiState.update { it.copy(addProgress = pct.coerceIn(0, 100)) }
                }
                _uiState.update { it.copy(addProgress = 100) }
                loadEngine(file, deleteOnFailure = true)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                // Stay on the Add model screen with a clear message.
                _uiState.update {
                    it.copy(
                        status = ModelStatus.NO_MODEL,
                        addProgress = 0,
                        errorMessage = e.message ?: "Could not add that model file."
                    )
                }
            }
        }
    }

    private fun loadEngine(file: File, deleteOnFailure: Boolean) {
        if (_uiState.value.isGenerating) {
            refreshAfterGeneration = true
            return
        }
        if (loadJob?.isActive == true) {
            refreshAfterLoad = true
            return
        }
        val app = getApplication<Application>()
        val key = modelKey(file)
        loadingModelKey = key
        _uiState.update {
            it.copy(status = ModelStatus.LOADING, addProgress = 0, errorMessage = null)
        }
        loadJob = viewModelScope.launch {
            var cancelled = false
            try {
                engine.initialize(file.absolutePath)
                loadedModelKey = key
                loadingModelKey = null
                failedModelKey = null
                _uiState.update { it.copy(status = ModelStatus.READY, errorMessage = null) }
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    cancelled = true
                    throw e
                }
                engine.close()
                loadedModelKey = null
                loadingModelKey = null
                failedModelKey = key
                if (deleteOnFailure) {
                    // A freshly added model that cannot load is removed
                    // again so the app returns to a clean Add model
                    // screen instead of keeping a broken file.
                    file.delete()
                    Prefs.clearActiveModelName(app)
                    failedModelKey = null
                }
                _uiState.update {
                    it.copy(
                        status = ModelStatus.NO_MODEL,
                        errorMessage = "Could not load this model. It may not be a " +
                            "supported .litertlm model for this phone. " +
                            "Add a different model file." +
                            (e.message?.let { detail -> " ($detail)" } ?: "")
                    )
                }
            } finally {
                loadJob = null
                if (refreshAfterLoad) {
                    refreshAfterLoad = false
                    if (!cancelled && shouldRefreshAfterLoad()) refreshModelState()
                }
            }
        }
    }

    /**
     * A refresh noticed during loading only needs to run if the
     * model file actually changed or was deleted meanwhile. Running
     * it unconditionally after a failed load would clear the error
     * message that explains why the model could not load.
     */
    private fun shouldRefreshAfterLoad(): Boolean {
        val app = getApplication<Application>()
        val file = ModelManager.activeModelFile(app)
        val status = _uiState.value.status
        if (file == null) return status == ModelStatus.READY
        val key = modelKey(file)
        return when (status) {
            ModelStatus.READY -> key != loadedModelKey
            ModelStatus.NO_MODEL -> key != failedModelKey
            else -> true
        }
    }

    fun send(prompt: String, image: Bitmap? = null, imageJpeg: ByteArray? = null) {
        val text = prompt.trim()
        if (text.isEmpty() && imageJpeg == null) return
        if (_uiState.value.status != ModelStatus.READY || _uiState.value.isGenerating) return
        // Image with no typed question still needs a text part for
        // most multimodal chat templates.
        val effectivePrompt = text.ifEmpty { "Describe this image." }

        _messages.update {
            it + ChatMessage(Role.USER, text, image = image) +
                ChatMessage(Role.MODEL, "", streaming = true)
        }
        _uiState.update { it.copy(isGenerating = true) }

        viewModelScope.launch {
            var cancelled = false
            try {
                // The engine accumulates native callback chunks off
                // the UI thread and returns one full reply. Updating
                // the RecyclerView once avoids per-token DiffUtil
                // work in the generation path.
                val full = engine.send(effectivePrompt, imageJpeg)
                val replyText = full.ifBlank {
                    "Sorry, something went wrong — please try again."
                }
                _messages.update { list ->
                    list.dropLast(1) + list.last().copy(text = replyText, streaming = false)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    cancelled = true
                    throw e
                }
                // A failed generation leaves the user message in the
                // native conversation with no assistant reply, so the
                // next send would fail the chat template's role
                // alternation check. Start a fresh native conversation
                // so the user can simply try again.
                try {
                    engine.newChat()
                } catch (_: Throwable) {
                }
                _messages.update { list ->
                    val fallback = "Sorry, something went wrong — please try again." +
                        (e.message?.let { detail -> " ($detail)" } ?: "")
                    list.dropLast(1) + list.last().copy(text = fallback, streaming = false)
                }
            } finally {
                _uiState.update { it.copy(isGenerating = false) }
                if (refreshAfterGeneration) {
                    refreshAfterGeneration = false
                    // Apply any model change/delete noticed in
                    // Settings while this reply was generating.
                    if (!cancelled) refreshModelState()
                }
            }
        }
    }

    fun clearChat() {
        if (_uiState.value.isGenerating) return
        engine.newChat()
        _messages.value = emptyList()
    }

    override fun onCleared() {
        val nativeBusy = _uiState.value.isGenerating ||
            _uiState.value.status == ModelStatus.LOADING ||
            loadJob?.isActive == true
        addJob?.cancel()
        loadJob?.cancel()
        // Do not close the native engine underneath a running decode
        // or initialize; that concurrent close is itself a crash
        // risk. In that rare teardown case the process is going away
        // and reclaims the native resources.
        if (!nativeBusy) engine.close()
        super.onCleared()
    }
}
