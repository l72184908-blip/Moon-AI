package com.moon.ai

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Thin wrapper around the LiteRT-LM Kotlin API (verified against the
 * litertlm-android 0.16.1 AAR with javap).
 *
 * Backend is CPU on purpose: it works on every phone, including the
 * user's MediaTek device. GPU is faster on some phones but fails on
 * others; CPU + XNNPACK is the safe default.
 *
 * Stability limits for a budget phone:
 * - maxNumTokens is capped at 2048 instead of using the model's
 *   maximum context/KV-cache size. This is still above the Gemma 3
 *   1B prefill signature sizes and is plenty for normal short chats.
 * - CPU inference is capped at four threads instead of letting the
 *   native runtime choose an unbounded/default thread pool.
 * - Replies are capped at 512 output tokens so one decode cannot run
 *   away and fill the context window.
 * - The native conversation is reset before the estimated history
 *   plus the next prompt passes 1024 tokens, leaving about half of
 *   the 2048-token window for the reply and template overhead. The
 *   visible UI message list is not changed by this reset.
 */
class LlmEngine(private val context: Context) {

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var estimatedContextTokens: Int = INITIAL_CONTEXT_TOKENS

    val isReady: Boolean get() = engine != null && conversation != null

    private fun buildConversationConfig() = ConversationConfig(
        systemInstruction = Contents.of(
            "You are Cortex, a helpful offline assistant. " +
                "Answer clearly and concisely."
        ),
        samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.7),
        maxOutputToken = MAX_OUTPUT_TOKENS
    )

    /** Loads the model. Slow (seconds) — always call off the main thread. */
    suspend fun initialize(modelPath: String) = withContext(Dispatchers.Default) {
        close()
        val config = EngineConfig(
            modelPath = modelPath,
            backend = Backend.CPU(threadCount = cpuThreadCount()),
            maxNumTokens = MAX_NUM_TOKENS,
            cacheDir = context.cacheDir.path
        )
        val newEngine = Engine(config)
        try {
            newEngine.initialize()
            val newConversation = newEngine.createConversation(buildConversationConfig())
            // Publish only after both native objects exist. If either
            // step fails, the partially created engine is closed below
            // and isReady remains false.
            engine = newEngine
            conversation = newConversation
            estimatedContextTokens = INITIAL_CONTEXT_TOKENS
        } catch (t: Throwable) {
            engine = null
            conversation = null
            estimatedContextTokens = INITIAL_CONTEXT_TOKENS
            try {
                newEngine.close()
            } catch (_: Exception) {
            }
            throw t
        }
    }

    /** Streams the reply as text chunks (one Flow emission per chunk). */
    fun sendStreaming(prompt: String): Flow<String> = flow {
        val promptTokens = estimateTokens(prompt)
        if (estimatedContextTokens > INITIAL_CONTEXT_TOKENS &&
            estimatedContextTokens + promptTokens > RESET_CONTEXT_TOKENS
        ) {
            // Keep the visible chat, but start a fresh native
            // conversation before the capped KV cache can overflow.
            if (!newChat()) {
                throw IllegalStateException("Engine is not initialized")
            }
        }

        val conv = conversation ?: throw IllegalStateException("Engine is not initialized")
        var replyChars = 0
        try {
            // Pass the extraContext map explicitly: there is also a
            // callback-based sendMessageAsync(String, MessageCallback, Map),
            // so a bare sendMessageAsync(prompt) is ambiguous. (String, Map)
            // selects the Flow overload. A Message carries Contents, whose
            // list holds Content.Text parts — join them for the chunk text.
            conv.sendMessageAsync(prompt, emptyMap<String, Any>()).collect { message ->
                val text = message.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (text.isNotEmpty()) {
                    replyChars += text.length
                    emit(text)
                }
            }
            estimatedContextTokens += promptTokens +
                estimateTokens(replyChars) +
                TURN_OVERHEAD_TOKENS
        } catch (t: Throwable) {
            // A failed/cancelled decode can leave partial native
            // history behind. Force the next send to reset first;
            // ChatViewModel also resets after a normal failure.
            estimatedContextTokens = RESET_CONTEXT_TOKENS + 1
            throw t
        }
    }.flowOn(Dispatchers.Default)

    /**
     * Starts a fresh conversation (clears the model's memory of the chat).
     * Returns false instead of throwing if the native conversation
     * cannot be recreated, so UI actions cannot crash the app.
     */
    fun newChat(): Boolean {
        val currentEngine = engine
        val oldConversation = conversation
        conversation = null
        estimatedContextTokens = INITIAL_CONTEXT_TOKENS
        try {
            oldConversation?.close()
        } catch (_: Exception) {
        }
        if (currentEngine == null) return false
        return try {
            conversation = currentEngine.createConversation(buildConversationConfig())
            true
        } catch (_: Exception) {
            conversation = null
            false
        }
    }

    fun close() {
        val oldConversation = conversation
        val oldEngine = engine
        // Unpublish first so no new caller can pick up objects that
        // are about to be closed.
        conversation = null
        engine = null
        estimatedContextTokens = INITIAL_CONTEXT_TOKENS
        try {
            oldConversation?.close()
        } catch (_: Exception) {
        }
        try {
            oldEngine?.close()
        } catch (_: Exception) {
        }
    }

    private fun cpuThreadCount(): Int =
        minOf(MAX_CPU_THREADS, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))

    private fun estimateTokens(text: String): Int = estimateTokens(text.length)

    /**
     * Conservative token estimate: about two UTF-16 code units per
     * token. English is usually closer to four characters per token,
     * while Bengali and symbols can be denser, so this resets early
     * rather than late.
     */
    private fun estimateTokens(charCount: Int): Int = (charCount + 1) / 2

    private companion object {
        const val MAX_NUM_TOKENS = 2048
        const val MAX_OUTPUT_TOKENS = 512
        const val MAX_CPU_THREADS = 4

        // Approximate system-instruction/template cost in a fresh
        // native conversation.
        const val INITIAL_CONTEXT_TOKENS = 32

        // Reset before estimated history + next prompt passes this.
        // With a 2048-token window and a 512-token output cap, this
        // leaves roughly 1024 tokens of headroom for the reply,
        // template markers, and estimation error.
        const val RESET_CONTEXT_TOKENS = 1024

        // Role/template markers for one completed user+model turn.
        const val TURN_OVERHEAD_TOKENS = 24
    }
}
