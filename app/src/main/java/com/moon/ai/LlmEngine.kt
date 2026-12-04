package com.moon.ai

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Thin wrapper around the LiteRT-LM Kotlin API.
 *
 * API verified by downloading litertlm-android 0.19.1 and inspecting
 * its classes with javap: Conversation has blocking
 * sendMessage(String), callback sendMessageAsync(String,
 * MessageCallback), Flow sendMessageAsync(String), cancelProcess(),
 * and close(). This build deliberately uses the callback API and
 * accumulates the reply off the UI thread, then updates the chat UI
 * once with the full reply. That avoids the Flow streaming path and
 * avoids RecyclerView/DiffUtil work for every token.
 *
 * Stability choices for the user's ekv4096 Gemma 3 1B model:
 * - maxNumTokens matches the model's ekv4096 KV-cache size. The
 *   crash happened both with the runtime default and with 2048, so
 *   matching the model is more correct than undersizing it.
 * - CPU inference is fixed at two threads.
 * - No system instruction and no sampler config are supplied; the
 *   model/runtime defaults are used.
 * - Replies are capped at 384 output tokens.
 * - The native conversation is reset before estimated history plus
 *   the next prompt passes 3072 tokens, leaving headroom inside the
 *   4096-token window for the reply and template overhead. The
 *   visible UI message list is not changed by this reset.
 */
class LlmEngine(private val context: Context) {

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var estimatedContextTokens: Int = INITIAL_CONTEXT_TOKENS

    @Volatile
    private var modelName: String? = null

    @Volatile
    private var modelBytes: Long = 0L

    val isReady: Boolean get() = engine != null && conversation != null

    private fun buildConversationConfig() = ConversationConfig(
        // Minimal config on purpose: systemInstruction and
        // samplerConfig are omitted (null defaults in the AAR), so
        // the model/runtime defaults apply.
        maxOutputToken = MAX_OUTPUT_TOKENS
    )

    /** Loads the model. Slow (seconds) — always call off the main thread. */
    suspend fun initialize(modelPath: String) = withContext(Dispatchers.Default) {
        close()
        val modelFile = File(modelPath)
        modelName = modelFile.name
        modelBytes = try {
            modelFile.length()
        } catch (_: Throwable) {
            0L
        }
        GenerationLog.record(
            context = context,
            stage = "load_start",
            modelName = modelName,
            modelBytes = modelBytes
        )

        // Try with a vision backend first so multimodal models can
        // analyze attached images (API verified in the 0.19.1 AAR:
        // EngineConfig.visionBackend / maxNumImages). If this model
        // cannot initialize that way (e.g. text-only), fall back to
        // the exact previous text-only config.
        var newEngine = Engine(
            EngineConfig(
                modelPath = modelPath,
                backend = Backend.CPU(threadCount = CPU_THREAD_COUNT),
                visionBackend = Backend.CPU(threadCount = CPU_THREAD_COUNT),
                maxNumTokens = MAX_NUM_TOKENS,
                maxNumImages = 1,
                cacheDir = context.cacheDir.path
            )
        )
        try {
            try {
                newEngine.initialize()
            } catch (visionError: Throwable) {
                try {
                    newEngine.close()
                } catch (_: Throwable) {
                }
                newEngine = Engine(
                    EngineConfig(
                        modelPath = modelPath,
                        backend = Backend.CPU(threadCount = CPU_THREAD_COUNT),
                        maxNumTokens = MAX_NUM_TOKENS,
                        cacheDir = context.cacheDir.path
                    )
                )
                newEngine.initialize()
            }
            val newConversation = newEngine.createConversation(buildConversationConfig())
            // Publish only after both native objects exist. If either
            // step fails, the partially created engine is closed below
            // and isReady remains false.
            engine = newEngine
            conversation = newConversation
            estimatedContextTokens = INITIAL_CONTEXT_TOKENS
            GenerationLog.record(
                context = context,
                stage = "load_ready",
                modelName = modelName,
                modelBytes = modelBytes
            )
        } catch (t: Throwable) {
            engine = null
            conversation = null
            estimatedContextTokens = INITIAL_CONTEXT_TOKENS
            try {
                newEngine.close()
            } catch (_: Throwable) {
            }
            GenerationLog.record(
                context = context,
                stage = "load_error",
                modelName = modelName,
                modelBytes = modelBytes,
                errorType = t.javaClass.simpleName
            )
            throw t
        }
    }

