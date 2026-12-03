package com.moon.ai

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var modelNameText: TextView
    private lateinit var modelStatusText: TextView
    private lateinit var lastGenerationText: TextView
    private lateinit var addModelButton: Button
    private lateinit var deleteModelButton: Button
    private lateinit var addProgress: ProgressBar
    private lateinit var addProgressText: TextView
    private var adding = false

    // Same picker flow as the main screen: pick a .litertlm file,
    // it is copied in and replaces the current model.
    private val modelPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) addModel(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        modelNameText = findViewById(R.id.modelNameText)
        modelStatusText = findViewById(R.id.modelStatusText)
        lastGenerationText = findViewById(R.id.lastGenerationText)
        addModelButton = findViewById(R.id.addModelButton)
        deleteModelButton = findViewById(R.id.deleteModelButton)
        addProgress = findViewById(R.id.addProgress)
        addProgressText = findViewById(R.id.addProgressText)

        addModelButton.setOnClickListener {
            modelPicker.launch(arrayOf("*/*"))
        }

        deleteModelButton.setOnClickListener {
            val file = ModelManager.activeModelFile(this)
            if (file == null) {
                Toast.makeText(this, R.string.no_model_added, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_MoonAI_Dialog)
                .setMessage(
                    getString(
                        R.string.delete_model_confirm,
                        file.name,
                        ModelManager.formatSize(file.length())
                    )
                )
                .setPositiveButton(R.string.delete) { _, _ ->
                    ModelManager.deleteAllModels(this)
                    Toast.makeText(this, R.string.model_deleted, Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    refreshStatus()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        refreshStatus()
    }

    private fun addModel(uri: android.net.Uri) {
        if (adding) return
        adding = true
        addModelButton.isEnabled = false
        deleteModelButton.isEnabled = false
        addProgress.visibility = View.VISIBLE
        addProgress.progress = 0
        addProgressText.visibility = View.VISIBLE
        addProgressText.text = getString(R.string.status_adding, 0)

        lifecycleScope.launch {
            try {
                ModelImporter.importModel(this@SettingsActivity, uri) { copied, total ->
                    val pct = if (total > 0) ((copied * 100) / total).toInt() else 0
                    runOnUiThread {
                        addProgress.progress = pct.coerceIn(0, 100)
                        addProgressText.text =
                            getString(R.string.status_adding, pct.coerceIn(0, 100))
                    }
                }
                Toast.makeText(
                    this@SettingsActivity, R.string.model_added, Toast.LENGTH_SHORT
                ).show()
                setResult(RESULT_OK)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Toast.makeText(
                    this@SettingsActivity,
                    e.message ?: "Could not add that model file.",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                adding = false
                addModelButton.isEnabled = true
                addProgress.visibility = View.GONE
                addProgressText.visibility = View.GONE
                refreshStatus()
            }
        }
    }

    private fun refreshStatus() {
        val file = ModelManager.activeModelFile(this)
        if (file == null) {
            modelNameText.text = getString(R.string.no_model_added)
            modelStatusText.text = getString(R.string.no_model_hint)
            deleteModelButton.isEnabled = false
        } else {
            modelNameText.text = file.name
            modelStatusText.text = getString(
                R.string.model_size_stored,
                ModelManager.formatSize(file.length())
            )
            deleteModelButton.isEnabled = !adding
        }

        val lastGeneration = GenerationLog.read(this)
        if (lastGeneration.isNullOrBlank()) {
            lastGenerationText.visibility = View.GONE
            lastGenerationText.text = ""
        } else {
            lastGenerationText.visibility = View.VISIBLE
            lastGenerationText.text = "Last generation\n$lastGeneration"
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
