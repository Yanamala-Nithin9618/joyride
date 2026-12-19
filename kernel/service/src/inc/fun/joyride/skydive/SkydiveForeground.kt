package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Bitmap
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("skydive/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var peer: SkydivePeer? = null
    private var alternativeAgent: AlternativeProviderAgent? = null
    private var target: SkydiveWindows.Target? = null
    private var alternativeSession = false
    private var voiceSession = false
    private var microphoneEnabled = false
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    // Use the encoder clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (intent?.action == "listen") {
            if (active === this) alternativeAgent?.listenOnce()
            return START_NOT_STICKY
        }
        if (intent?.action == "toggle_mic") {
            if (active === this && voiceSession) setMicrophoneEnabled(!microphoneEnabled)
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task")
        val access = SkydiveWindows.instance
        val providers = inc.`fun`.joyride.AiProviderStore(this)
        val alternative = providers.isAlternativeActive()
        alternativeSession = alternative
        voiceSession = alternative || task?.isEmpty() == true
        // Match the original Joyride voice session: microphone starts enabled.
        microphoneEnabled = voiceSession
        if (access == null || task == null || (!alternative && projection == null)) {
            stopSelf(); return START_NOT_STICKY
        }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val note = buildSessionNotification(
            if (voiceSession) "گوش‌دادن خودکار پس از آماده‌شدن اتصال آغاز می‌شود."
            else "Tap to stop sharing and control"
        )
        val audio = if (alternative || task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val serviceType = (if (alternative) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) or audio
        startForeground(1, note, serviceType)
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(
                ax,
                timing.getJSONObject("overlay").getLong("announcementMs"),
                onMicToggle = { toggleMicrophone() },
                onSubmitText = { text -> submitTypedCommand(text) },
                microphoneEnabled = microphoneEnabled,
                microphoneAvailable = voiceSession
            )
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            if (alternative) {
                alternativeAgent = AlternativeProviderAgent(this, checkNotNull(providers.activeConfig())).also { it.start() }
            } else {
                peer = SkydivePeer(this, task, checkNotNull(projection), captureSize()).also {
                    it.start()
                    it.setMicrophoneEnabled(microphoneEnabled)
                }
                main.postDelayed(deadline, handshake.toLong())
            }
            main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) },
                transport.getLong("skydiveCallMs"))
        } catch (_: Exception) { end("Could not start screen sharing. Check app control and try again.") }
        return START_NOT_STICKY
    }

    private fun buildSessionNotification(message: String): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(message)
            .setContentIntent(stop)
            .setOngoing(true)
        val action = if (voiceSession) "toggle_mic" else null
        val label = when {
            voiceSession && microphoneEnabled -> "خاموش‌کردن میکروفون"
            voiceSession -> "فعال‌کردن میکروفون"
            else -> null
        }
        if (action != null && label != null) {
            val pending = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.notification_cursor), label, pending
            ).build())
        }
        return builder.build()
    }

    fun voiceStatus(message: String) {
        if (active !== this) return
        main.post {
            if (active !== this) return@post
            getSystemService(NotificationManager::class.java)?.notify(1, buildSessionNotification(message))
            MainActivity.update(message)
            controls?.updateStatus(message)
        }
    }

    /** Reflects a microphone failure in the notification and floating capsule without ending the session. */
    fun microphoneUnavailable(message: String) {
        if (active !== this) return
        main.post {
            if (active !== this) return@post
            microphoneEnabled = false
            controls?.setMicrophoneEnabled(false)
            getSystemService(NotificationManager::class.java)?.notify(1, buildSessionNotification(message))
            MainActivity.update(message)
            controls?.updateStatus(message)
        }
    }

    private fun toggleMicrophone() {
        if (active !== this || !voiceSession) return
        setMicrophoneEnabled(!microphoneEnabled)
    }

    private fun setMicrophoneEnabled(enabled: Boolean) {
        if (active !== this || !voiceSession) return
        microphoneEnabled = enabled
        if (alternativeSession) alternativeAgent?.setMicrophoneEnabled(enabled)
        else peer?.setMicrophoneEnabled(enabled)
        controls?.setMicrophoneEnabled(enabled)
        val message = if (enabled) "میکروفون روشن است؛ گوش‌دادن خودکار فعال شد."
            else "میکروفون خاموش شد. برای ادامه، دکمه میکروفون را بزن."
        getSystemService(NotificationManager::class.java)?.notify(1, buildSessionNotification(message))
        MainActivity.update(message)
    }

    private fun submitTypedCommand(text: String) {
        if (active !== this) return
        val command = text.trim().take(8_192)
        if (command.isBlank()) return
        if (alternativeSession) alternativeAgent?.submitTypedCommand(command)
        else peer?.submitText(command)
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        controls?.connected(voice)
        controls?.setMicrophoneEnabled(microphoneEnabled)
        MainActivity.update(getString(if (voice) R.string.listening else R.string.working))
        observe()
        Log.i("Joyride", "Connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    private fun captureSize() = SkydiveVideo.captureSize(screen.width(), screen.height())

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates even
            // when the same app and focused view survive rotation.
            screen.set(bounds)
            w = 0
            h = 0
            peer?.resize(captureSize())
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
        alternativeAgent?.interrupt()
    }

    data class AiScreenshot(val bitmap: Bitmap, val generation: Long)

    suspend fun captureAiScreenshot(): AiScreenshot = withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
        if (active !== this@SkydiveForeground) error("Session has ended")
        observe()
        val epoch = generation
        if (epoch < 0) error("No controllable app is focused")
        val access = SkydiveWindows.instance ?: error("Joyride Controls are unavailable")
        val bitmap = access.captureScreenshot()
        if (active !== this@SkydiveForeground || generation != epoch) {
            bitmap.recycle()
            error("Screen changed while capturing")
        }
        AiScreenshot(bitmap, epoch)
    }

    /** Registers a screenshot only against the exact window generation that was captured. */
    fun prepareAiFrame(epoch: Long, width: Int, height: Int): Long {
        if (active !== this || generation != epoch) error("Screen changed before the screenshot could be used")
        val stamp = System.currentTimeMillis() + 2_208_988_800_000L
        if (!frame(epoch, stamp, width, height)) error("Screen changed before the screenshot could be used")
        return epoch
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still have a picture from the previous orientation queued.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end("Video resolution changed")
            return false
        }
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("Joyride", "First picture ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        val window = target ?: return done(false)
        if (p.optLong("input_window", -1) != generation || w == 0) return done(false)
        // Shortcuts and typing can start an action without moving the pointer.
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> done(controls?.announce(p.getString("text")) == true)
                "skydive_ink" -> done(controls?.draw(p, w, h) == true)
                "type_text" -> done(SkydiveEditor.apply(ax, window, p, p.getString("text")))
                "press_key" -> done(when (p.getString("key").lowercase()) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                        val pkg = home?.activityInfo?.packageName ?: return done(false)
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }
                    else -> SkydiveEditor.apply(ax, window, p, null)
                })
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) { done(false) }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        unregisterReceiver(locked)
        peer?.close()
        alternativeAgent?.close()
        alternativeAgent = null
        microphoneEnabled = false
        voiceSession = false
        alternativeSession = false
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        if (accessDenied) {
            MainActivity.skydiveDenied()
            // We sent the user home for startup. Don't interrupt another app
            // if they moved on while waiting for the server.
            runCatching {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val launcher = packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
                if (launcher != null && ax.target()?.app == launcher) {
                    ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }.onFailure { Log.w("Joyride", "Could not return to Joyride") }
        } else MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Joyride", "$message · $count usable frames · peak $peak in one second")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
