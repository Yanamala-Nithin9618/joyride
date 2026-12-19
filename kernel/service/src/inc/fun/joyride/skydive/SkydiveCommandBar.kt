package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager.LayoutParams.*
import android.view.inputmethod.InputMethodManager
import android.content.Context.INPUT_METHOD_SERVICE
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.R
import kotlin.math.roundToInt

/** A touchable, persistent capsule shown above other apps during a Joyride session. */
internal class SkydiveCommandBar(
    private val context: Context,
    private val onMicToggle: () -> Unit,
    private val onSubmit: (String) -> Unit,
    initialMicEnabled: Boolean,
    private val micAvailable: Boolean
) : AutoCloseable {
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    private var micEnabled = initialMicEnabled
    private var closed = false
    private var composer: View? = null

    private val status = TextView(context).apply {
        text = when {
            !micAvailable -> "جلسهٔ متنی"
            micEnabled -> "در حال گوش‌دادن"
            else -> "میکروفون خاموش"
        }
        textSize = 10.5f
        setTextColor(0xffc7c8d2.toInt())
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
        maxLines = 1
    }

    private val micButton = iconButton(R.drawable.ic_joyride_mic)
    private val keyboardButton = iconButton(R.drawable.ic_joyride_keyboard)

    private val capsule = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(9), dp(7), dp(9), dp(7))
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xff22232e.toInt(), 0xff111219.toInt())).apply {
            cornerRadius = dp(32).toFloat()
            setStroke(dp(1), 0x66ffffff)
        }
        elevation = dp(16).toFloat()
        addView(micButton, LinearLayout.LayoutParams(dp(46), dp(46)))
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), 0, dp(13), 0)
            addView(TextView(context).apply {
                text = "JOY RIDE"
                textSize = 11.5f
                letterSpacing = .08f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(Color.WHITE)
                includeFontPadding = false
            })
            addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = dp(4)
            })
        }
        addView(info, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(keyboardButton, LinearLayout.LayoutParams(dp(46), dp(46)))
    }

    init {
        micButton.setOnClickListener { onMicToggle() }
        keyboardButton.setOnClickListener { showComposer() }
        updateMicState(initialMicEnabled)
        val params = WindowManager.LayoutParams(
            WRAP_CONTENT, dp(62), TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCH_MODAL or FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(22)
            setFitInsetsTypes(0)
            title = "Joyride command capsule"
        }
        wm.addView(capsule, params)
    }

    private fun iconButton(icon: Int) = ImageButton(context).apply {
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setImageResource(icon)
        setColorFilter(Color.WHITE)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x22ffffff)
            setStroke(dp(1), 0x33ffffff)
        }
        contentDescription = if (icon == R.drawable.ic_joyride_mic) "تغییر وضعیت میکروفون" else "نوشتن فرمان"
        isFocusable = true
    }

    fun updateMicState(enabled: Boolean) {
        micEnabled = enabled
        micButton.isEnabled = micAvailable
        micButton.alpha = if (micAvailable) 1f else 0.42f
        micButton.setImageResource(if (enabled) R.drawable.ic_joyride_mic else R.drawable.ic_joyride_mic_off)
        micButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (enabled) 0xff5965e8.toInt() else 0x22ffffff)
            setStroke(dp(1), if (enabled) 0xff8991ff.toInt() else 0x33ffffff)
        }
        status.text = when {
            !micAvailable -> "جلسهٔ متنی"
            enabled -> "در حال گوش‌دادن"
            else -> "میکروفون خاموش"
        }
    }

    fun updateStatus(message: String) {
        if (closed) return
        status.text = when {
            !micAvailable -> "جلسهٔ متنی"
            message.contains("گوش", true) || message.contains("میکروفون", true) ->
                if (micEnabled) "در حال گوش‌دادن" else "میکروفون خاموش"
            message.contains("در حال", true) -> "در حال اجرا…"
            message.contains("پاسخ", true) -> "پاسخ آماده شد"
            else -> if (micEnabled) "آمادهٔ دریافت فرمان" else "میکروفون خاموش"
        }
    }

    private fun showComposer() {
        if (closed || composer != null) return
        val input = EditText(context).apply {
            hint = "فرمانت را بنویس…"
            setHintTextColor(0xff90919d.toInt())
            setTextColor(Color.WHITE)
            textSize = 15f
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            textDirection = View.TEXT_DIRECTION_RTL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(0xff20212b.toInt())
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), 0x55ffffff)
            }
            isSingleLine = false
        }
        val send = TextView(context).apply {
            text = "ارسال فرمان"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(0xff5865e8.toInt())
            }
            setPadding(dp(16), dp(11), dp(16), dp(11))
            setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isNotBlank()) {
                    hideComposer()
                    onSubmit(text)
                } else input.error = "فرمان را وارد کن"
            }
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = GradientDrawable().apply {
                setColor(0xf0181922.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x55ffffff)
            }
            elevation = dp(18).toFloat()
            addView(TextView(context).apply {
                text = "فرمان متنی"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(9) })
            addView(input, LinearLayout.LayoutParams(MATCH_PARENT, dp(84)))
            addView(send, LinearLayout.LayoutParams(WRAP_CONTENT, dp(42)).apply {
                gravity = Gravity.END
                topMargin = dp(10)
            })
        }
        val params = WindowManager.LayoutParams(
            (context.resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(250)),
            WRAP_CONTENT, TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_TOUCH_MODAL or FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(96)
            softInputMode = SOFT_INPUT_ADJUST_RESIZE or SOFT_INPUT_STATE_ALWAYS_VISIBLE
            setFitInsetsTypes(0)
            title = "Joyride typed command"
        }
        composer = panel
        wm.addView(panel, params)
        input.requestFocus()
        input.post {
            (context.getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideComposer() {
        val view = composer ?: return
        runCatching {
            (context.getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
        }
        runCatching { wm.removeViewImmediate(view) }
        composer = null
    }

    override fun close() {
        if (closed) return
        closed = true
        hideComposer()
        runCatching { if (capsule.isAttachedToWindow) wm.removeViewImmediate(capsule) }
    }
}
