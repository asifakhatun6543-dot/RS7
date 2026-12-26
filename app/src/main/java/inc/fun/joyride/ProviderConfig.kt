package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.util.Base64
import org.json.JSONObject
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

enum class AiProvider(val id: String, val displayName: String, val defaultModel: String) {
    CHATGPT("chatgpt", "ChatGPT (Skydive)", "skydive"),
    GEMINI("gemini", "Google Gemini (Live AI)", "gemini-live-1"),
    OPENROUTER("openrouter", "OpenRouter (API Key)", "google/gemini-2.5-flash"),
    CUSTOM("custom", "Custom AI (OpenAI-Compatible)", "gpt-4o");

    companion object {
        fun fromId(id: String?): AiProvider =
            entries.firstOrNull { it.id == id } ?: CHATGPT
    }
}

enum class VoiceStyle(
    val id: String,
    val displayName: String,
    val pitch: Float,
    val rate: Float,
    val promptHint: String
) {
    SWEET("sweet", "Sweet & Warm", 1.12f, 1.0f, "Speak in a warm, sweet, friendly, natural human voice."),
    CALM("calm", "Calm & Soothing", 0.94f, 0.92f, "Speak in a calm, relaxed, soothing, steady voice."),
    BOLD("bold", "Bold & Intense", 0.90f, 1.10f, "Speak in a bold, intense, energetic, assertive tone."),
    PLAYFUL("playful", "Playful & Expressive", 1.16f, 1.06f, "Speak in a lively, playful, charming, expressive voice.");

    companion object {
        fun fromId(id: String?): VoiceStyle =
            entries.firstOrNull { it.id == id } ?: SWEET
    }
}

/**
 * Stores the active AI provider, voice personality, custom endpoint, and KeyStore-encrypted API keys.
 */
class ProviderConfig(context: Context) {
    private val store = context.getSharedPreferences("providers", Context.MODE_PRIVATE)
    private val alias = "rs7ride.providers"

    var activeProvider: AiProvider
        get() = AiProvider.fromId(store.getString("active_provider", AiProvider.CHATGPT.id))
        set(value) {
            store.edit().putString("active_provider", value.id).apply()
        }

    var voiceStyle: VoiceStyle
        get() = VoiceStyle.fromId(store.getString("voice_style", VoiceStyle.SWEET.id))
        set(value) {
            store.edit().putString("voice_style", value.id).apply()
        }

    var customBaseUrl: String
        get() = store.getString("custom_base_url", null)?.takeIf { it.isNotBlank() }
            ?: "https://api.openai.com/v1"
        set(value) {
            val trimmed = value.trim().trimEnd('/')
            store.edit().putString("custom_base_url", trimmed).apply()
        }

    fun getModel(provider: AiProvider): String =
        store.getString("model_${provider.id}", null)?.takeIf { it.isNotBlank() } ?: provider.defaultModel

    fun setModel(provider: AiProvider, model: String) {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) {
            store.edit().remove("model_${provider.id}").apply()
        } else {
            store.edit().putString("model_${provider.id}", trimmed).apply()
        }
    }

    fun hasApiKey(provider: AiProvider): Boolean =
        !getApiKey(provider).isNullOrBlank()

    fun getApiKey(provider: AiProvider): String? {
        val keys = readKeys()
        return keys.optString(provider.id, "").takeIf { it.isNotBlank() }
    }

    fun setApiKey(provider: AiProvider, apiKey: String) {
        val keys = readKeys()
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            keys.remove(provider.id)
        } else {
            keys.put(provider.id, trimmed)
        }
        writeKeys(keys)
    }

    fun clearAllKeys() {
        store.edit().remove("encrypted_keys").apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    fun isReady(chatSignedIn: Boolean): Boolean = when (activeProvider) {
        AiProvider.CHATGPT -> chatSignedIn
        AiProvider.GEMINI, AiProvider.OPENROUTER, AiProvider.CUSTOM -> hasApiKey(activeProvider)
    }

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    private fun readKeys(): JSONObject {
        val encoded = store.getString("encrypted_keys", null) ?: return JSONObject()
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
        }.getOrElse { JSONObject() }
    }

    private fun writeKeys(keys: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(keys.toString().toByteArray(Charsets.UTF_8))
        store.edit().putString("encrypted_keys", Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
    }
}
