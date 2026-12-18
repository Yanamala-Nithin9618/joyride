package inc.`fun`.joyride

import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Vision requests, provider health checks, and live model discovery. */
internal object AiProviderClient {
    private val SYSTEM_PROMPT = """
You are Joy, an Android screen-control assistant. You receive a screenshot and a spoken user request.
Return ONLY one JSON object with this exact shape:
{"say":"short Persian response","done":false,"actions":[{"type":"tap","x":120,"y":300}]}
Allowed actions:
- tap: x,y in screenshot pixel coordinates.
- swipe: fromX,fromY,toX,toY in screenshot pixel coordinates.
- type: text.
- key: key is one of back, enter, tab, escape.
- wait: ms, from 100 to 1500.
- done: no parameters; end this request.
Use only actions needed for the user's explicit request. Do not guess credentials, read or disclose passwords, OTPs, payment details, private messages, or other sensitive information. Do not confirm purchases, payments, posts, messages, deletions, or other external side effects unless the user clearly requested that exact action. Ask before irreversible or consequential actions. Never attempt security bypasses. If the screen is unclear, explain briefly in say and do not invent coordinates. Coordinates refer to the supplied image, whose exact dimensions are included in the user message.
""".trimIndent()

    data class ModelOption(val id: String, val displayName: String = id)

    suspend fun complete(config: AiProviderStore.Config, instruction: String, jpeg: ByteArray,
                         width: Int, height: Int): String = withContext(Dispatchers.IO) {
        require(config.apiKey.isNotBlank()) { "API Key is empty" }
        require(jpeg.isNotEmpty() && jpeg.size <= 2_500_000)
        val base64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        when (config.provider) {
            AiProviderStore.Provider.GEMINI -> gemini(config, instruction, base64, width, height)
            AiProviderStore.Provider.OPENROUTER -> openAiCompatible(
                config, instruction, base64, width, height,
                "https://openrouter.ai/api/v1"
            )
            AiProviderStore.Provider.GROQ -> openAiCompatible(
                config, instruction, base64, width, height,
                AiProviderStore.defaultBaseUrl(AiProviderStore.Provider.GROQ)
            )
            AiProviderStore.Provider.ZOOMJO,
            AiProviderStore.Provider.CUSTOM -> openAiCompatible(config, instruction, base64, width, height, config.baseUrl)
            AiProviderStore.Provider.CHATGPT -> error("ChatGPT uses the original Joyride session")
        }
    }

