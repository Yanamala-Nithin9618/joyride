package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores provider credentials as AES-GCM ciphertext backed by Android Keystore. */
class AiProviderStore(context: Context) {
    enum class Provider { CHATGPT, GEMINI, GROQ, OPENROUTER, ZOOMJO, CUSTOM }

    data class Config(
        val provider: Provider,
        val apiKey: String,
        val model: String,
        val baseUrl: String = ""
    )

    private val prefs = context.getSharedPreferences("ai_provider", Context.MODE_PRIVATE)
    private val alias = "joyride.provider.credentials"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                .setBlockModes(BLOCK_MODE_GCM)
                .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    private fun encrypt(value: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.iv + cipher.doFinal(value)
        return Base64.encodeToString(data, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): ByteArray {
        val data = Base64.decode(value, Base64.NO_WRAP)
        require(data.size > 12) { "Invalid provider credentials" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        return cipher.doFinal(data, 12, data.size - 12)
    }

    fun activeProvider(): Provider = runCatching {
        Provider.valueOf(prefs.getString("active", Provider.CHATGPT.name)!!)
    }.getOrDefault(Provider.CHATGPT)

    fun isAlternativeActive(): Boolean = activeProvider() != Provider.CHATGPT && activeConfig() != null

    fun isSignedIn(chatGptSignedIn: Boolean): Boolean = when (activeProvider()) {
        Provider.CHATGPT -> chatGptSignedIn
        else -> activeConfig() != null
    }

    fun useChatGPT() {
        prefs.edit().putString("active", Provider.CHATGPT.name).apply()
    }

    private fun readCredentialMap(): JSONObject {
        val encrypted = prefs.getString("credentials", null) ?: return JSONObject()
        val root = JSONObject(String(decrypt(encrypted), Charsets.UTF_8))
        // Read the original single-profile format so users do not lose an earlier setup.
        if (root.has("provider") && root.has("apiKey")) {
            val legacyProvider = Provider.valueOf(root.getString("provider"))
            return JSONObject().put(legacyProvider.name, root)
        }
        return root
    }

    private fun writeCredentialMap(configs: JSONObject) {
        val encrypted = encrypt(configs.toString().toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("credentials", encrypted).commit())
    }

    fun save(config: Config) {
        require(config.provider != Provider.CHATGPT)
        require(config.apiKey.isNotBlank() && config.model.isNotBlank())
        val all = runCatching { readCredentialMap() }.getOrElse { JSONObject() }
        val value = JSONObject()
            .put("provider", config.provider.name)
            .put("apiKey", config.apiKey)
            .put("model", config.model)
            .put("baseUrl", config.baseUrl)
        all.put(config.provider.name, value)
        writeCredentialMap(all)
        check(prefs.edit().putString("active", config.provider.name).commit())
    }

    fun activeConfig(): Config? = savedConfig(activeProvider())

    fun savedConfig(provider: Provider = activeProvider()): Config? {
        if (provider == Provider.CHATGPT) return null
        return runCatching {
            val json = readCredentialMap().optJSONObject(provider.name) ?: return null
            val storedProvider = Provider.valueOf(json.getString("provider"))
            if (storedProvider != provider) return null
            val savedModel = json.getString("model")
            // Migrate the old generic free router to a known free vision model; the router
            // may select a text-only model that cannot control the phone from screenshots.
            val model = if (provider == Provider.OPENROUTER && savedModel == "openrouter/free")
                defaultModel(provider) else savedModel
            Config(storedProvider, json.getString("apiKey"), model, json.optString("baseUrl"))
        }.getOrNull()
    }

    fun clear() {
        prefs.edit().clear().commit()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    companion object {
        fun label(provider: Provider): String = when (provider) {
            Provider.CHATGPT -> "ChatGPT"
            Provider.GEMINI -> "Gemini"
            Provider.GROQ -> "Groq"
            Provider.OPENROUTER -> "OpenRouter"
            Provider.ZOOMJO -> "ZoomJo / API سازگار با OpenAI"
            Provider.CUSTOM -> "API سفارشی سازگار با OpenAI"
        }

        fun defaultModel(provider: Provider): String = when (provider) {
            Provider.GEMINI -> "gemini-3.8-flash"
            Provider.GROQ -> "qwen/qwen3.8-27b"
            Provider.OPENROUTER -> "google/gemma-4-26b-a4b-it:free"
            Provider.ZOOMJO, Provider.CUSTOM, Provider.CHATGPT -> ""
        }

        fun defaultBaseUrl(provider: Provider): String = when (provider) {
            Provider.GROQ -> "https://api.groq.com/openai/v1"
            Provider.OPENROUTER -> "https://openrouter.ai/api/v1"
            else -> ""
        }
    }
}
