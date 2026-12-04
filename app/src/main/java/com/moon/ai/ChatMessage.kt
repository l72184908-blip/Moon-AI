package com.moon.ai

import android.graphics.Bitmap
import java.util.UUID

enum class Role { USER, MODEL }

data class ChatMessage(
    val role: Role,
    val text: String,
    val streaming: Boolean = false,
    // Attached image shown in the user bubble (already downscaled).
    val image: Bitmap? = null,
    val id: String = UUID.randomUUID().toString()
)