    /**
     * Generates one full reply. Native callbacks accumulate text in
     * memory; the caller updates the UI once when this returns.
     */
    suspend fun send(prompt: String, imageJpeg: ByteArray? = null): String =
        withContext(Dispatchers.Default) {
        // An image occupies a few hundred vision tokens in context.
        val promptTokens = estimateTokens(prompt) +
            if (imageJpeg != null) IMAGE_TOKEN_ESTIMATE else 0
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
        GenerationLog.record(
            context = context,
            stage = "send_start",
            modelName = modelName,
            modelBytes = modelBytes,
            promptChars = prompt.length
        )

        suspendCancellableCoroutine { continuation ->
            val finished = AtomicBoolean(false)
            val reply = StringBuilder()
            var outputChunks = 0
            var replyChars = 0

            fun snapshot(): Pair<Int, Int> = synchronized(reply) {
                outputChunks to replyChars
            }

            fun fail(t: Throwable, stage: String) {
                if (!finished.compareAndSet(false, true)) return
                estimatedContextTokens = RESET_CONTEXT_TOKENS + 1
                val (chunks, chars) = snapshot()
                GenerationLog.record(
                    context = context,
                    stage = stage,
                    modelName = modelName,
                    modelBytes = modelBytes,
                    promptChars = prompt.length,
                    replyChars = chars,
                    outputChunks = chunks,
                    errorType = t.javaClass.simpleName
                )
                if (continuation.isActive) {
                    continuation.resumeWithException(t)
                }
            }

            continuation.invokeOnCancellation {
                if (finished.compareAndSet(false, true)) {
                    estimatedContextTokens = RESET_CONTEXT_TOKENS + 1
                    val (chunks, chars) = snapshot()
                    GenerationLog.record(
                        context = context,
                        stage = "send_cancelled",
                        modelName = modelName,
                        modelBytes = modelBytes,
                        promptChars = prompt.length,
                        replyChars = chars,
                        outputChunks = chunks
                    )
                }
                try {
                    conv.cancelProcess()
                } catch (_: Throwable) {
                }
            }

            val callback = object : MessageCallback {
                override fun onMessage(message: Message) {
                    val text = try {
                        message.contents.contents
                            .filterIsInstance<Content.Text>()
                            .joinToString("") { it.text }
                    } catch (t: Throwable) {
                        fail(t, "send_error")
                        return
                    }
                    if (text.isEmpty()) return

                    val chunks: Int
                    val chars: Int
                    synchronized(reply) {
                        reply.append(text)
                        outputChunks += 1
                        replyChars += text.length
                        chunks = outputChunks
                        chars = replyChars
                    }

                    when {
                        chunks == 1 -> GenerationLog.record(
                            context = context,
                            stage = "first_output",
                            modelName = modelName,
                            modelBytes = modelBytes,
                            promptChars = prompt.length,
                            replyChars = chars,
                            outputChunks = chunks
                        )
                        chunks % BREADCRUMB_EVERY_CHUNKS == 0 -> GenerationLog.record(
                            context = context,
                            stage = "output_progress",
                            modelName = modelName,
                            modelBytes = modelBytes,
                            promptChars = prompt.length,
                            replyChars = chars,
                            outputChunks = chunks
                        )
                    }
                }

                override fun onDone() {
                    if (!finished.compareAndSet(false, true)) return
                    val full: String
                    val chunks: Int
                    val chars: Int
                    synchronized(reply) {
                        full = reply.toString()
                        chunks = outputChunks
                        chars = replyChars
                    }
                    estimatedContextTokens += promptTokens +
                        estimateTokens(chars) +
                        TURN_OVERHEAD_TOKENS
                    GenerationLog.record(
                        context = context,
                        stage = "complete",
                        modelName = modelName,
                        modelBytes = modelBytes,
                        promptChars = prompt.length,
                        replyChars = chars,
                        outputChunks = chunks
                    )
                    if (continuation.isActive) {
                        continuation.resume(full)
                    }
                }

                override fun onError(t: Throwable) {
                    fail(t, "send_error")
                }
            }

            try {
                if (imageJpeg != null) {
                    // Verified 0.19.1 API: Contents.of(Content...),
                    // Content.ImageBytes(ByteArray), Content.Text,
                    // Conversation.sendMessageAsync(Contents, callback).
                    conv.sendMessageAsync(
                        Contents.of(Content.ImageBytes(imageJpeg), Content.Text(prompt)),
                        callback
                    )
                } else {
                    conv.sendMessageAsync(prompt, callback)
                }
            } catch (t: Throwable) {
                fail(t, "send_setup_error")
            }
        }
    }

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
        } catch (_: Throwable) {
        }
        if (currentEngine == null) return false
        return try {
            conversation = currentEngine.createConversation(buildConversationConfig())
            true
        } catch (_: Throwable) {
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
        modelName = null
        modelBytes = 0L
        try {
            oldConversation?.close()
        } catch (_: Throwable) {
        }
        try {
            oldEngine?.close()
        } catch (_: Throwable) {
        }
    }

    private fun estimateTokens(text: String): Int = estimateTokens(text.length)

    /**
     * Conservative token estimate: about two UTF-16 code units per
     * token. English is usually closer to four characters per token,
     * while Bengali and symbols can be denser, so this resets early
     * rather than late.
     */
    private fun estimateTokens(charCount: Int): Int = (charCount + 1) / 2

    private companion object {
        // Matches the user's Gemma3-1B-IT ekv4096 model KV cache.
        const val MAX_NUM_TOKENS = 4096
        const val MAX_OUTPUT_TOKENS = 384
        const val CPU_THREAD_COUNT = 2
        const val BREADCRUMB_EVERY_CHUNKS = 10

        // Approximate template cost in a fresh native conversation.
        // No system instruction is supplied in this build.
        const val INITIAL_CONTEXT_TOKENS = 16

        // Reset before estimated history + next prompt passes this.
        // With a 4096-token window and a 384-token output cap, this
        // leaves about 1024 tokens of headroom for the reply,
        // template markers, and estimation error.
        const val RESET_CONTEXT_TOKENS = 3072

        // Role/template markers for one completed user+model turn.
        const val TURN_OVERHEAD_TOKENS = 24

        // Rough vision-token cost of one attached image.
        const val IMAGE_TOKEN_ESTIMATE = 512
    }
}
