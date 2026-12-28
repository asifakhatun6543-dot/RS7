package inc.`fun`.joyride.skydive

import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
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
import kotlin.coroutines.resume
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * AgentSession implementation backed by Google's Gemini Multimodal Live API over WebSocket.
 * Streams JPEG screen frames and 16kHz PCM mic audio, plays 24kHz PCM audio replies,
 * and maps Gemini function calls to RS7ride Accessibility gestures.
 */
internal class GeminiLiveSession(
    private val owner: SkydiveForeground,
    private val apiKey: String,
    private val model: String,
    private val voiceStyle: VoiceStyle,
    private val task: String,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
) : AgentSession {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val capturer = ScreenCapturer(owner, permission, size) {
        main.post { owner.end(null) }
    }

    @Volatile private var ws: WebSocket? = null
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var recording = false

    @Volatile private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var audioJob: Job? = null
    private var frameJob: Job? = null

    override fun start() {
        try {
            capturer.start()
        } catch (e: Exception) {
            Log.e("RS7ride", "Gemini screen capture init failed", e)
            main.post { owner.end("Could not start screen sharing.") }
            return
        }
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendSetup(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w("RS7ride", "Gemini Live WebSocket failure: ${t.message}")
                if (!closed) main.post { owner.end("Gemini connection failed: ${t.message ?: response?.code}") }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.w("RS7ride", "Gemini Live closing ($code): $reason")
                if (!closed && !ready) {
                    main.post { owner.end("Gemini rejected connection ($code): ${reason.ifBlank { "Check API key or model" }}") }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed) {
                    val msg = if (!ready) "Gemini closed ($code): ${reason.ifBlank { "Check API key or model" }}" else reason.ifBlank { null }
                    main.post { owner.end(msg) }
                }
            }
        })
    }

    private fun sendSetup(webSocket: WebSocket) {
        val voice = task.isEmpty()
        val setup = JSONObject().put(
            "setup", JSONObject()
                .put("model", if (model.startsWith("models/")) model else "models/$model")
                .put("generationConfig", JSONObject().put(
                    "responseModalities", JSONArray().put(if (voice) "AUDIO" else "TEXT")
                ))
                .put("systemInstruction", JSONObject().put(
                    "parts", JSONArray().put(
                        JSONObject().put(
                            "text",
                            "You are RS7, an intelligent AI assistant on Android (${capturer.width}x${capturer.height} px). " +
                                "${voiceStyle.promptHint} " +
                                "You can both answer any reasoning, knowledge, or conversation questions verbally AND control the phone. " +
                                "To open any installed app (e.g. YouTube, WhatsApp, Chrome, Settings), ALWAYS call open_app(app_name). " +
                                "Before tapping, typing, or scrolling, check the screen and UI elements (call inspect_ui if needed). " +
                                "Prefer click_text(text) for labeled buttons/icons, scroll(direction) for scrolling, and type_text(text, submit=true) for search/submit. " +
                                "After each action, verify the updated screen and UI elements before taking the next step. " +
                                if (voice) "Keep spoken replies natural, clear, and helpful." else "Complete the user task: $task"
                        )
                    )
                ))
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", toolDeclarations())))
        )
        webSocket.send(setup.toString())
    }

    private fun toolDeclarations(): JSONArray = JSONArray()
        .put(fn("open_app", "Open an installed Android app by name (e.g. YouTube, WhatsApp, Chrome).", mapOf("app_name" to "STRING"), listOf("app_name")))
        .put(fn("inspect_ui", "Inspect visible UI elements (buttons, inputs, labels) and their (x, y) coordinates.", emptyMap(), emptyList()))
        .put(fn("click_text", "Tap a visible UI element matching the given text or label.", mapOf("text" to "STRING"), listOf("text")))
        .put(fn("tap", "Tap at screen coordinates (x, y).", mapOf("x" to "INTEGER", "y" to "INTEGER"), listOf("x", "y")))
        .put(fn("scroll", "Scroll the screen: 'up', 'down', 'left', or 'right'.", mapOf("direction" to "STRING"), listOf("direction")))
        .put(fn(
            "swipe", "Swipe from (from_x, from_y) to (to_x, to_y).",
            mapOf("from_x" to "INTEGER", "from_y" to "INTEGER", "to_x" to "INTEGER", "to_y" to "INTEGER"),
            listOf("from_x", "from_y", "to_x", "to_y")
        ))
        .put(fn(
            "type_text", "Type text into the focused or visible input field. Set submit=true to press Enter/Search.",
            mapOf("text" to "STRING", "submit" to "BOOLEAN"), listOf("text")
        ))
        .put(fn("press_key", "Press a system key: 'back', 'home', 'enter', or 'spotlight'.", mapOf("key" to "STRING"), listOf("key")))

    private fun fn(name: String, desc: String, props: Map<String, String>, required: List<String>): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, t) -> properties.put(k, JSONObject().put("type", t)) }
        return JSONObject()
            .put("name", name)
            .put("description", desc)
            .put(
                "parameters", JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", properties)
                    .put("required", JSONArray(required))
            )
    }

    private fun handleMessage(raw: String) {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (json.has("setupComplete")) {
            ready = true
            startLoops()
            if (task.isNotEmpty()) {
                val prompt = JSONObject().put(
                    "clientContent", JSONObject()
                        .put(
                            "turns", JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", JSONArray().put(JSONObject().put("text", task)))
                            )
                        )
                        .put("turnComplete", true)
                )
                ws?.send(prompt.toString())
            }
            main.post { owner.connected(task.isEmpty()) }
            return
        }
        val serverContent = json.optJSONObject("serverContent")
        val modelTurn = serverContent?.optJSONObject("modelTurn")
        val parts = modelTurn?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val inlineData = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val mime = inlineData.optString("mimeType")
                if (mime.startsWith("audio/pcm")) {
                    val bytes = Base64.decode(inlineData.optString("data"), Base64.DEFAULT)
                    playAudio(bytes)
                }
            }
        }
        val toolCall = json.optJSONObject("toolCall") ?: return
        val calls = toolCall.optJSONArray("functionCalls") ?: return
        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val id = call.optString("id")
            val name = call.optString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            dispatchTool(id, name, args)
        }
    }

    private fun dispatchTool(callId: String, name: String, args: JSONObject) {
        main.post {
            if (closed) return@post
            owner.observe()
            val epoch = owner.generation
            if (epoch >= 0) {
                owner.frame(epoch, SystemClock.elapsedRealtime(), capturer.width, capturer.height)
            }
            if (name == "inspect_ui") {
                val ui = owner.uiSnapshot(capturer.width, capturer.height)
                sendToolResponse(callId, name, true, ui)
                return@post
            }
            val method = when (name) {
                "tap" -> "click"
                "swipe" -> "drag"
                else -> name
            }
            val params = JSONObject(args.toString()).put("input_window", epoch)
            owner.dispatch(method, params) { ok ->
                scope.launch {
                    delay(350)
                    if (closed) return@launch
                    val jpeg = capturer.consumeLatestJpeg() ?: capturer.peekLatestJpeg()
                    if (jpeg != null) sendFrame(jpeg, capturer.width, capturer.height)
                    val ui = fetchUiSnapshot(capturer.width, capturer.height)
                    sendToolResponse(callId, name, ok, ui)
                }
            }
        }
    }

    private fun sendToolResponse(callId: String, name: String, ok: Boolean, ui: String) {
        val result = JSONObject()
            .put("ok", ok)
            .put("screen", "${capturer.width}x${capturer.height}")
            .put("ui", ui)
        val response = JSONObject().put(
            "toolResponse", JSONObject().put(
                "functionResponses", JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", name)
                        .put("response", result)
                )
            )
        )
        ws?.send(response.toString())
    }

    private suspend fun fetchUiSnapshot(w: Int, h: Int): String =
        suspendCancellableCoroutine { cont ->
            main.post {
                val ui = if (closed) "" else owner.uiSnapshot(w, h)
                if (cont.isActive) cont.resume(ui)
            }
        }

    private fun sendFrame(jpeg: ByteArray, w: Int, h: Int) {
        main.post {
            val epoch = owner.generation
            if (epoch >= 0) owner.frame(epoch, SystemClock.elapsedRealtime(), w, h)
        }
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput", JSONObject().put(
                "mediaChunks", JSONArray().put(
                    JSONObject().put("mimeType", "image/jpeg").put("data", b64)
                )
            )
        )
        ws?.send(msg.toString())
    }

    private fun startLoops() {
        frameJob = scope.launch {
            while (isActive && !closed && ready) {
                val jpeg = capturer.consumeLatestJpeg()
                if (jpeg != null) {
                    sendFrame(jpeg, capturer.width, capturer.height)
                }
                delay(1000)
            }
        }
        if (task.isEmpty()) {
            startAudioLoops()
        }
    }

    private fun startAudioLoops() {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf
            )
        } catch (_: SecurityException) {
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w("RS7ride", "Gemini AudioRecord failed to initialize (state=${record.state})")
            runCatching { record.release() }
            return
        }
        audioRecord = record
        if (recording && record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { record.startRecording() }
        }
        val outBuf = AudioTrack.getMinBufferSize(
            24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(outBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.play() }

        audioJob = scope.launch {
            val buf = ByteArray(3200)
            while (isActive && !closed) {
                if (recording && record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    val read = record.read(buf, 0, buf.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                        val msg = JSONObject().put(
                            "realtimeInput", JSONObject().put(
                                "mediaChunks", JSONArray().put(
                                    JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64)
                                )
                            )
                        )
                        ws?.send(msg.toString())
                    }
                } else {
                    delay(50)
                }
            }
        }
    }

    private fun playAudio(pcm: ByteArray) {
        val track = audioTrack ?: return
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
            track.write(pcm, 0, pcm.size)
        }
    }

    override fun setRecording(enabled: Boolean, applied: () -> Unit) {
        recording = enabled
        val record = audioRecord
        if (record != null) {
            runCatching {
                if (enabled && record.recordingState != AudioRecord.RECORDSTATE_RECORDING) record.startRecording()
                else if (!enabled && record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            }
        }
        applied()
    }

    override fun resize(next: Pair<Int, Int>) {
        size = next
        capturer.resize(next)
    }

    override fun interrupt() {
        // Gemini Live handles barge-in automatically when new audio/input arrives.
    }

    override fun close() {
        if (closed) return
        closed = true
        ready = false
        recording = false
        frameJob?.cancel()
        audioJob?.cancel()
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
        capturer.close()
        ws?.close(1000, "Session closed")
        ws = null
        scope.cancel()
        client.dispatcher.executorService.shutdown()
    }
}
