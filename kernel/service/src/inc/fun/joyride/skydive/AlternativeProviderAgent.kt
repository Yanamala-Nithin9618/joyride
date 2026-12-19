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

/**
 * Provider-independent voice loop:
 * speech recognition -> screenshot/vision model -> one validated Android action -> spoken reply.
 * The recognizer is automatically re-armed after each reply and after recoverable recognition errors.
 */
internal class AlternativeProviderAgent(
    private val owner: SkydiveForeground,
    private val config: AiProviderStore.Config
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var persianTtsUnavailable = false
    @Volatile private var closed = false
    @Volatile private var working = false
    @Volatile private var listening = false
    @Volatile private var autoListening = true
    private var frameWidth = 0
    private var frameHeight = 0

    private val restartListening = Runnable { beginListening() }

    fun start() {
        main.post {
            if (closed) return@post
            try {
                createRecognizer()
                scheduleListening(250)
                tts = TextToSpeech(owner) { status ->
                    if (closed) return@TextToSpeech
                    if (status != TextToSpeech.SUCCESS) {
                        ttsReady = false
                        persianTtsUnavailable = true
                        owner.voiceStatus("پاسخ صوتی فارسی در دسترس نیست؛ موتور تبدیل متن به گفتار فارسی را در تنظیمات اندروید نصب کن. گوش‌دادن خودکار فعال است.")
                        scheduleListening(350)
                        return@TextToSpeech
                    }

                    val engine = tts
                    val persianLocales = listOf(Locale.forLanguageTag("fa-IR"), Locale("fa"))
                    val persian = persianLocales.firstOrNull { locale ->
                        (engine?.isLanguageAvailable(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE
                    }
                    val languageSet = persian?.let { engine?.setLanguage(it) } ?: TextToSpeech.LANG_NOT_SUPPORTED
                    if (persian != null && languageSet >= TextToSpeech.LANG_AVAILABLE) {
                        ttsReady = true
                        persianTtsUnavailable = false
                        engine?.setSpeechRate(0.92f)
                        engine?.setPitch(1.0f)
                        installTtsListener()
                        owner.voiceStatus("گوش‌دادن خودکار فعال شد؛ هر زمان صحبت کنی فرمانت را دریافت می‌کنم.")
                    } else {
                        ttsReady = false
                        persianTtsUnavailable = true
                        owner.voiceStatus("صدای فارسی روی دستگاه موجود نیست. از تنظیمات Text-to-speech اندروید، دادهٔ صدای فارسی را نصب کن. گوش‌دادن خودکار فعال است.")
                    }
                    scheduleListening(350)
                }
                owner.connected(false)
                owner.voiceStatus("در حال آماده‌سازی میکروفون و صدای فارسی…")
            } catch (failure: Exception) {
                owner.end(failure.message ?: "Voice recognition could not start")
            }
        }
    }

    private fun createRecognizer() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        check(SpeechRecognizer.isRecognitionAvailable(owner)) { "Android speech recognition is unavailable" }
        recognizer = SpeechRecognizer.createSpeechRecognizer(owner).also {
            it.setRecognitionListener(recognitionListener)
        }
    }

    private fun installTtsListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                main.post {
                    if (!closed && autoListening && !working) scheduleListening(450)
                }
            }
            @Deprecated("Deprecated in Android")
            override fun onError(utteranceId: String?) {
                main.post {
                    if (!closed) {
                        owner.voiceStatus("پاسخ صوتی پخش نشد؛ گوش‌دادن خودکار ادامه دارد.")
                        scheduleListening(450)
                    }
                }
            }
            override fun onError(utteranceId: String?, errorCode: Int) = onError(utteranceId)
        })
    }

    fun interrupt() {
        // A fresh user touch invalidates the coordinates from the previous screenshot.
        owner.observe()
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: android.os.Bundle?) {
            if (!closed) owner.voiceStatus("گوش می‌دهم…")
        }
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
                autoListening = false
                owner.voiceStatus("مجوز میکروفون داده نشده است.")
                return
            }
            // The platform recognizer can become stuck after CLIENT/BUSY errors. Recreate it.
            val recreate = error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
            if (recreate) {
                runCatching { createRecognizer() }
                    .onFailure {
                        owner.voiceStatus("موتور تشخیص صدا موقتاً در دسترس نیست؛ در حال تلاش دوباره…")
                    }
            }
            val delay = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> 1_200L
                else -> 850L
            }
            if (autoListening && !working) scheduleListening(delay)
        }

        override fun onResults(results: android.os.Bundle?) {
            if (closed || working) return
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isBlank()) {
                if (autoListening) scheduleListening(350)
                return
            }
            working = true
            main.removeCallbacks(restartListening)
            owner.voiceStatus("فرمان دریافت شد؛ در حال بررسی صفحه و اجرای آن…")
            scope.launch {
                val spoken = runCatching { executeRequest(text) }
                    .getOrElse { failure ->
                        val reason = failure.message.orEmpty()
                        android.util.Log.w("Joyride", "Alternative provider request failed: ${failure.javaClass.simpleName}")
                        when {
                            reason.contains("HTTP 401") || reason.contains("HTTP 403") ->
                                "کلید یا دسترسی سرویس هوش مصنوعی معتبر نیست. تنظیمات API را بررسی کن."
                            reason.contains("HTTP 429") ->
                                "محدودیت درخواست سرویس فعال شده است. کمی بعد دوباره تلاش می‌کنم."
                            reason.contains("No controllable app") ->
                                "برنامه‌ای برای کنترل پیدا نشد. ابتدا برنامهٔ موردنظرت را باز کن."
                            reason.contains("Screen changed") ->
                                "صفحه هنگام پردازش تغییر کرد؛ فرمان را دوباره بگو."
                            reason.contains("not a vision model", ignoreCase = true) ||
                                reason.contains("does not support images", ignoreCase = true) ||
                                reason.contains("image input", ignoreCase = true) ||
                                reason.contains("vision", ignoreCase = true) ->
                                "مدل انتخابی ورودی تصویر را پشتیبانی نمی‌کند. یک مدل Vision انتخاب کن."
                            else -> "اجرای فرمان ناموفق بود. اتصال، مدل و مجوز Accessibility را بررسی کن."
                        }
                    }
                working = false
                speak(spoken)
            }
        }
    }

    private fun scheduleListening(delayMs: Long) {
        if (closed || !autoListening || working) return
        main.removeCallbacks(restartListening)
        main.postDelayed(restartListening, delayMs.coerceAtLeast(150L))
    }

    private fun beginListening() {
        if (closed || !autoListening || working || listening) return
        val speechRecognizer = recognizer ?: run {
            runCatching { createRecognizer() }.onFailure {
                owner.voiceStatus("موتور تشخیص صدا در دسترس نیست؛ در حال تلاش دوباره…")
                scheduleListening(1_500)
            }
            recognizer ?: return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fa-IR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, owner.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
        }
        listening = true
        runCatching { speechRecognizer.startListening(intent) }
            .onFailure {
                listening = false
                owner.voiceStatus("فعال‌کردن میکروفون ناموفق بود؛ در حال تلاش دوباره…")
                scheduleListening(900)
            }
    }

    /** Kept for the notification action: it resumes the automatic loop if the recognizer is idle. */
    fun listenOnce() {
        main.post {
            if (closed || working) return@post
            autoListening = true
            scheduleListening(150)
        }
    }

    private fun speak(text: String) {
        if (closed) return
        val output = text.trim().ifBlank { "انجام شد." }.take(420)
        val engine = tts
        if (engine == null || !ttsReady || persianTtsUnavailable) {
            owner.voiceStatus(if (persianTtsUnavailable)
                "فرمان پردازش شد؛ برای شنیدن پاسخ، صدای فارسی را در تنظیمات Text-to-speech نصب کن. گوش‌دادن خودکار ادامه دارد."
            else "فرمان پردازش شد؛ گوش‌دادن خودکار ادامه دارد.")
            scheduleListening(500)
            return
        }
        val id = "joy-${UUID.randomUUID()}"
        val result = engine.speak(output, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result == TextToSpeech.ERROR) {
            owner.voiceStatus("پاسخ صوتی پخش نشد؛ گوش‌دادن خودکار ادامه دارد.")
            scheduleListening(500)
        } else {
            owner.voiceStatus("پاسخ آماده شد؛ پس از پایان پخش دوباره گوش می‌دهم.")
        }
    }

    private suspend fun executeRequest(userText: String): String {
        var instruction = userText
        var finalSpeech = "صفحه را بررسی کردم، اما فرمانی برای اجرا پیدا نکردم."
        repeat(8) { step ->
            if (closed) error("Session ended")
            owner.voiceStatus(if (step == 0) "در حال تحلیل صفحه…" else "در حال بررسی نتیجهٔ فرمان قبلی…")
            val captured = owner.captureAiScreenshot()
            val original = captured.bitmap
            val image = try { scaled(original) } finally { original.recycle() }
            frameWidth = image.width
            frameHeight = image.height
            val pictureEpoch = owner.prepareAiFrame(captured.generation, frameWidth, frameHeight)
            val jpeg = try {
                ByteArrayOutputStream().use { out ->
                    check(image.compress(Bitmap.CompressFormat.JPEG, 78, out)) { "Could not encode screenshot" }
                    out.toByteArray()
                }
            } finally {
                image.recycle()
            }
            require(jpeg.size <= 2_500_000) { "Screenshot is too large" }

            val raw = AiProviderClient.complete(config, instruction, jpeg, frameWidth, frameHeight)
            val response = AiProviderClient.parseAgentResponse(raw)
            val say = response.optString("say").trim()
            if (say.isNotEmpty()) finalSpeech = say
            val actions = response.optJSONArray("actions")
            if (response.optBoolean("done") || actions == null || actions.length() == 0) return finalSpeech

            // Execute only one action per screenshot. The next action must be grounded in a fresh frame.
            val action = actions.optJSONObject(0) ?: return "پاسخ مدل برای اجرای فرمان معتبر نبود؛ دوباره تلاش کن."
            if (action.optString("type").equals("done", ignoreCase = true)) return finalSpeech
            owner.voiceStatus("در حال اجرای فرمان روی صفحه…")
            val completed = runAction(action, pictureEpoch)
                ?: return "نتوانستم فرمان را روی صفحه اجرا کنم. صفحه را ثابت نگه دار و دوباره بگو."
            instruction = "Continue the user's request: $userText. The last action was successfully executed: $completed. " +
                "Inspect this new screenshot. If the request is complete, return done=true. Otherwise return exactly one next action."
            if (step == 7) finalSpeech = "بخشی از درخواست انجام شد؛ برای ادامه دوباره فرمان بده."
        }
        return finalSpeech
    }

    private fun scaled(source: Bitmap): Bitmap {
        val maxEdge = 1_200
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
                    kotlinx.coroutines.delay(480); "tap($x,$y)"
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
                    val first = dispatch("drag", drag("down", x1, y1))
                    val second = first && dispatch("drag", drag("move", x2, y2))
                    val last = second && dispatch("drag", drag("up", x2, y2))
                    kotlinx.coroutines.delay(480)
                    if (last) "swipe($x1,$y1->$x2,$y2)" else null
                }
            }
            "type" -> {
                val text = action.optString("text").take(1_000)
                if (text.isBlank()) null
                else if (dispatch("type_text", base.put("text", text))) "typed text" else null
            }
            "key" -> {
                val key = action.optString("key").lowercase(Locale.ROOT)
                if (key !in setOf("back", "enter", "tab", "escape")) null
                else if (dispatch("press_key", base.put("key", key))) "pressed $key" else null
            }
            "wait" -> {
                kotlinx.coroutines.delay(action.optLong("ms", 400).coerceIn(100, 1_500))
                "waited"
            }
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
        autoListening = false
        main.removeCallbacks(restartListening)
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
