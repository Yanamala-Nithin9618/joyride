package inc.`fun`.joyride.skydive

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Vision-agent voice loop. A single AudioRecord PCM stream is piped into one Android 13+
 * segmented recognition session. The app-owned recorder stays open across utterances;
 * it is not restarted after every completed phrase.
 */
internal class AlternativeProviderAgent(
    private val owner: SkydiveForeground,
    private val config: AiProviderStore.Config
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recognizer: SpeechRecognizer? = null
    private var audioRecorder: AudioRecord? = null
    private var audioReadPipe: ParcelFileDescriptor? = null
    private var audioWritePipe: ParcelFileDescriptor? = null
    private var audioPumpJob: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var persianTtsUnavailable = false
    @Volatile private var closed = false
    @Volatile private var working = false
    @Volatile private var speaking = false
    @Volatile private var listening = false
    @Volatile private var autoListening = true
    private var segmentedMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    private var segmentedSessionActive = false
    private var segmentDeliveredThisSession = false
    private var continuousRecoveryAttempts = 0
    private var recoveryPending = false
    private var frameWidth = 0
    private var frameHeight = 0
    private var lastRecognized = ""
    private var lastRecognizedAt = 0L
    private var ignoreSpeechUntil = 0L

    fun start() {
        main.post {
            if (closed) return@post
            try {
                createRecognizer()
                startContinuousRecognition()
                tts = TextToSpeech(owner) { status ->
                    if (closed) return@TextToSpeech
                    if (status != TextToSpeech.SUCCESS) {
                        ttsReady = false
                        persianTtsUnavailable = true
                        owner.voiceStatus("موتور صدای فارسی در دسترس نیست؛ دادهٔ صدای فارسی را در تنظیمات اندروید نصب کن.")
                        return@TextToSpeech
                    }
                    val engine = tts
                    val locales = listOf(Locale.forLanguageTag("fa-IR"), Locale("fa"))
                    val locale = locales.firstOrNull { candidate ->
                        (engine?.isLanguageAvailable(candidate) ?: TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE
                    }
                    val result = locale?.let { engine?.setLanguage(it) } ?: TextToSpeech.LANG_NOT_SUPPORTED
                    if (locale != null && result >= TextToSpeech.LANG_AVAILABLE) {
                        ttsReady = true
                        persianTtsUnavailable = false
                        engine?.setSpeechRate(0.94f)
                        engine?.setPitch(1.0f)
                        installTtsListener()
                        owner.voiceStatus("گوش‌دادن خودکار فعال شد.")
                    } else {
                        ttsReady = false
                        persianTtsUnavailable = true
                        owner.voiceStatus("صدای فارسی روی دستگاه موجود نیست. دادهٔ گفتار فارسی را نصب کن.")
                    }
                }
                owner.connected(false)
                owner.voiceStatus("در حال آماده‌سازی میکروفون…")
            } catch (failure: Exception) {
                owner.end(failure.message ?: "Voice recognition could not start")
            }
        }
    }

    private fun createRecognizer(replace: Boolean = false) {
        if (!replace && recognizer != null) return
        if (replace) {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
        }
        check(SpeechRecognizer.isRecognitionAvailable(owner)) { "Android speech recognition is unavailable" }
        recognizer = SpeechRecognizer.createSpeechRecognizer(owner).also {
            it.setRecognitionListener(recognitionListener)
        }
    }

    private fun installTtsListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                speaking = true
            }
            override fun onDone(utteranceId: String?) {
                main.post {
                    speaking = false
                    ignoreSpeechUntil = SystemClock.elapsedRealtime() + 1_100L
                    if (!closed && autoListening && !segmentedSessionActive && !working) {
                        recoverContinuousSession("نشست گفتار پایان یافت.")
                    }
                }
            }
            @Deprecated("Deprecated in Android")
            override fun onError(utteranceId: String?) = finishSpeechError()
            override fun onError(utteranceId: String?, errorCode: Int) = finishSpeechError()
        })
    }

    private fun finishSpeechError() {
        main.post {
            speaking = false
            ignoreSpeechUntil = SystemClock.elapsedRealtime() + 900L
            if (!closed) {
                owner.voiceStatus("پاسخ صوتی پخش نشد؛ گوش‌دادن خودکار ادامه دارد.")
                if (autoListening && !segmentedSessionActive && !working) {
                    recoverContinuousSession("نشست گفتار پایان یافت.")
                }
            }
        }
    }

    fun interrupt() {
        // User touched the screen. Never reuse a coordinate frame captured before that touch.
        owner.observe()
    }

    fun setMicrophoneEnabled(enabled: Boolean) {
        main.post {
            if (closed || autoListening == enabled) return@post
            autoListening = enabled
            if (!enabled) {
                listening = false
                segmentedSessionActive = false
                runCatching { recognizer?.cancel() }
                stopAudioSource()
                speaking = false
                owner.voiceStatus("میکروفون خاموش شد.")
            } else {
                continuousRecoveryAttempts = 0
                recoveryPending = false
                owner.voiceStatus("میکروفون روشن شد؛ گوش‌دادن پیوسته فعال است.")
                startContinuousRecognition(recreateRecognizer = true)
            }
        }
    }

    /** Called by the floating keyboard control. */
    fun submitTypedCommand(text: String) {
        val command = text.trim().take(8_192)
        if (command.isBlank()) return
        main.post {
            if (closed) return@post
            if (working || speaking) {
                owner.voiceStatus("فرمان قبلی هنوز در حال اجراست؛ پس از پایان، دوباره تلاش کن.")
                return@post
            }
            processUserText(command)
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: android.os.Bundle?) {
            if (!closed) {
                listening = true
                segmentedSessionActive = true
                owner.voiceStatus("گوش می‌دهم…")
            }
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: android.os.Bundle?) = Unit
        override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit

        /** Multiple phrase results can arrive while the same PCM pipe remains open. */
        override fun onSegmentResults(segmentResults: android.os.Bundle) {
            val text = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isNotBlank()) {
                segmentDeliveredThisSession = true
            }
            handleRecognition(segmentResults)
        }

        override fun onEndOfSegmentedSession() {
            listening = false
            segmentedSessionActive = false
            if (!closed && autoListening && !working && !speaking) {
                recoverContinuousSession("نشست تشخیص گفتار بسته شد.")
            }
        }

        override fun onError(error: Int) {
            if (closed) return
            listening = false
            segmentedSessionActive = false
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                autoListening = false
                stopAudioSource()
                owner.microphoneUnavailable("مجوز میکروفون داده نشده است.")
                return
            }
            if (!autoListening) {
                stopAudioSource()
                return
            }
            val detail = when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "موتور تشخیص گفتار مشغول است."
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "اتصال سرویس تشخیص گفتار قطع شد."
                SpeechRecognizer.ERROR_CLIENT -> "موتور گفتار نشست پیوسته را نپذیرفت."
                else -> "نشست تشخیص گفتار با خطا بسته شد."
            }
            recoverContinuousSession(detail)
        }

        override fun onResults(results: android.os.Bundle?) {
            listening = false
            segmentedSessionActive = false
            val hadSegments = segmentDeliveredThisSession
            segmentDeliveredThisSession = false
            if (!hadSegments) {
                // A recognizer that returns only one final result has ignored segmented mode.
                // Handle that one phrase, then stop instead of reopening the microphone every second.
                handleRecognition(results)
                autoListening = false
                stopAudioSource()
                owner.microphoneUnavailable(
                    "موتور گفتار این دستگاه از دریافت پیوسته پشتیبانی نمی‌کند؛ برای جلوگیری از باز و بسته‌شدن میکروفون، آن را متوقف کردم."
                )
            } else if (!closed && autoListening && !working && !speaking) {
                recoverContinuousSession("نشست تشخیص گفتار پایان یافت.")
            }
        }
    }

    private fun handleRecognition(bundle: android.os.Bundle?) {
        if (closed) return
        val text = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim().orEmpty()
        if (text.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        val normalized = text.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        if (normalized == lastRecognized && now - lastRecognizedAt < 2_500L) return
        lastRecognized = normalized
        lastRecognizedAt = now
        if (!autoListening || working || speaking || now < ignoreSpeechUntil) return
        processUserText(text)
    }

    private fun processUserText(text: String) {
        if (closed || working || speaking) return
        working = true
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
                            "صفحه هنگام پردازش تغییر کرد؛ فرمان را دوباره بده."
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

    private fun startContinuousRecognition(recreateRecognizer: Boolean = false) {
        if (closed || !autoListening || working || speaking || segmentedSessionActive) return
        try {
            check(segmentedMode) { "پشتیبانی از میکروفون پیوسته به Android 13 یا بالاتر نیاز دارد." }
            if (recreateRecognizer) createRecognizer(replace = true)
            val speechRecognizer = recognizer ?: run {
                createRecognizer()
                recognizer ?: error("Speech recognizer is unavailable")
            }
            val audioSource = startAudioSource()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fa-IR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, owner.packageName)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioSource)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, AUDIO_SAMPLE_RATE)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
            listening = true
            segmentedSessionActive = true
            segmentDeliveredThisSession = false
            speechRecognizer.startListening(intent)
            owner.voiceStatus("میکروفون پیوسته فعال است؛ منتظر فرمان هستم.")
        } catch (failure: Exception) {
            listening = false
            segmentedSessionActive = false
            stopAudioSource()
            owner.voiceStatus("فعال‌سازی میکروفون پیوسته ناموفق بود: ${failure.message ?: "خطای سیستم"}")
            autoListening = false
            owner.microphoneUnavailable("میکروفون پیوسته در این دستگاه فعال نشد؛ می‌توانی از فرمان متنی استفاده کنی.")
        }
    }

    /** Opens one mono PCM16 microphone and feeds the recognizer through a pipe. */
    @SuppressLint("MissingPermission")
    private fun startAudioSource(): ParcelFileDescriptor {
        stopAudioSource()
        if (owner.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone permission is not granted")
        }
        val minimum = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        check(minimum > 0) { "AudioRecord buffer is unavailable ($minimum)" }
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build())
            .setBufferSizeInBytes((minimum * 2).coerceAtLeast(8_192))
            .build()
        check(recorder.state == AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            "AudioRecord could not initialize"
        }
        val pipe = try { ParcelFileDescriptor.createPipe() } catch (failure: Exception) {
            recorder.release()
            throw failure
        }
        audioRecorder = recorder
        audioReadPipe = pipe[0]
        audioWritePipe = pipe[1]
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Microphone did not enter recording state"
            }
        } catch (failure: Exception) {
            stopAudioSource()
            throw failure
        }
        val writer = pipe[1]
        audioPumpJob = scope.launch(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writer).use { output ->
                    val buffer = ByteArray(8_192)
                    while (isActive && !closed && autoListening && audioRecorder === recorder) {
                        val count = recorder.read(buffer, 0, buffer.size)
                        if (count > 0) {
                            output.write(buffer, 0, count)
                        } else if (count == 0) {
                            delay(5)
                        } else {
                            throw IOException("Audio capture stopped ($count)")
                        }
                    }
                }
            } catch (failure: Exception) {
                if (!closed && autoListening && audioRecorder === recorder) {
                    main.post { recoverContinuousSession("جریان ورودی میکروفون قطع شد.") }
                }
            }
        }
        return pipe[0]
    }

    private fun stopAudioSource() {
        audioPumpJob?.cancel()
        audioPumpJob = null
        audioRecorder?.let { recorder ->
            runCatching { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
            runCatching { recorder.release() }
        }
        audioRecorder = null
        runCatching { audioWritePipe?.close() }
        runCatching { audioReadPipe?.close() }
        audioWritePipe = null
        audioReadPipe = null
    }

    private fun recoverContinuousSession(reason: String) {
        if (closed || !autoListening || working || speaking || recoveryPending) return
        if (continuousRecoveryAttempts >= MAX_CONTINUOUS_RECOVERIES) {
            autoListening = false
            listening = false
            segmentedSessionActive = false
            runCatching { recognizer?.cancel() }
            stopAudioSource()
            owner.microphoneUnavailable("$reason برای جلوگیری از چرخهٔ تکراری، میکروفون متوقف شد؛ از دکمهٔ میکروفون دوباره فعالش کن.")
            return
        }
        continuousRecoveryAttempts++
        recoveryPending = true
        listening = false
        segmentedSessionActive = false
        runCatching { recognizer?.cancel() }
        stopAudioSource()
        main.postDelayed({
            recoveryPending = false
            if (!closed && autoListening && !working && !speaking) {
                startContinuousRecognition(recreateRecognizer = true)
            }
        }, 900L)
    }

    /** Notification action: resumes the persistent microphone stream. */
    fun listenOnce() {
        setMicrophoneEnabled(true)
    }

    private fun speak(text: String) {
        if (closed) return
        val output = text.trim().ifBlank { "انجام شد." }.take(420)
        val engine = tts
        if (engine == null || !ttsReady || persianTtsUnavailable) {
            owner.voiceStatus(if (persianTtsUnavailable)
                "فرمان پردازش شد؛ برای شنیدن پاسخ، صدای فارسی را در تنظیمات Text-to-speech نصب کن."
            else "فرمان پردازش شد.")
            if (!segmentedSessionActive && autoListening) recoverContinuousSession("نشست گفتار پایان یافت.")
            return
        }
        speaking = true
        val id = "joy-${UUID.randomUUID()}"
        val result = engine.speak(output, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result == TextToSpeech.ERROR) {
            speaking = false
            owner.voiceStatus("پاسخ صوتی پخش نشد؛ گوش‌دادن خودکار ادامه دارد.")
            if (!segmentedSessionActive && autoListening) recoverContinuousSession("نشست گفتار پایان یافت.")
        } else {
            owner.voiceStatus("پاسخ آماده شد؛ گوش‌دادن خودکار روشن می‌ماند.")
        }
    }

    private suspend fun executeRequest(userText: String): String {
        var instruction = userText
        var finalSpeech = "صفحه را بررسی کردم، اما فرمان قابل اجرایی پیدا نکردم."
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
                    check(image.compress(Bitmap.CompressFormat.JPEG, 82, out)) { "Could not encode screenshot" }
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

            val action = actions.optJSONObject(0) ?: return "پاسخ مدل برای اجرای فرمان معتبر نبود؛ دوباره تلاش کن."
            val type = action.optString("type", action.optString("action")).lowercase(Locale.ROOT)
            if (type == "done" || type == "finish") return finalSpeech
            owner.voiceStatus("در حال اجرای فرمان روی صفحه…")
            val completed = runAction(action, pictureEpoch)
                ?: return "فرمان اجرا نشد. ممکن است مختصات، صفحه یا فیلد ورودی تغییر کرده باشد؛ دوباره تلاش کن."
            instruction = "Continue the user's request: $userText. The last action was successfully executed: $completed. " +
                "Inspect the new screenshot captured after that action. If the request is complete, return done=true and actions=[]. Otherwise return exactly one next action."
            if (step == 7) finalSpeech = "درخواست تا حدی انجام شد؛ برای ادامه، فرمان دیگری بده."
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

    private fun coordinate(action: JSONObject, vararg names: String): Int? {
        for (name in names) {
            if (!action.has(name) || action.isNull(name)) continue
            val value = runCatching { action.getDouble(name) }.getOrNull() ?: continue
            if (!value.isFinite()) continue
            return value.toInt()
        }
        return null
    }

    private fun normalizePoint(x: Int, y: Int): Pair<Int, Int>? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        // Some vision models return 0..1000 normalized image coordinates. Accept those only
        // when the raw point cannot already fit the screenshot's pixel dimensions.
        val pixelFits = x in 0 until frameWidth && y in 0 until frameHeight
        val normalizedFits = x in 0..1000 && y in 0..1000
        val (px, py) = if (!pixelFits && normalizedFits) {
            ((x / 1000f * (frameWidth - 1)).toInt()) to ((y / 1000f * (frameHeight - 1)).toInt())
        } else x to y
        return if (px in 0 until frameWidth && py in 0 until frameHeight) px to py else null
    }

    private suspend fun runAction(action: JSONObject, epoch: Long): String? {
        val type = action.optString("type", action.optString("action")).lowercase(Locale.ROOT)
        val base = JSONObject().put("input_window", epoch)
        return when (type) {
            "tap", "click", "press", "long_press", "longpress", "hold", "double_tap", "doubletap" -> {
                val x = coordinate(action, "x") ?: return null
                val y = coordinate(action, "y") ?: return null
                val point = normalizePoint(x, y) ?: return null
                val isLongPress = type in setOf("long_press", "longpress", "hold")
                val tapParams = JSONObject(base.toString())
                    .put("x", point.first).put("y", point.second)
                if (isLongPress) tapParams.put("mouse_button", "right")
                if (!dispatch("click", tapParams)) return null
                if (type in setOf("double_tap", "doubletap")) {
                    delay(140)
                    if (!dispatch("click", JSONObject(base.toString()).put("x", point.first).put("y", point.second))) return null
                }
                delay(if (isLongPress) 650 else 300)
                "${type}(${point.first},${point.second})"
            }
            "swipe" -> {
                val x1 = coordinate(action, "fromX", "from_x", "x1") ?: return null
                val y1 = coordinate(action, "fromY", "from_y", "y1") ?: return null
                val x2 = coordinate(action, "toX", "to_x", "x2") ?: return null
                val y2 = coordinate(action, "toY", "to_y", "y2") ?: return null
                val p1 = normalizePoint(x1, y1) ?: return null
                val p2 = normalizePoint(x2, y2) ?: return null
                executeSwipe(epoch, p1.first, p1.second, p2.first, p2.second)
            }
            "scroll" -> {
                val direction = action.optString("direction", "down").lowercase(Locale.ROOT)
                val cx = frameWidth / 2
                val cy = frameHeight / 2
                val marginX = (frameWidth * 0.23f).toInt()
                val marginY = (frameHeight * 0.23f).toInt()
                val (fromX, fromY, toX, toY) = when (direction) {
                    "up" -> listOf(cx, marginY, cx, frameHeight - marginY)
                    "down" -> listOf(cx, frameHeight - marginY, cx, marginY)
                    "left" -> listOf(frameWidth - marginX, cy, marginX, cy)
                    "right" -> listOf(marginX, cy, frameWidth - marginX, cy)
                    else -> return null
                }
                executeSwipe(epoch, fromX, fromY, toX, toY)
            }
            "type", "input" -> {
                val text = action.optString("text").take(1_000)
                if (text.isBlank()) null
                else if (dispatch("type_text", base.put("text", text))) {
                    delay(250); "typed text"
                } else null
            }
            "key", "press_key" -> {
                val key = action.optString("key").lowercase(Locale.ROOT)
                val allowed = setOf("back", "enter", "tab", "escape", "backspace", "delete", "left", "right", "up", "down", "home", "end", "ctrl+a")
                if (key !in allowed) null
                else if (dispatch("press_key", base.put("key", key))) {
                    delay(250); "pressed $key"
                } else null
            }
            "wait" -> {
                delay(action.optLong("ms", 500).coerceIn(150, 2_000))
                "waited"
            }
            "done", "finish" -> "done"
            else -> null
        }
    }

    private suspend fun executeSwipe(epoch: Long, x1: Int, y1: Int, x2: Int, y2: Int): String? {
        val id = SystemClock.uptimeMillis().coerceAtLeast(1)
        fun drag(phase: String, x: Int, y: Int) = JSONObject()
            .put("input_window", epoch).put("gesture_id", id)
            .put("phase", phase).put("x", x).put("y", y)
        val first = dispatch("drag", drag("down", x1, y1))
        val second = first && dispatch("drag", drag("move", x2, y2))
        val last = second && dispatch("drag", drag("up", x2, y2))
        delay(520)
        return if (last) "swipe($x1,$y1->$x2,$y2)" else null
    }

    private suspend fun dispatch(method: String, params: JSONObject): Boolean =
        suspendCancellableCoroutine { continuation ->
            owner.dispatch(method, params) { success ->
                if (continuation.isActive) continuation.resume(success)
            }
        }

    companion object {
        private const val AUDIO_SAMPLE_RATE = 16_000
        private const val MAX_CONTINUOUS_RECOVERIES = 1
    }

    override fun close() {
        closed = true
        listening = false
        segmentedSessionActive = false
        autoListening = false
        speaking = false
        scope.cancel()
        main.post {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            stopAudioSource()
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
        }
    }
}
