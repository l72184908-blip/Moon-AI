package com.moon.ai

import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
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
import kotlinx.coroutines.launch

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.clearLegacyToken(this)
        setContentView(R.layout.activity_main)
        setSupportActionBar(findViewById(R.id.toolbar))

        chatList = findViewById(R.id.chatList)
        inputRow = findViewById(R.id.inputRow)
        inputText = findViewById(R.id.inputText)
        sendButton = findViewById(R.id.sendButton)
        statusText = findViewById(R.id.statusText)
        addProgress = findViewById(R.id.addProgress)
        addModelPanel = findViewById(R.id.addModelPanel)
        addModelButton = findViewById(R.id.addModelButton)
        addModelError = findViewById(R.id.addModelError)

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
                        val atBottom = isAtBottom()
                        adapter.submitList(messages.toList()) {
                            if (atBottom || messages.isNotEmpty()) {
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

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_clear -> {
                viewModel.clearChat()
                true
            }
            R.id.action_settings -> {
                settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun isAtBottom(): Boolean {
        val manager = chatList.layoutManager as? LinearLayoutManager ?: return true
        val lastVisible = manager.findLastCompletelyVisibleItemPosition()
        return lastVisible == adapter.itemCount - 1 || adapter.itemCount == 0
    }

    private fun trySend() {
        val text = inputText.text.toString()
        if (text.isBlank()) return
        if (viewModel.uiState.value.status != ChatViewModel.ModelStatus.READY) {
            Toast.makeText(this, R.string.model_missing, Toast.LENGTH_SHORT).show()
            return
        }
        inputText.text.clear()
        viewModel.send(text)
    }

    private fun renderState(state: ChatViewModel.UiState) {
        val ready = state.status == ChatViewModel.ModelStatus.READY
        val adding = state.status == ChatViewModel.ModelStatus.ADDING
        val noModel = state.status == ChatViewModel.ModelStatus.NO_MODEL

        // The chat input only exists once a model is loaded.
        inputRow.visibility = if (ready) View.VISIBLE else View.GONE
        inputText.isEnabled = ready && !state.isGenerating
        sendButton.isEnabled = ready && !state.isGenerating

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