    suspend fun listModels(provider: AiProviderStore.Provider, apiKey: String): List<ModelOption> =
        withContext(Dispatchers.IO) {
            require(apiKey.isNotBlank()) { "ابتدا API Key را وارد کن." }
            when (provider) {
                AiProviderStore.Provider.GEMINI -> {
                    val discovered = ArrayList<ModelOption>()
                    var pageToken: String? = null
                    var pages = 0
                    do {
                        val endpoint = buildString {
                            append("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
                            pageToken?.let { append("&pageToken=").append(Uri.encode(it)) }
                        }
                        val json = requestJson(endpoint, "GET", apiKey, null, geminiKey = true)
                        discovered += parseGeminiModels(json)
                        pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
                        pages++
                    } while (pageToken != null && pages < 10)
                    discovered.distinctBy { it.id }.sortedBy { it.id }
                }
                AiProviderStore.Provider.GROQ -> {
                    val json = requestJson(
                        "${AiProviderStore.defaultBaseUrl(provider)}/models",
                        "GET", apiKey, null, geminiKey = false
                    )
                    parseOpenAiModels(json)
                }
                else -> throw IllegalArgumentException("فهرست مدل برای این سرویس در دسترس نیست؛ شناسه مدل را دستی وارد کن.")
            }
        }

    /** Tests the selected model with a tiny synthetic image, not just a text-only ping. */
    suspend fun testConnection(config: AiProviderStore.Config): String = withContext(Dispatchers.IO) {
        require(config.apiKey.isNotBlank()) { "API Key وارد نشده است." }
        require(config.model.isNotBlank()) { "مدل انتخاب یا وارد نشده است." }
        require(config.provider != AiProviderStore.Provider.CHATGPT) {
            "برای ChatGPT از ورود اصلی استفاده کن."
        }

        val bitmap = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
        val jpeg = try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, output)) {
                    "ساخت تصویر آزمایشی ناموفق بود."
                }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
        val response = complete(
            config,
            "این فقط یک آزمون اتصال است. تصویر آزمایشی را دریافت کردی؟ پاسخ کوتاه فارسی بده و هیچ اقدامی انجام نده.",
            jpeg,
            32,
            32
        )
        if (response.isBlank()) throw IOException("مدل پاسخی برنگرداند.")
        "API پاسخ می‌دهد؛ مدل تصویر آزمایشی را دریافت کرد و پاسخ داد."
    }

    internal fun parseGeminiModels(json: JSONObject): List<ModelOption> {
        val models = json.optJSONArray("models") ?: JSONArray()
        val options = ArrayList<ModelOption>()
        for (i in 0 until models.length()) {
            val item = models.optJSONObject(i) ?: continue
            val methods = item.optJSONArray("supportedGenerationMethods") ?: JSONArray()
            val supportsGenerate = (0 until methods.length()).any { methods.optString(it) == "generateContent" }
            if (!supportsGenerate) continue
            val id = item.optString("name").removePrefix("models/").trim()
            if (id.startsWith("gemini", ignoreCase = true)) {
                options += ModelOption(id, item.optString("displayName").takeIf { it.isNotBlank() } ?: id)
            }
        }
        return options.distinctBy { it.id }.sortedBy { it.id }
    }

    internal fun parseOpenAiModels(json: JSONObject): List<ModelOption> {
        val models = json.optJSONArray("data") ?: JSONArray()
        return (0 until models.length()).mapNotNull { index ->
            val id = models.optJSONObject(index)?.optString("id")?.trim().orEmpty()
            id.takeIf { it.isNotBlank() }?.let { ModelOption(it) }
        }.distinctBy { it.id }.sortedBy { it.id }
    }

    private fun gemini(config: AiProviderStore.Config, instruction: String, image: String,
                       width: Int, height: Int): String {
        val model = Uri.encode(config.model.removePrefix("models/"))
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
                .put(JSONObject().put("text", "User request: $instruction\nScreenshot dimensions: ${width}x$height pixels."))
                .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", image))))))
            .put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 900)
                .put("responseMimeType", "application/json"))
        val result = requestJson(endpoint, "POST", config.apiKey, body, geminiKey = true)
        val parts = result.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
            .getJSONArray("parts")
        return buildString {
            for (index in 0 until parts.length()) {
                val part = parts.optJSONObject(index) ?: continue
                if (!part.optBoolean("thought") && part.has("text")) append(part.optString("text"))
            }
        }.takeIf { it.isNotBlank() } ?: throw IOException("Gemini returned no response text")
    }

    private fun openAiCompatible(config: AiProviderStore.Config, instruction: String, image: String,
                                 width: Int, height: Int, baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/')
        requireHttpsBase(base)
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "User request: $instruction\nScreenshot dimensions: ${width}x$height pixels."))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject()
                .put("url", "data:image/jpeg;base64,$image").put("detail", "high")))
        val body = JSONObject()
            .put("model", config.model)
            .put("max_tokens", 900)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                .put(JSONObject().put("role", "user").put("content", content)))
        val result = requestJson(chatCompletionsUrl(base), "POST", config.apiKey, body, geminiKey = false)
        val message = result.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val contentValue = message.opt("content")
        return when (contentValue) {
            is String -> contentValue
            is JSONArray -> buildString {
                for (i in 0 until contentValue.length()) {
                    val part = contentValue.optJSONObject(i) ?: continue
                    append(part.optString("text"))
                }
            }
            else -> throw IOException("Provider returned no text")
        }
    }

    private fun chatCompletionsUrl(base: String): String =
        if (base.endsWith("/chat/completions", true)) base else "$base/chat/completions"

    private fun requireHttpsBase(base: String) {
        require(base.startsWith("https://", true)) { "API address must use HTTPS" }
        val url = URL(base)
        require(url.host.isNotBlank() && url.userInfo == null && url.query == null && url.ref == null) {
            "API address is invalid"
        }
    }

    private fun requestJson(endpoint: String, method: String, apiKey: String,
                            body: JSONObject?, geminiKey: Boolean): JSONObject {
        val url = URL(endpoint)
        require(url.protocol.equals("https", true)) { "Provider requests require HTTPS" }
        val connection = (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 45_000
            useCaches = false
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            if (geminiKey) setRequestProperty("x-goog-api-key", apiKey)
            else setRequestProperty("Authorization", "Bearer $apiKey")
            if (url.host == "openrouter.ai") {
                setRequestProperty("HTTP-Referer", "https://github.com/fundotinc/joyride")
                setRequestProperty("X-Title", "Joyride Android")
            }
            if (body != null) doOutput = true
        }
        try {
            if (body != null) connection.outputStream.use {
                it.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.use { it.readNBytes(2_000_001) } ?: ByteArray(0)
            if (response.size > 2_000_000) throw IOException("Provider response was too large")
            val responseText = String(response, Charsets.UTF_8)
            if (status !in 200..299) {
                val detail = runCatching { JSONObject(responseText).optJSONObject("error")?.optString("message") }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                throw IOException(detail?.take(180) ?: "HTTP $status")
            }
            if (responseText.isBlank()) return JSONObject()
            return JSONObject(responseText)
        } finally {
            connection.disconnect()
        }
    }

    fun parseAgentResponse(response: String): JSONObject {
        val trimmed = response.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        require(start >= 0 && end > start) { "Model response was not JSON" }
        return JSONObject(trimmed.substring(start, end + 1))
    }
}
