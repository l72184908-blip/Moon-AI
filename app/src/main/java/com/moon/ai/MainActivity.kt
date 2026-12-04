package com.moon.ai

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.PopupMenu
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val viewModel: ChatViewModel by viewModels()
    private lateinit var adapter: ChatAdapter
    private lateinit var chatList: RecyclerView
    private lateinit var inputRow: View
    private lateinit var inputText: EditText
    private lateinit var sendButton: Button
    private lateinit var statusText: TextView
    private lateinit var addProgress: ProgressBar
    private lateinit var addModelPanel: View
    private lateinit var addModelButton: Button
    private lateinit var addModelError: TextView
    private lateinit var attachButton: Button
    private lateinit var previewRow: View
    private lateinit var previewImage: ImageView

    // Image waiting to be sent with the next message.
    private var pendingImage: Bitmap? = null
    private var pendingImageJpeg: ByteArray? = null

    private val settingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) viewModel.refreshModelState()
        }

    // The phone's file picker. Type */* on purpose: .litertlm has no
    // registered MIME type, so the file is validated by name instead.
    private val modelPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) viewModel.addModel(uri)
        }

    // Image picker for analysis. GetContent needs no storage
    // permission; the picked image is downscaled before use.
    private val imagePicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) loadPendingImage(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.clearLegacyToken(this)
        setContentView(R.layout.activity_main)

        chatList = findViewById(R.id.chatList)
        inputRow = findViewById(R.id.inputRow)
        inputText = findViewById(R.id.inputText)
        sendButton = findViewById(R.id.sendButton)
        statusText = findViewById(R.id.statusText)
        addProgress = findViewById(R.id.addProgress)
        addModelPanel = findViewById(R.id.addModelPanel)
        addModelButton = findViewById(R.id.addModelButton)
        addModelError = findViewById(R.id.addModelError)
        attachButton = findViewById(R.id.attachButton)
        previewRow = findViewById(R.id.previewRow)
        previewImage = findViewById(R.id.previewImage)

        findViewById<View>(R.id.menuButton).setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.menuInflater.inflate(R.menu.main_menu, popup.menu)
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_clear -> {
                        viewModel.clearChat()
                        true
                    }
                    R.id.action_settings -> {
                        settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
        attachButton.setOnClickListener { imagePicker.launch("image/*") }
        findViewById<View>(R.id.removeImageButton).setOnClickListener {
            clearPendingImage()
        }

        adapter = ChatAdapter()
        chatList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = false }
        chatList.adapter = adapter

        sendButton.setOnClickListener { trySend() }
        inputText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                trySend()
                true
            } else {
                false
            }
        }
        addModelButton.setOnClickListener {
            modelPicker.launch(arrayOf("*/*"))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.messages.collect { messages ->
                        adapter.submitList(messages.toList()) {
                            if (messages.isNotEmpty()) {
                                chatList.scrollToPosition(messages.size - 1)
                            }
                        }
                    }
                }
                launch {
                    viewModel.uiState.collect { state -> renderState(state) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshModelState()
    }

    private fun trySend() {
        val text = inputText.text.toString()
        if (text.isBlank() && pendingImageJpeg == null) return
        if (viewModel.uiState.value.status != ChatViewModel.ModelStatus.READY) {
            Toast.makeText(this, R.string.model_missing, Toast.LENGTH_SHORT).show()
            return
        }
        val image = pendingImage
        val imageJpeg = pendingImageJpeg
        inputText.text.clear()
        clearPendingImage()
        viewModel.send(text, image, imageJpeg)
    }

    private fun clearPendingImage() {
        pendingImage = null
        pendingImageJpeg = null
        previewImage.setImageBitmap(null)
        previewRow.visibility = View.GONE
    }

    /**
     * Decodes the picked image downscaled to at most 1024px on the
     * long side (EXIF rotation applied) and JPEG-compresses it, so
     * a huge photo cannot OOM the app or the model.
     */
    private fun loadPendingImage(uri: Uri) {
        lifecycleScope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching { decodeDownscaled(uri) }.getOrNull()
            }
            if (prepared == null) {
                Toast.makeText(this@MainActivity, R.string.image_load_failed, Toast.LENGTH_SHORT)
                    .show()
                return@launch
            }
            pendingImage = prepared.first
            pendingImageJpeg = prepared.second
            previewImage.setImageBitmap(prepared.first)
            previewRow.visibility = View.VISIBLE
        }
    }

    private fun decodeDownscaled(uri: Uri): Pair<Bitmap, ByteArray> {
        val resolver = contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "not an image" }

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_IMAGE_DIMENSION) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        var bitmap = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: error("could not decode image")

        // Apply EXIF rotation so sideways photos analyze correctly.
        val rotation = resolver.openInputStream(uri)?.use { input ->
            when (ExifInterface(input).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
        if (rotation != 0f) {
            val matrix = Matrix().apply { postRotate(rotation) }
            bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }

        val longSide = maxOf(bitmap.width, bitmap.height)
        if (longSide > MAX_IMAGE_DIMENSION) {
            val scale = MAX_IMAGE_DIMENSION.toFloat() / longSide
            bitmap = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return bitmap to out.toByteArray()
    }

    private companion object {
        const val MAX_IMAGE_DIMENSION = 1024
    }

    private fun renderState(state: ChatViewModel.UiState) {
        val ready = state.status == ChatViewModel.ModelStatus.READY
        val adding = state.status == ChatViewModel.ModelStatus.ADDING
        val noModel = state.status == ChatViewModel.ModelStatus.NO_MODEL

        // The chat input only exists once a model is loaded.
        inputRow.visibility = if (ready) View.VISIBLE else View.GONE
        inputText.isEnabled = ready && !state.isGenerating
        sendButton.isEnabled = ready && !state.isGenerating
        attachButton.isEnabled = ready && !state.isGenerating

        // Big centered Add model button until a model is in place.
        addModelPanel.visibility = if (noModel || adding) View.VISIBLE else View.GONE
        chatList.visibility = if (noModel || adding) View.GONE else View.VISIBLE
        addModelButton.isEnabled = !adding
        addModelButton.text =
            if (adding) getString(R.string.adding_model, state.addProgress)
            else getString(R.string.add_model)
        addProgress.visibility = if (adding) View.VISIBLE else View.GONE
        addProgress.progress = state.addProgress

        val error = state.errorMessage
        addModelError.visibility =
            if (noModel && !error.isNullOrBlank()) View.VISIBLE else View.GONE
        addModelError.text = error ?: ""

        statusText.text = when (state.status) {
            ChatViewModel.ModelStatus.NO_MODEL -> getString(R.string.status_no_model)
            ChatViewModel.ModelStatus.ADDING ->
                getString(R.string.status_adding, state.addProgress)
            ChatViewModel.ModelStatus.LOADING -> getString(R.string.status_loading)
            ChatViewModel.ModelStatus.READY -> getString(R.string.status_ready)
        }
    }
}
