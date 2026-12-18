package inc.`fun`.joyride

import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Vision requests for Gemini and OpenAI-compatible chat-completions APIs. */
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

    suspend fun complete(config: AiProviderStore.Config, instruction: String, jpeg: ByteArray,
                         width: Int, height: Int): String = withContext(Dispatchers.IO) {
        require(config.apiKey.isNotBlank())
        require(jpeg.isNotEmpty() && jpeg.size <= 2_500_000)
        val base64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        when (config.provider) {
            AiProviderStore.Provider.GEMINI -> gemini(config, instruction, base64, width, height)
            AiProviderStore.Provider.OPENROUTER -> openRouter(config, instruction, base64, width, height)
            AiProviderStore.Provider.ZOOMJO,
            AiProviderStore.Provider.CUSTOM -> openAiCompatible(config, instruction, base64, width, height)
            AiProviderStore.Provider.CHATGPT -> error("ChatGPT uses the original Joyride session")
        }
    }

    private fun gemini(config: AiProviderStore.Config, instruction: String, image: String,
                       width: Int, height: Int): String {
        val model = Uri.encode(config.model)
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
                .put(JSONObject().put("text", "User request: $instruction\nScreenshot dimensions: ${width}x$height pixels."))
                .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", image))))))
            .put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 900)
                .put("responseMimeType", "application/json"))
        val result = post(endpoint, config.apiKey, body, geminiKey = true)
        val parts = result.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
            .getJSONArray("parts")
        return buildString {
            for (index in 0 until parts.length()) {
                val part = parts.optJSONObject(index) ?: continue
                if (!part.optBoolean("thought") && part.has("text")) append(part.optString("text"))
            }
        }.takeIf { it.isNotBlank() } ?: throw IOException("Gemini returned no response text")
    }

    private fun openRouter(config: AiProviderStore.Config, instruction: String, image: String,
                           width: Int, height: Int): String {
        val content = JSONArray()
            .put(JSONObject().put("type", "input_text")
                .put("text", "User request: $instruction\nScreenshot dimensions: ${width}x$height pixels."))
            .put(JSONObject().put("type", "input_image")
                .put("image_url", "data:image/jpeg;base64,$image").put("detail", "high"))
        val body = JSONObject()
            .put("model", config.model)
            .put("max_output_tokens", 1200)
            .put("input", JSONArray()
                .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                .put(JSONObject().put("role", "user").put("content", content)))
        val result = post("https://openrouter.ai/api/v1/responses", config.apiKey, body, geminiKey = false)
        val output = result.optJSONArray("output") ?: throw IOException("Provider returned no output")
        return buildString {
            for (i in 0 until output.length()) {
                val item = output.optJSONObject(i) ?: continue
                if (item.optString("type") != "message") continue
                val parts = item.optJSONArray("content") ?: continue
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    if (part.optString("type") == "output_text") append(part.optString("text"))
                }
            }
        }.takeIf { it.isNotBlank() } ?: throw IOException("Provider returned no text")
    }

    private fun openAiCompatible(config: AiProviderStore.Config, instruction: String, image: String,
                                 width: Int, height: Int): String {
        val base = config.baseUrl.trim().trimEnd('/')
        require(base.startsWith("https://", true)) { "API address must use HTTPS" }
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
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
        val result = post(endpoint, config.apiKey, body, geminiKey = false)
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

    private fun post(endpoint: String, apiKey: String, body: JSONObject, geminiKey: Boolean): JSONObject {
        val url = URL(endpoint)
        require(url.protocol.equals("https", true)) { "Provider requests require HTTPS" }
        val connection = (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 45_000
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            if (geminiKey) setRequestProperty("x-goog-api-key", apiKey)
            else setRequestProperty("Authorization", "Bearer $apiKey")
            if (url.host == "openrouter.ai") setRequestProperty("X-Title", "Joyride Android")
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.use { it.readNBytes(2_000_001) } ?: ByteArray(0)
            if (response.size > 2_000_000) throw IOException("Provider response was too large")
            if (status !in 200..299) throw IOException("AI provider returned HTTP $status")
            return JSONObject(String(response, Charsets.UTF_8))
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
