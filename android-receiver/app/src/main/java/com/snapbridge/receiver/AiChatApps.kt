package com.snapbridge.receiver

import android.content.Context

/** An AI chat app that can take a shared photo. */
data class AiChatApp(val name: String, val packageName: String)

/** AI chat apps that SnapBridge Receiver can open with a new photo attached. */
object AiChatApps {
    val ALL = listOf(
        AiChatApp("ChatGPT", "com.openai.chatgpt"),
        AiChatApp("Claude", "com.anthropic.claude"),
        AiChatApp("Gemini", "com.google.android.apps.bard"),
        AiChatApp("DeepSeek", "com.deepseek.chat"),
        AiChatApp("Perplexity", "ai.perplexity.app.android"),
        AiChatApp("Microsoft Copilot", "com.microsoft.copilot"),
        AiChatApp("Grok", "ai.x.grok"),
        AiChatApp("Meta AI", "com.facebook.stella")
    )

    fun isInstalled(context: Context, packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** The saved app when it is installed, else the first installed app in the list. */
    fun resolveTarget(context: Context, savedPackage: String?): AiChatApp? {
        val installed = ALL.filter { isInstalled(context, it.packageName) }
        if (!savedPackage.isNullOrEmpty()) {
            installed.firstOrNull { it.packageName == savedPackage }?.let { return it }
        }
        return installed.firstOrNull()
    }
}
