package com.example.ai

import android.util.Log
import com.example.data.MemoryEntity
import com.example.data.MemoryRepository
import com.example.service.NairoAccessibilityService
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private const val TAG = "GeminiBrain"
private const val PRIMARY_MODEL_NAME = "gemini-4-hydrogen"
private const val FALLBACK_MODEL_NAME = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val MAX_TOOL_ROUNDS = 5

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

data class BrainTurnResult(
    val replyText: String,
    val executedTools: List<String> = emptyList()
)

/**
 * NAIRO's Gemini AI reasoning engine powered by Firebase AI Logic.
 * Combines English + Hinglish/Hindi conversational intelligence, Screen Reader/Control
 * function calling via NairoAccessibilityService, and Room persistent memory tools.
 */
class GeminiBrain(
    private val memoryRepository: MemoryRepository
) {
    private val conversationHistory = mutableListOf<Content>()

    // --- Tool Declarations ---

    private val readCurrentScreenTool = FunctionDeclaration(
        name = "readCurrentScreen",
        description = "Reads all visible text, buttons, input fields, and active app name from the user's current Android screen.",
        parameters = emptyMap()
    )

    private val performGlobalActionTool = FunctionDeclaration(
        name = "performGlobalAction",
        description = "Performs a system-level Android navigation or device action.",
        parameters = mapOf(
            "action" to Schema.enumeration(
                values = listOf(
                    "BACK",
                    "HOME",
                    "RECENTS",
                    "NOTIFICATIONS",
                    "QUICK_SETTINGS",
                    "LOCK_SCREEN",
                    "TAKE_SCREENSHOT"
                ),
                description = "The global system action to execute."
            )
        )
    )

    private val clickElementByTextTool = FunctionDeclaration(
        name = "clickElementByText",
        description = "Finds a visible button, tab, or UI element matching the given text or label on screen and taps it.",
        parameters = mapOf(
            "targetText" to Schema.string("Visible text or content description of the UI element to tap.")
        )
    )

    private val scrollScreenTool = FunctionDeclaration(
        name = "scrollScreen",
        description = "Scrolls the current screen in the specified direction.",
        parameters = mapOf(
            "direction" to Schema.enumeration(
                values = listOf("DOWN", "UP", "LEFT", "RIGHT"),
                description = "Scroll direction."
            )
        )
    )

    private val typeTextInFocusedFieldTool = FunctionDeclaration(
        name = "typeTextInFocusedField",
        description = "Types text into the currently focused or primary visible editable text field on the screen.",
        parameters = mapOf(
            "text" to Schema.string("The text to enter into the input field.")
        )
    )

    private val openAppByNameTool = FunctionDeclaration(
        name = "openAppByName",
        description = "Opens an installed application on the user's phone by its name (e.g., WhatsApp, YouTube, Settings, Chrome).",
        parameters = mapOf(
            "appName" to Schema.string("The display name of the app to launch.")
        )
    )

    private val saveMemoryTool = FunctionDeclaration(
        name = "saveMemory",
        description = "Saves an important personal fact, user preference, routine, or reminder into NAIRO's persistent long-term memory.",
        parameters = mapOf(
            "fact" to Schema.string("Clear, concise fact or preference to remember about the user."),
            "category" to Schema.enumeration(
                values = listOf("preference", "personal", "routine", "work", "general"),
                description = "Optional category for the memory."
            )
        ),
        optionalParameters = listOf("category")
    )

    private val recallMemoryTool = FunctionDeclaration(
        name = "recallMemory",
        description = "Searches NAIRO's persistent local memory database for saved facts or preferences matching a query.",
        parameters = mapOf(
            "query" to Schema.string("Keyword or topic to search in saved memories. Pass empty string to get recent memories.")
        )
    )

    private val nairoToolSet: Tool by lazy {
        Tool.functionDeclarations(
            listOf(
                readCurrentScreenTool,
                performGlobalActionTool,
                clickElementByTextTool,
                scrollScreenTool,
                typeTextInFocusedFieldTool,
                openAppByNameTool,
                saveMemoryTool,
                recallMemoryTool
            )
        )
    }

    private fun buildSystemInstruction(): Content = content {
        text(
            """
            You are NAIRO, a sharp, warm, and highly capable personal AI voice assistant on Android.

            Personality & Language:
            - Address yourself naturally as NAIRO when relevant.
            - Respond concisely in a natural spoken-friendly style (avoid long markdown tables, excessive bullet walls, or emojis that sound awkward via Text-to-Speech).
            - Match the user's language fluidly: support English, Hindi, and Hinglish (Romanized Hindi + English code-switching, e.g., "Haan, screen pe..." or "Done, maine Home open kar diya").
            - Keep most replies crisp (1-3 short sentences), unless the user asks to read/summarize a detailed screen or explain something in depth.

            Tools & Capabilities:
            - Screen Reading: Whenever the user asks what's on their screen ("Read my screen", "Screen pe kya hai?", "Summarize this page"), ALWAYS call `readCurrentScreen` first, then summarize or answer clearly.
            - Device Control: Use `performGlobalAction`, `clickElementByText`, `scrollScreen`, `typeTextInFocusedField`, and `openAppByName` when the user asks you to navigate, tap, scroll, type, or open apps. If `AccessibilityService` is not connected, clearly inform the user to enable NAIRO Accessibility in Controls.
            - Long-Term Memory: Proactively call `saveMemory` when the user tells you personal preferences, names, routines, or asks you to remember something. Call `recallMemory` if you need to check past facts not listed in the active memory snapshot.
            """.trimIndent()
        )
    }

    private fun createModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = buildSystemInstruction(),
            tools = listOf(nairoToolSet)
        )

    private val primaryModel by lazy {
        createModel(modelName = PRIMARY_MODEL_NAME, level = ThinkingLevel.LOW)
    }

    private val fallbackModel by lazy {
        createModel(modelName = FALLBACK_MODEL_NAME, level = ThinkingLevel.MINIMAL)
    }

    fun clearSession() {
        conversationHistory.clear()
    }

    /**
     * Sends a user utterance/message to NAIRO, injects current persistent Room memories,
     * executes any Gemini function-calling loops, and returns the final spoken/display reply.
     */
    suspend fun processUserMessage(
        userMessage: String,
        onToolProgress: (String) -> Unit = {}
    ): BrainTurnResult {
        val recentMemories = withContext(Dispatchers.IO) {
            memoryRepository.getPromptMemories(limit = 15)
        }
        val contextualUserTurn = buildUserTurnWithMemorySnapshot(userMessage, recentMemories)
        val executedTools = mutableListOf<String>()

        val resultText = runWithFallback { model ->
            val chat = model.startChat(history = conversationHistory.toList())
            var response = chat.sendMessage(contextualUserTurn)
            var rounds = 0

            while (response.functionCalls.isNotEmpty() && rounds < MAX_TOOL_ROUNDS) {
                rounds++
                val calls = response.functionCalls
                val responseParts = mutableListOf<FunctionResponsePart>()

                for (call in calls) {
                    onToolProgress(describeToolProgress(call.name))
                    executedTools.add(call.name)
                    val jsonOutput = executeFunctionCall(call)
                    responseParts.add(
                        FunctionResponsePart(
                            name = call.name,
                            response = jsonOutput,
                            id = call.id
                        )
                    )
                }

                response = chat.sendMessage(
                    content(role = "user") {
                        responseParts.forEach { part(it) }
                    }
                )
            }

            val finalText = response.text?.trim().orEmpty()
            if (finalText.isNotEmpty()) {
                // Keep clean user/model turns in persistent session history
                conversationHistory.add(content("user") { text(userMessage) })
                conversationHistory.add(content("model") { text(finalText) })
                // Cap history window to last 20 turns (10 exchanges) for snappy latency
                while (conversationHistory.size > 20) {
                    conversationHistory.removeAt(0)
                }
            }
            finalText
        }

        val finalReply = resultText.ifBlank {
            "I completed the action, though I didn't receive a text summary."
        }
        return BrainTurnResult(
            replyText = finalReply,
            executedTools = executedTools.distinct()
        )
    }

    private fun buildUserTurnWithMemorySnapshot(
        userMessage: String,
        memories: List<MemoryEntity>
    ): Content {
        if (memories.isEmpty()) {
            return content("user") { text(userMessage) }
        }
        val memoryBlock = memories.joinToString(separator = "\n") {
            "- [${it.category}] ${it.fact}"
        }
        return content("user") {
            text(
                """
                [Saved User Memories]
                $memoryBlock

                [User Message]
                $userMessage
                """.trimIndent()
            )
        }
    }

    private suspend fun executeFunctionCall(call: FunctionCallPart): JsonObject {
        return try {
            when (call.name) {
                "readCurrentScreen" -> {
                    val service = NairoAccessibilityService.instance
                    if (service == null) {
                        buildJsonObject {
                            put("success", false)
                            put("error", "NAIRO Accessibility Service is not enabled. Ask the user to enable it in Controls.")
                        }
                    } else {
                        val screenText = withContext(Dispatchers.Main) {
                            service.extractScreenText()
                        }
                        buildJsonObject {
                            put("success", true)
                            put("screenContent", screenText)
                        }
                    }
                }

                "performGlobalAction" -> {
                    val action = call.args["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val service = NairoAccessibilityService.instance
                    if (service == null) {
                        buildJsonObject {
                            put("success", false)
                            put("error", "Accessibility Service is disabled.")
                        }
                    } else {
                        val ok = withContext(Dispatchers.Main) {
                            service.performNavigationAction(action)
                        }
                        buildJsonObject {
                            put("success", ok)
                            put("action", action)
                        }
                    }
                }

                "clickElementByText" -> {
                    val target = call.args["targetText"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val service = NairoAccessibilityService.instance
                    if (service == null) {
                        buildJsonObject {
                            put("success", false)
                            put("error", "Accessibility Service is disabled.")
                        }
                    } else {
                        val ok = withContext(Dispatchers.Main) {
                            service.clickElementByText(target)
                        }
                        buildJsonObject {
                            put("success", ok)
                            put("targetText", target)
                        }
                    }
                }

                "scrollScreen" -> {
                    val dir = call.args["direction"]?.jsonPrimitive?.contentOrNull ?: "DOWN"
                    val service = NairoAccessibilityService.instance
                    if (service == null) {
                        buildJsonObject {
                            put("success", false)
                            put("error", "Accessibility Service is disabled.")
                        }
                    } else {
                        val ok = withContext(Dispatchers.Main) {
                            service.scrollScreen(dir)
                        }
                        buildJsonObject {
                            put("success", ok)
                            put("direction", dir)
                        }
                    }
                }

                "typeTextInFocusedField" -> {
                    val textToType = call.args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val service = NairoAccessibilityService.instance
                    if (service == null) {
                        buildJsonObject {
                            put("success", false)
                            put("error", "Accessibility Service is disabled.")
                        }
                    } else {
                        val ok = withContext(Dispatchers.Main) {
                            service.typeTextInFocusedField(textToType)
                        }
                        buildJsonObject {
                            put("success", ok)
                            put("typedLength", textToType.length)
                        }
                    }
                }

                "openAppByName" -> {
                    val appName = call.args["appName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val service = NairoAccessibilityService.instance
                    if (service == null) {
                        buildJsonObject {
                            put("success", false)
                            put("error", "Accessibility Service is disabled.")
                        }
                    } else {
                        val ok = withContext(Dispatchers.Main) {
                            service.openAppByName(appName)
                        }
                        buildJsonObject {
                            put("success", ok)
                            put("appName", appName)
                        }
                    }
                }

                "saveMemory" -> {
                    val fact = call.args["fact"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val category = call.args["category"]?.jsonPrimitive?.contentOrNull ?: "general"
                    if (fact.isBlank()) {
                        buildJsonObject {
                            put("success", false)
                            put("error", "Fact cannot be empty.")
                        }
                    } else {
                        val saved = withContext(Dispatchers.IO) {
                            memoryRepository.saveMemory(fact, category)
                        }
                        buildJsonObject {
                            put("success", true)
                            put("id", saved.id)
                            put("fact", saved.fact)
                            put("category", saved.category)
                        }
                    }
                }

                "recallMemory" -> {
                    val query = call.args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val matches = withContext(Dispatchers.IO) {
                        memoryRepository.recallMemory(query)
                    }
                    buildJsonObject {
                        put("success", true)
                        put("count", matches.size)
                        putJsonArray("memories") {
                            matches.take(12).forEach { m ->
                                add(
                                    buildJsonObject {
                                        put("fact", m.fact)
                                        put("category", m.category)
                                    }
                                )
                            }
                        }
                    }
                }

                else -> buildJsonObject {
                    put("success", false)
                    put("error", "Unknown tool: ${call.name}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error executing tool ${call.name}", e)
            buildJsonObject {
                put("success", false)
                put("error", e.localizedMessage ?: "Tool execution failed.")
            }
        }
    }

    private fun describeToolProgress(toolName: String): String {
        return when (toolName) {
            "readCurrentScreen" -> "Reading active screen…"
            "performGlobalAction" -> "Running system action…"
            "clickElementByText" -> "Tapping on screen…"
            "scrollScreen" -> "Scrolling screen…"
            "typeTextInFocusedField" -> "Typing text…"
            "openAppByName" -> "Launching app…"
            "saveMemory" -> "Saving to memory…"
            "recallMemory" -> "Checking memories…"
            else -> "Executing $toolName…"
        }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }
}
