package inc.`fun`.joyride.skydive

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.VoiceStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * AgentSession implementation backed by OpenRouter or any OpenAI-compatible Chat Completions API.
 * Supports spoken Q&A (SpeechRecognizer + expressive TextToSpeech) and Accessibility phone control.
 */
internal class OpenRouterSession(
    private val owner: SkydiveForeground,
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String,
    private val voiceStyle: VoiceStyle,
    private val task: String,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
) : AgentSession {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
    private val capturer = ScreenCapturer(owner, permission, size) {
        main.post { owner.end(null) }
    }
    private val history = mutableListOf<JSONObject>()
    private val pendingSpeech = AtomicReference<String?>(null)

    @Volatile private var closed = false
    @Volatile private var ttsReady = false
    @Volatile private var speaking = false
    @Volatile private var recording = false
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var loopJob: Job? = null

    override fun start() {
        try {
            capturer.start()
        } catch (e: Exception) {
            Log.e("RS7ride", "Screen capture init failed", e)
            main.post { owner.end("Could not start screen sharing.") }
            return
        }
        if (task.isEmpty()) {
            tts = TextToSpeech(owner) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.getDefault()
                    tts?.setPitch(voiceStyle.pitch)
                    tts?.setSpeechRate(voiceStyle.rate)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) { speaking = true }
                        override fun onDone(utteranceId: String?) {
                            speaking = false
                            if (!closed && recording) main.post { startListening() }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            speaking = false
                            if (!closed && recording) main.post { startListening() }
                        }
                    })
                    ttsReady = true
                }
            }
            main.post { initRecognizer() }
        }
        main.post { owner.connected(task.isEmpty()) }
        loopJob = scope.launch { runLoop() }
    }

    private fun initRecognizer() {
        val sr = when {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(owner) ->
                SpeechRecognizer.createOnDeviceSpeechRecognizer(owner)
            SpeechRecognizer.isRecognitionAvailable(owner) ->
                SpeechRecognizer.createSpeechRecognizer(owner)
            else -> {
                Log.w("RS7ride", "SpeechRecognizer unavailable on this device")
                MainActivity.update("Speech recognition unavailable")
                return
            }
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                Log.w("RS7ride", "SpeechRecognizer error: $error")
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT) {
                    runCatching { sr.cancel() }
                }
                if (!closed && recording && !speaking) {
                    main.postDelayed({ startListening() }, 600)
                }
            }
            override fun onResults(results: Bundle?) {
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!spoken.isNullOrBlank()) {
                    pendingSpeech.set(spoken)
                }
                if (!closed && recording && !speaking) {
                    main.postDelayed({ startListening() }, 400)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = sr
    }

    private fun startListening() {
        if (closed || !recording || speaking) return
        val sr = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        runCatching { sr.startListening(intent) }
            .onFailure { Log.w("RS7ride", "startListening failed", it) }
    }

    private suspend fun runLoop() {
        delay(500)
        while (scope.isActive && !closed) {
            val spokenPrompt = pendingSpeech.getAndSet(null)
            if (task.isBlank() && spokenPrompt == null) {
                delay(250)
                continue
            }

            val goal = spokenPrompt ?: task
            val maxSteps = if (task.isNotBlank()) 1 else 8
            for (step in 0 until maxSteps) {
                if (!scope.isActive || closed) break
                val jpeg = capturer.consumeLatestJpeg() ?: capturer.peekLatestJpeg()
                val w = capturer.width
                val h = capturer.height
                val epoch = owner.generation
                if (jpeg != null && epoch >= 0) {
                    owner.frame(epoch, SystemClock.elapsedRealtime(), w, h)
                }
                val ui = fetchUiSnapshot(w, h)

                val content = JSONArray().put(
                    JSONObject().put("type", "text").put("text", promptText(w, h, spokenPrompt, step, ui))
                )
                if (jpeg != null) {
                    val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                    content.put(
                        JSONObject().put("type", "image_url").put(
                            "image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")
                        )
                    )
                }

                val messages = JSONArray().put(systemMessage(w, h))
                history.takeLast(8).forEach { messages.put(it) }
                messages.put(JSONObject().put("role", "user").put("content", content))

                val reply = callCompletion(messages)
                if (reply == null || closed) {
                    delay(1200)
                    break
                }

                val choice = reply.optJSONArray("choices")?.optJSONObject(0)
                val assistantMsg = choice?.optJSONObject("message")
                if (assistantMsg == null) {
                    delay(1000)
                    break
                }

                val summaryText = if (assistantMsg.isNull("content")) "" else assistantMsg.optString("content", "")
                val toolCalls = assistantMsg.optJSONArray("tool_calls")
                val hasTools = toolCalls != null && toolCalls.length() > 0

                if (summaryText.isNotBlank()) {
                    if (step == 0) history.add(JSONObject().put("role", "user").put("content", goal))
                    history.add(JSONObject().put("role", "assistant").put("content", summaryText))
                    if (!hasTools) speak(summaryText)
                }

                if (!hasTools) break

                for (i in 0 until toolCalls!!.length()) {
                    val call = toolCalls.optJSONObject(i) ?: continue
                    val fn = call.optJSONObject("function") ?: continue
                    val name = fn.optString("name")
                    val args = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrElse { JSONObject() }
                    if (name == "finish") {
                        if (summaryText.isNotBlank()) speak(summaryText)
                        main.post { owner.end(null) }
                        return
                    }
                    if (name == "inspect_ui") {
                        val uiNow = fetchUiSnapshot(w, h)
                        history.add(JSONObject().put("role", "user").put("content", "Action inspect_ui() ->\n$uiNow"))
                        continue
                    }
                    val ok = dispatchAndAwait(name, args)
                    history.add(
                        JSONObject().put("role", "user")
                            .put("content", "Action $name($args) -> ${if (ok) "ok" else "failed"}")
                    )
                }

                if (pendingSpeech.get() != null) break
                delay(500)
            }
            delay(if (task.isNotBlank()) 1200 else 300)
        }
    }

    private suspend fun fetchUiSnapshot(w: Int, h: Int): String =
        suspendCancellableCoroutine { cont ->
            main.post {
                val ui = if (closed) "" else owner.uiSnapshot(w, h)
                if (cont.isActive) cont.resume(ui)
            }
        }

    private fun systemMessage(w: Int, h: Int): JSONObject = JSONObject()
        .put("role", "system")
        .put(
            "content",
            "You are RS7, an intelligent AI assistant on Android (${w}x${h} px). " +
                "${voiceStyle.promptHint} " +
                "You can answer reasoning, general knowledge, and conversation questions clearly AND control the phone. " +
                "To open any installed app (e.g. YouTube, WhatsApp, Chrome, Settings), ALWAYS call open_app(app_name). " +
                "Always check the UI element list and screenshot before acting. " +
                "Prefer click_text(text) for labeled buttons/icons, scroll(direction) to scroll, and type_text(text, submit=true) to search/submit. " +
                "Use tap(x, y), swipe, press_key(back/home/enter/spotlight), inspect_ui, or finish as needed. " +
                "Verify the updated screen after each action and keep spoken answers concise and natural."
        )

    private fun promptText(w: Int, h: Int, spoken: String?, step: Int, ui: String): String {
        val uiBlock = if (ui.isNotBlank()) "\nUI elements:\n$ui" else ""
        return when {
            !spoken.isNullOrBlank() && step == 0 ->
                "Screen ${w}x${h}. User said: \"$spoken\". Answer verbally or use tools if phone control is needed.$uiBlock"
            !spoken.isNullOrBlank() ->
                "Screen ${w}x${h}. Continue fulfilling: \"$spoken\". Verify the updated screen and either take the next tool action or give the final spoken reply.$uiBlock"
            task.isNotBlank() -> "Screen ${w}x${h}. Task: $task. Decide the next action.$uiBlock"
            else -> "Screen ${w}x${h}. Observe the screen and assist.$uiBlock"
        }
    }

    private fun callCompletion(messages: JSONArray): JSONObject? {
        val endpoint = "${baseUrl.trimEnd('/')}/chat/completions"
        val bodyJson = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("tools", toolDefinitions())
            .put("max_tokens", 350)
        val req = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .addHeader("X-Title", "RS7ride")
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    Log.w("RS7ride", "API HTTP ${resp.code}: $err")
                    if (resp.code == 401 || resp.code == 403) {
                        main.post { owner.end("API key rejected (${resp.code})") }
                    } else {
                        val apiMsg = runCatching {
                            JSONObject(err).optJSONObject("error")?.optString("message").orEmpty()
                        }.getOrDefault("")
                        val notice = if (apiMsg.isNotBlank()) "API ${resp.code}: $apiMsg" else "API error (${resp.code})"
                        main.post { MainActivity.update(notice) }
                        if (task.isEmpty()) speak("Sorry, API error ${resp.code}")
                    }
                    return null
                }
                val text = resp.body?.string() ?: return null
                JSONObject(text)
            }
        } catch (e: Exception) {
            Log.w("RS7ride", "API request failed: ${e.message}")
            main.post { MainActivity.update("Network error: ${e.message ?: "request failed"}") }
            null
        }
    }

    private fun toolDefinitions(): JSONArray = JSONArray()
        .put(tool("open_app", "Open an installed Android app by name (e.g. YouTube, WhatsApp, Chrome).", mapOf("app_name" to "string"), listOf("app_name")))
        .put(tool("inspect_ui", "Inspect visible UI elements (buttons, inputs, labels) and their (x, y) coordinates.", emptyMap(), emptyList()))
        .put(tool("click_text", "Tap a visible UI element matching the given text or label.", mapOf("text" to "string"), listOf("text")))
        .put(tool("tap", "Tap at screen coordinates (x, y).", mapOf("x" to "integer", "y" to "integer"), listOf("x", "y")))
        .put(tool("scroll", "Scroll the screen: 'up', 'down', 'left', or 'right'.", mapOf("direction" to "string"), listOf("direction")))
        .put(tool(
            "swipe", "Swipe from (from_x, from_y) to (to_x, to_y).",
            mapOf("from_x" to "integer", "from_y" to "integer", "to_x" to "integer", "to_y" to "integer"),
            listOf("from_x", "from_y", "to_x", "to_y")
        ))
        .put(tool(
            "type_text", "Type text into the focused or visible input field. Set submit=true to press Enter/Search.",
            mapOf("text" to "string", "submit" to "boolean"), listOf("text")
        ))
        .put(tool("press_key", "Press 'back', 'home', 'enter', or 'spotlight'.", mapOf("key" to "string"), listOf("key")))
        .put(tool("finish", "Call when the task is complete.", emptyMap(), emptyList()))

    private fun tool(name: String, desc: String, props: Map<String, String>, required: List<String>): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, t) -> properties.put(k, JSONObject().put("type", t)) }
        return JSONObject()
            .put("type", "function")
            .put(
                "function", JSONObject()
                    .put("name", name)
                    .put("description", desc)
                    .put(
                        "parameters", JSONObject()
                            .put("type", "object")
                            .put("properties", properties)
                            .put("required", JSONArray(required))
                    )
            )
    }

    private suspend fun dispatchAndAwait(name: String, args: JSONObject): Boolean =
        suspendCancellableCoroutine { cont ->
            main.post {
                if (closed) {
                    if (cont.isActive) cont.resume(false)
                    return@post
                }
                owner.observe()
                val epoch = owner.generation
                if (epoch >= 0) {
                    owner.frame(epoch, SystemClock.elapsedRealtime(), capturer.width, capturer.height)
                }
                val method = when (name) {
                    "tap" -> "click"
                    "swipe" -> "drag"
                    else -> name
                }
                val params = JSONObject(args.toString()).put("input_window", epoch)
                owner.dispatch(method, params) { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
            }
        }

    private fun speak(text: String) {
        if (!ttsReady || closed) return
        main.post {
            runCatching { recognizer?.stopListening() }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "rs7ride-tts")
        }
    }

    override fun setRecording(enabled: Boolean, applied: () -> Unit) {
        recording = enabled
        main.post {
            if (enabled) {
                if (recognizer == null) initRecognizer()
                if (recognizer != null) {
                    startListening()
                    applied()
                } else {
                    MainActivity.update("Speech recognition unavailable")
                }
            } else {
                runCatching { recognizer?.stopListening() }
                applied()
            }
        }
    }

    override fun resize(next: Pair<Int, Int>) {
        size = next
        capturer.resize(next)
    }

    override fun interrupt() {
        speaking = false
        main.post { tts?.stop() }
    }

    override fun close() {
        if (closed) return
        closed = true
        recording = false
        loopJob?.cancel()
        capturer.close()
        main.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        scope.cancel()
        client.dispatcher.executorService.shutdown()
    }
}
