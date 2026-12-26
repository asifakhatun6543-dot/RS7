package inc.`fun`.joyride.skydive

/** Common transport/session interface for AI providers (ChatGPT Skydive, Gemini Live, OpenRouter). */
internal interface AgentSession : AutoCloseable {
    fun start()
    fun setRecording(enabled: Boolean, applied: () -> Unit)
    fun resize(next: Pair<Int, Int>)
    fun interrupt()
}
