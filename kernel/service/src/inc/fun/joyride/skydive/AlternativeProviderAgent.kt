package inc.`fun`.joyride.skydive

import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import inc.`fun`.joyride.AiProviderClient
import inc.`fun`.joyride.AiProviderStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/** Screenshot -> vision model -> validated Android actions; voice is handled by Android speech services. */
internal class AlternativeProviderAgent(
    private val owner: SkydiveForeground,
    private val config: AiProviderStore.Config
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile private var closed = false
    @Volatile private var working = false
    @Volatile private var listening = false
    private var frameWidth = 0
    private var frameHeight = 0

    fun start() {
        main.post {
            if (closed) return@post
            try {
                check(SpeechRecognizer.isRecognitionAvailable(owner)) { "Android speech recognition is unavailable" }
                recognizer = SpeechRecognizer.createSpeechRecognizer(owner).also {
                    it.setRecognitionListener(recognitionListener)
                }
                tts = TextToSpeech(owner) { status ->
                    if (closed) return@TextToSpeech
                    if (status != TextToSpeech.SUCCESS) {
                        owner.end("Text-to-speech is unavailable")
                        return@TextToSpeech
                    }
                    ttsReady = true
                    val persian = Locale.forLanguageTag("fa-IR")
                    val speechLanguage = if ((tts?.isLanguageAvailable(persian) ?: TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE)
                        persian else Locale.getDefault()
                    tts?.language = speechLanguage
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) {
                            main.post { owner.voiceStatus("آماده دریافت فرمان بعدی؛ برای فعال‌کردن میکروفون «گوش دادن» را بزن.") }
                        }
                        @Deprecated("Deprecated in Android")
                        override fun onError(utteranceId: String?) {
                            main.post { owner.voiceStatus("پاسخ صوتی آماده نشد؛ برای فرمان بعدی «گوش دادن» را بزن.") }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            main.post { owner.voiceStatus("پاسخ صوتی آماده نشد؛ برای فرمان بعدی «گوش دادن» را بزن.") }
                        }
                    })
                }
                owner.connected(false)
                owner.voiceStatus("آماده؛ میکروفون خاموش است. برای فرمان، «گوش دادن» را بزن.")
            } catch (failure: Exception) {
                owner.end(failure.message ?: "Voice recognition could not start")
            }
        }
    }

    fun interrupt() {
        // A fresh user touch invalidates the coordinates from the previous screenshot.
        owner.observe()
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: android.os.Bundle?) = Unit
        override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit

        override fun onError(error: Int) {
            if (closed) return
            listening = false
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                owner.voiceStatus("مجوز میکروفون داده نشده است.")
                return
            }
            owner.voiceStatus("فرمانی دریافت نشد؛ برای تلاش دوباره «گوش دادن» را بزن.")
        }

        override fun onResults(results: android.os.Bundle?) {
            if (closed || working) return
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isBlank()) {
                owner.voiceStatus("صدایی تشخیص داده نشد؛ برای تلاش دوباره «گوش دادن» را بزن.")
                return
            }
            working = true
            owner.voiceStatus("فرمان دریافت شد؛ در حال پردازش…")
            scope.launch {
                val spoken = runCatching { executeRequest(text) }
                    .getOrElse { failure ->
                        val reason = failure.message.orEmpty()
                        android.util.Log.w("Joyride", "Alternative provider request failed: ${failure.javaClass.simpleName}")
                        when {
                            reason.contains("HTTP 401") || reason.contains("HTTP 403") ->
                                "کلید یا دسترسی سرویس هوش مصنوعی معتبر نیست. تنظیمات را بررسی کن."
                            reason.contains("HTTP 429") ->
                                "محدودیت درخواست سرویس فعال شده است. کمی بعد دوباره امتحان کن."
                            reason.contains("No controllable app") ->
                                "برنامه‌ای برای کنترل پیدا نشد. اول برنامه موردنظرت را باز کن و دوباره بگو."
                            reason.contains("Screen changed") ->
                                "صفحه تغییر کرد؛ درخواستت را دوباره بگو."
                            else -> "ارتباط با مدل انجام نشد. اتصال و تنظیمات API را بررسی کن."
                        }
                    }
                working = false
                speak(spoken)
            }
        }
    }

    fun listenOnce() {
        main.post {
            if (closed || working || listening) return@post
            if (!ttsReady || recognizer == null) {
                owner.voiceStatus("موتور تشخیص صدا هنوز آماده نیست؛ دوباره تلاش کن.")
                return@post
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, owner.packageName)
            }
            listening = true
            owner.voiceStatus("در حال گوش دادن به یک فرمان…")
            runCatching { recognizer?.startListening(intent) }
                .onFailure {
                    listening = false
                    owner.voiceStatus("فعال‌کردن میکروفون ناموفق بود؛ دوباره تلاش کن.")
                }
        }
    }

    private fun speak(text: String) {
        if (closed) return
        val output = text.ifBlank { "انجام شد." }.take(700)
        val engine = tts
        if (engine == null || !ttsReady) {
            owner.voiceStatus("پاسخ آماده است؛ برای فرمان بعدی «گوش دادن» را بزن.")
            return
        }
        val id = "joy-${UUID.randomUUID()}"
        val result = engine.speak(output, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result == TextToSpeech.ERROR) owner.voiceStatus("پاسخ صوتی آماده نشد؛ برای فرمان بعدی «گوش دادن» را بزن.")
    }

    private suspend fun executeRequest(userText: String): String {
        var instruction = userText
        var finalSpeech = "انجام شد."
        repeat(5) { step ->
            if (closed) error("Session ended")
            val captured = owner.captureAiScreenshot()
            val original = captured.bitmap
            val image = try { scaled(original) } finally { original.recycle() }
            frameWidth = image.width
            frameHeight = image.height
            val pictureEpoch = owner.prepareAiFrame(captured.generation, frameWidth, frameHeight)
            val jpeg = ByteArrayOutputStream().use { out ->
                image.compress(Bitmap.CompressFormat.JPEG, 68, out)
                image.recycle()
                out.toByteArray()
            }
            require(jpeg.size <= 2_500_000) { "Screenshot is too large" }
            val raw = AiProviderClient.complete(config, instruction, jpeg, frameWidth, frameHeight)
            val response = AiProviderClient.parseAgentResponse(raw)
            val say = response.optString("say").trim()
            if (say.isNotEmpty()) finalSpeech = say
            val actions = response.optJSONArray("actions")
            if (response.optBoolean("done") || actions == null || actions.length() == 0) return finalSpeech
            val completed = ArrayList<String>()
            for (index in 0 until actions.length()) {
                if (closed) error("Session ended")
                val action = actions.optJSONObject(index) ?: continue
                val label = runAction(action, pictureEpoch)
                if (label != null) completed += label
            }
            if (completed.isEmpty()) {
                if (owner.generation != pictureEpoch) return "صفحه تغییر کرد؛ درخواستت را دوباره بگو."
                return finalSpeech
            }
            instruction = "Continue the user's request: $userText. Previous actions completed: ${completed.joinToString()}. " +
                "Inspect the new screenshot and decide the next necessary action. Return the required JSON only."
            if (step == 4) finalSpeech = "بخشی از کار انجام شد؛ برای ادامه دوباره درخواستت را بگو."
        }
        return finalSpeech
    }

    private fun scaled(source: Bitmap): Bitmap {
        val maxEdge = 900
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(source.width, source.height))
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        return if (width == source.width && height == source.height) source.copy(Bitmap.Config.ARGB_8888, false)
            else Bitmap.createScaledBitmap(source, width, height, true)
    }

    private suspend fun runAction(action: JSONObject, epoch: Long): String? {
        val type = action.optString("type").lowercase(Locale.ROOT)
        val base = JSONObject().put("input_window", epoch)
        return when (type) {
            "tap" -> {
                val x = action.optInt("x", -1)
                val y = action.optInt("y", -1)
                if (!validPoint(x, y)) null
                else if (dispatch("click", base.put("x", x).put("y", y))) {
                    kotlinx.coroutines.delay(420); "tap($x,$y)"
                } else null
            }
            "swipe" -> {
                val x1 = action.optInt("fromX", -1)
                val y1 = action.optInt("fromY", -1)
                val x2 = action.optInt("toX", -1)
                val y2 = action.optInt("toY", -1)
                if (!validPoint(x1, y1) || !validPoint(x2, y2)) null
                else {
                    val id = System.currentTimeMillis().coerceAtLeast(1)
                    fun drag(phase: String, x: Int, y: Int) = JSONObject()
                        .put("input_window", epoch).put("gesture_id", id)
                        .put("phase", phase).put("x", x).put("y", y)
                    val down = drag("down", x1, y1)
                    val moved = drag("move", x2, y2)
                    val up = drag("up", x2, y2)
                    val first = dispatch("drag", down)
                    val second = first && dispatch("drag", moved)
                    val last = second && dispatch("drag", up)
                    kotlinx.coroutines.delay(420)
                    if (last) "swipe($x1,$y1->$x2,$y2)" else null
                }
            }
            "type" -> {
                val text = action.optString("text").take(2000)
                if (text.isBlank()) null
                else if (dispatch("type_text", base.put("text", text))) "typed text" else null
            }
            "key" -> {
                val key = action.optString("key").lowercase(Locale.ROOT)
                if (key !in setOf("back", "enter", "tab", "escape")) null
                else if (dispatch("press_key", base.put("key", key))) "pressed $key" else null
            }
            "wait" -> {
                kotlinx.coroutines.delay(action.optLong("ms", 400).coerceIn(100, 1500))
                "waited"
            }
            "done" -> null
            else -> null
        }
    }

    private fun validPoint(x: Int, y: Int) = frameWidth > 0 && frameHeight > 0 &&
        x in 0 until frameWidth && y in 0 until frameHeight

    private suspend fun dispatch(method: String, params: JSONObject): Boolean =
        suspendCancellableCoroutine { continuation ->
            owner.dispatch(method, params) { success ->
                if (continuation.isActive) continuation.resume(success)
            }
        }

    override fun close() {
        closed = true
        listening = false
        scope.cancel()
        main.post {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
        }
    }
}
