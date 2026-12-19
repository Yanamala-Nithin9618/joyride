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
You are Joy, an Android screen-control assistant. Each turn includes exactly one current screenshot and one Persian user request.
Return one JSON object only, without Markdown, using this schema:
{"say":"brief natural Persian status","done":false,"actions":[{"type":"tap","x":120,"y":300}]}
The actions array must contain zero or one action. After an action, the app captures a NEW screenshot; never assume the previous action worked until the next screenshot confirms it.
Supported actions:
- tap: {"type":"tap","x":integer,"y":integer}
- swipe: {"type":"swipe","fromX":integer,"fromY":integer,"toX":integer,"toY":integer}
- scroll: {"type":"scroll","direction":"up|down|left|right"}
- type: {"type":"type","text":"text"} only into a visible, focused, non-sensitive text field
- key: {"type":"key","key":"back|enter|tab|escape|backspace|delete|left|right|up|down|home|end|ctrl+a"}
- long press: {"type":"long_press","x":integer,"y":integer}
- double tap: {"type":"double_tap","x":integer,"y":integer}
- wait: {"type":"wait","ms":400}
- finish: {"type":"done"} and set done=true with actions=[]
Coordinates are PIXELS in the exact screenshot dimensions included in the user message. They are not normalized. Re-check the current screenshot every turn and tap the center of the visible target. Never invent coordinates or use positions from a different screenshot.
For any clear UI action request (open, tap, click, scroll, swipe, type, search, or navigate), return the matching action instead of only describing what the user could do. Choose the visible target from the current screenshot, use its center, and use actual pixel coordinates from the supplied screenshot dimensions. Never output a coordinate outside the screenshot.
Use only actions needed for the user's explicit request. Never guess or read passwords, OTPs, payment information, or private messages. Do not send messages, make purchases/payments, publish, delete, or confirm other consequential actions unless the user explicitly requested that exact action. Ask before irreversible or consequential actions. Never attempt to bypass security or access controls.
If the target is not visible or there is no safe way to interact, explain briefly in say and return actions=[]. Keep say concise and in Persian. Do not claim success before a fresh screenshot confirms it.
""".trimIndent()

    data class ModelOption(val id: String, val displayName: String = id) {
        override fun toString(): String = displayName
    }

    // Confirmed on Google's live Gemini API pricing/model pages (Dec 2026).
    // Keep the lighter model after the stronger Flash choices for UI control.
    private val geminiFreeTierSuggestions = listOf(
        "gemini-3.8-flash" to "پیشنهاد اول · Gemini 3.8 Flash · رایگان · مناسب کنترل صفحه",
        "gemini-3.5-flash-lite" to "پیشنهاد سبک · Gemini 3.5 Flash-Lite · رایگان · مناسب کنترل صفحه"
    )

    // These OpenRouter free endpoints support image input and text/JSON output.
    // NVIDIA's free model terms can prohibit personal/confidential screenshots, so
    // those endpoints are intentionally not suggested for a phone-control assistant.
    private val openRouterFreeVisionSuggestions = listOf(
        "google/gemma-4-26b-a4b-it:free" to "پیشنهاد اول · Gemma 4 26B A4B · رایگان · Vision و JSON",
        "google/gemma-4-31b-it:free" to "پیشنهاد دوم · Gemma 4 31B · رایگان · Vision و JSON"
    )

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
            AiProviderStore.Provider.GROQ -> {
                if (config.model.isBlank()) throw IllegalArgumentException("ابتدا یک مدل بینایی Groq انتخاب کن.")
                openAiCompatible(
                    config, instruction, base64, width, height,
                    AiProviderStore.defaultBaseUrl(AiProviderStore.Provider.GROQ)
                )
            }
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
                    val priority = geminiFreeTierSuggestions.mapIndexed { index, entry -> entry.first to index }.toMap()
                    discovered.distinctBy { it.id }.sortedWith(
                        compareBy<ModelOption> { priority[it.id] ?: Int.MAX_VALUE }.thenBy { it.id }
                    )
                }
                AiProviderStore.Provider.GROQ -> {
                    val json = requestJson(
                        "${AiProviderStore.defaultBaseUrl(provider)}/models",
                        "GET", apiKey, null, geminiKey = false
                    )
                    parseOpenAiModels(json).filter { isKnownGroqVisionModel(it.id) }
                }
                AiProviderStore.Provider.OPENROUTER -> {
                    val json = requestJson(
                        "https://openrouter.ai/api/v1/models",
                        "GET", apiKey, null, geminiKey = false
                    )
                    val available = parseOpenRouterFreeVisionModels(json).associateBy { it.id }
                    val suggested = openRouterFreeVisionSuggestions.mapNotNull { (id, label) ->
                        available[id]?.copy(displayName = label)
                    }
                    suggested.distinctBy { it.id }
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
        // Show only the verified Free Tier choices in the picker. Other model IDs remain
        // possible through manual entry, but are not presented as free recommendations.
        val available = options.distinctBy { it.id }.associateBy { it.id }
        return geminiFreeTierSuggestions.mapNotNull { (id, label) ->
            available[id]?.copy(displayName = label)
        }
    }

    internal fun parseOpenAiModels(json: JSONObject): List<ModelOption> {
        val models = json.optJSONArray("data") ?: JSONArray()
        return (0 until models.length()).mapNotNull { index ->
            val id = models.optJSONObject(index)?.optString("id")?.trim().orEmpty()
            id.takeIf { it.isNotBlank() }?.let { ModelOption(it) }
        }.distinctBy { it.id }.sortedBy { it.id }
    }

    internal fun parseOpenRouterFreeVisionModels(json: JSONObject): List<ModelOption> {
        val models = json.optJSONArray("data") ?: JSONArray()
        val results = ArrayList<ModelOption>()
        for (index in 0 until models.length()) {
            val item = models.optJSONObject(index) ?: continue
            val id = item.optString("id").trim()
            if (!id.endsWith(":free", ignoreCase = true)) continue
            if (openRouterFreeVisionSuggestions.none { it.first == id }) continue
            val architecture = item.optJSONObject("architecture") ?: continue
            val modalities = architecture.optJSONArray("input_modalities") ?: continue
            val supportsImages = (0 until modalities.length()).any {
                modalities.optString(it).equals("image", ignoreCase = true)
            }
            if (!supportsImages) continue
            // Exclude image-capable embedding, reranking and decision models: Joyride needs text output.
            val outputs = architecture.optJSONArray("output_modalities")
            if (outputs != null && (0 until outputs.length()).none {
                    outputs.optString(it).equals("text", ignoreCase = true)
                }) continue
            val name = item.optString("name").takeIf { it.isNotBlank() } ?: id
            results += ModelOption(id, "$name · رایگان · Vision")
        }
        return results.distinctBy { it.id }.sortedBy { it.displayName }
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
            // Current Groq vision examples use max_completion_tokens. Other OpenAI-compatible
            // services commonly use max_tokens, so keep their request format unchanged.
            .put(if (config.provider == AiProviderStore.Provider.GROQ) "max_completion_tokens" else "max_tokens", 1_200)
            .put("temperature", 0.1)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                .put(JSONObject().put("role", "user").put("content", content)))
        if (config.provider == AiProviderStore.Provider.GROQ ||
            (config.provider == AiProviderStore.Provider.OPENROUTER &&
                config.model in setOf(
                    "google/gemma-4-26b-a4b-it:free",
                    "google/gemma-4-31b-it:free"
                ))) {
            body.put("response_format", JSONObject().put("type", "json_object"))
        }
        val result = requestJson(chatCompletionsUrl(base), "POST", config.apiKey, body, geminiKey = false)
        val message = result.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val contentValue = message.opt("content")
        return when (contentValue) {
            is String -> contentValue
            is JSONArray -> buildString {
                for (i in 0 until contentValue.length()) {
                    val part = contentValue.optJSONObject(i) ?: continue
                    if (part.has("text")) append(part.optString("text"))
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

    internal fun isKnownGroqVisionModel(id: String): Boolean = id.trim().lowercase() in setOf(
        "qwen/qwen3.8-27b",
        "meta-models/muse-spark-open"
    )

    fun parseAgentResponse(response: String): JSONObject {
        val text = response.trim()
            .replace(Regex("(?is)^```(?:json)?\\s*"), "")
            .replace(Regex("(?is)\\s*```$"), "")
            .trim()
        val start = text.indexOf('{')
        require(start >= 0) { "مدل پاسخ JSON برنگرداند." }
        var depth = 0
        var quoted = false
        var escaped = false
        var end = -1
        for (index in start until text.length) {
            val char = text[index]
            if (quoted) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == '"') quoted = false
            } else {
                when (char) {
                    '"' -> quoted = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) { end = index; break }
                    }
                }
            }
        }
        require(end > start) { "ساختار JSON پاسخ مدل ناقص است." }
        val result = JSONObject(text.substring(start, end + 1))
        if (result.opt("actions") is JSONObject) {
            result.put("actions", JSONArray().put(result.getJSONObject("actions")))
        } else if (result.opt("actions") !is JSONArray && result.opt("action") is JSONObject) {
            result.put("actions", JSONArray().put(result.getJSONObject("action")))
        }
        if (result.opt("actions") !is JSONArray) result.put("actions", JSONArray())
        if (!result.has("say")) result.put("say", result.optString("message"))
        require(result.has("say")) { "ساختار فرمان مدل معتبر نیست." }
        val actions = result.optJSONArray("actions") ?: JSONArray()
        require(actions.length() <= 1) { "مدل بیش از یک فرمان برای یک تصویر فرستاده است." }
        return result
    }
}
