package inc.`fun`.joyride

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import inc.`fun`.joyride.art.dp

/** Native, full-page provider setup matching Joyride's dark rounded visual language. */
internal class ProviderSetupView(
    context: Context,
    initialProvider: AiProviderStore.Provider,
    private val savedConfig: (AiProviderStore.Provider) -> AiProviderStore.Config?,
    private val onBack: () -> Unit,
    private val onSave: (AiProviderStore.Config) -> Unit,
    private val onTest: (AiProviderStore.Config, (Boolean, String) -> Unit) -> Unit,
    private val onLoadModels: (AiProviderStore.Provider, String, (List<AiProviderClient.ModelOption>?, String?) -> Unit) -> Unit
) : ScrollView(context) {
    private val providers = listOf(
        AiProviderStore.Provider.GEMINI,
        AiProviderStore.Provider.GROQ,
        AiProviderStore.Provider.OPENROUTER,
        AiProviderStore.Provider.ZOOMJO,
        AiProviderStore.Provider.CUSTOM
    )
    private var selected = initialProvider.takeIf { it in providers } ?: AiProviderStore.Provider.GEMINI
    private val providerButtons = linkedMapOf<AiProviderStore.Provider, TextView>()
    private val apiKey = editField("API Key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }
    private val model = AutoCompleteTextView(context).apply {
        hint = "مدل را انتخاب یا دستی وارد کن"
        textDirection = View.TEXT_DIRECTION_LTR
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setTextColor(Color.WHITE)
        setHintTextColor(0xff777780.toInt())
        textSize = 15f
        setSingleLine(true)
        threshold = 1
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setPadding(dp(15), dp(14), dp(15), dp(14))
        background = fieldBackground()
        setDropDownBackgroundDrawable(GradientDrawable().apply {
            setColor(0xff202027.toInt())
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), 0xff393943.toInt())
        })
    }
    private val baseUrl = editField("https://example.com/v1")
    private val baseUrlBlock = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val modelListButton = actionButton("دریافت فهرست مدل‌ها", primary = false)
    private val testButton = actionButton("تست API", primary = false)
    private val saveButton = actionButton("ذخیره و ادامه", primary = true)
    private val statusDot = TextView(context).apply {
        text = "●"
        textSize = 15f
        setTextColor(0xff777780.toInt())
    }
    private val statusText = TextView(context).apply {
        text = "هنوز اتصالی بررسی نشده است."
        textSize = 13f
        setTextColor(0xffb6b6bf.toInt())
        includeFontPadding = false
    }
    private val formError = TextView(context).apply {
        textSize = 12f
        setTextColor(0xffff7777.toInt())
        visibility = GONE
    }

    init {
        isFillViewport = true
        clipToPadding = false
        setBackgroundColor(Color.BLACK)
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(26), dp(8), dp(26), dp(28))
        }
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val back = TextView(context).apply {
            text = "‹   بازگشت"
            textSize = 16f
            setTextColor(0xffd5d5dc.toInt())
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            setOnClickListener { onBack() }
        }
        content.addView(back, LinearLayout.LayoutParams(-1, dp(46)))
        content.addView(title("اتصال به هوش مصنوعی"), topMargin(5))
        content.addView(body("ارائه‌دهنده را انتخاب کن و با کلید API خودت متصل شو."), topMargin(8))
        val introCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(dp(15), dp(13), dp(15), dp(13))
            addView(sectionTitle("اتصال مستقل از حساب ChatGPT"))
            addView(body("کلید API فقط روی دستگاه و به‌صورت رمزگذاری‌شده ذخیره می‌شود."), topMargin(5))
        }
        content.addView(introCard, topMargin(18))

        content.addView(sectionTitle("پلتفرم"), topMargin(24))
        val grid = GridLayout(context).apply { columnCount = 2; useDefaultMargins = false }
        providers.forEachIndexed { index, provider ->
            val button = TextView(context).apply {
                text = AiProviderStore.label(provider)
                gravity = Gravity.CENTER
                textSize = 14f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(10), dp(13), dp(10), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener { selectProvider(provider) }
            }
            providerButtons[provider] = button
            val params = GridLayout.LayoutParams(
                GridLayout.spec(index / 2, 1f), GridLayout.spec(index % 2, 1f)
            ).apply {
                width = 0
                height = dp(54)
                setMargins(if (index % 2 == 0) 0 else dp(5), dp(5), if (index % 2 == 0) dp(5) else 0, dp(5))
            }
            grid.addView(button, params)
        }
        content.addView(grid, topMargin(6))

        content.addView(sectionTitle("کلید API"), topMargin(18))
        content.addView(apiKey, topMargin(8).apply { height = dp(52) })
        content.addView(sectionTitle("مدل"), topMargin(17))
        content.addView(model, topMargin(8).apply { height = dp(52) })
        content.addView(body("برای کنترل صفحه، مدل انتخابی باید ورودی تصویر (Vision) را پشتیبانی کند."), topMargin(6))
        val modelNote = body("پیشنهادهای رایگان Gemini: 3.8 Flash و 3.5 Flash-Lite. پیشنهادهای رایگان OpenRouter: Gemma 4 26B A4B و Gemma 4 31B. این فهرست‌ها برای مدل‌های دارای ورودی تصویر محدود شده‌اند؛ سهمیه و دسترس‌پذیری رایگان ممکن است تغییر کند.")
        content.addView(modelNote, topMargin(6))
        content.addView(modelListButton, topMargin(9).apply { height = dp(46) })

        baseUrlBlock.addView(sectionTitle("آدرس API"))
        baseUrlBlock.addView(baseUrl, topMargin(8).apply { height = dp(52) })
        baseUrlBlock.addView(body("آدرس باید HTTPS باشد و با قالب Chat Completions سازگار باشد."), topMargin(6))
        content.addView(baseUrlBlock, topMargin(17))

        val statusCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(dp(15), dp(14), dp(15), dp(14))
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(statusDot, LinearLayout.LayoutParams(dp(24), -2))
                addView(sectionTitle("وضعیت اتصال"), LinearLayout.LayoutParams(0, -2, 1f))
            }
            addView(header)
            addView(statusText, topMargin(7))
        }
        content.addView(statusCard, topMargin(20))
        content.addView(testButton, topMargin(10).apply { height = dp(50) })
        content.addView(formError, topMargin(7))
        content.addView(saveButton, topMargin(16).apply { height = dp(56) })
        content.addView(body("پس از شروع جلسه، میکروفون به‌صورت خودکار فعال می‌شود. با دکمهٔ شناور می‌توانی آن را روشن یا خاموش کنی. صدای گفتار برای تشخیص متن به سرویس گفتار اندروید می‌رود و تصویر صفحه و متن فرمان به سرویس هوش مصنوعی انتخاب‌شده ارسال می‌شود."), topMargin(14))

        modelListButton.setOnClickListener { loadModels() }
        testButton.setOnClickListener { testApi() }
        saveButton.setOnClickListener { save() }
        selectProvider(selected)
    }

    private fun selectProvider(provider: AiProviderStore.Provider) {
        selected = provider
        providerButtons.forEach { (kind, view) ->
            val active = kind == provider
            view.background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (active) 0xffe6e6e6.toInt() else 0xff1d1d24.toInt())
                setStroke(dp(1), if (active) 0xffe6e6e6.toInt() else 0xff383841.toInt())
            }
            view.setTextColor(if (active) 0xff111116.toInt() else 0xffe2e2e8.toInt())
        }
        val saved = savedConfig(provider)
        apiKey.setText(saved?.apiKey.orEmpty())
        model.setText(saved?.model ?: AiProviderStore.defaultModel(provider), false)
        baseUrl.setText(saved?.baseUrl?.takeIf { it.isNotBlank() } ?: AiProviderStore.defaultBaseUrl(provider))
        val customUrl = provider == AiProviderStore.Provider.ZOOMJO || provider == AiProviderStore.Provider.CUSTOM
        baseUrlBlock.visibility = if (customUrl) VISIBLE else GONE
        modelListButton.visibility = if (provider == AiProviderStore.Provider.GEMINI ||
            provider == AiProviderStore.Provider.GROQ || provider == AiProviderStore.Provider.OPENROUTER) VISIBLE else GONE
        modelListButton.text = when (provider) {
            AiProviderStore.Provider.GEMINI -> "مدل‌های پیشنهادی و در دسترس Gemini"
            AiProviderStore.Provider.GROQ -> "دریافت فهرست مدل‌های Groq"
            AiProviderStore.Provider.OPENROUTER -> "فهرست مدل‌های رایگان Vision"
            else -> "دریافت فهرست مدل‌ها"
        }
        when (provider) {
            AiProviderStore.Provider.GEMINI -> model.hint = "مثلاً gemini-… یا انتخاب از فهرست"
            AiProviderStore.Provider.GROQ -> model.hint = "شناسه مدل بینایی Groq را وارد یا انتخاب کن"
            AiProviderStore.Provider.OPENROUTER -> model.hint = "Gemma 4 رایگان با پشتیبانی تصویر"
            else -> model.hint = "شناسه مدل سرویس را وارد کن"
        }
        setStatus(
            if (saved != null) null else false,
            if (saved != null) "تنظیمات این سرویس ذخیره شده است؛ برای بررسی اتصال، «تست API» را بزن."
            else "برای این سرویس هنوز تنظیماتی ذخیره نشده است."
        )
        formError.visibility = GONE
        model.setAdapter(null)
    }

    private fun loadModels() {
        val key = apiKey.text.toString().trim()
        if (key.isBlank()) {
            showError("ابتدا API Key را وارد کن.")
            return
        }
        modelListButton.isEnabled = false
        modelListButton.text = "در حال دریافت فهرست…"
        setStatus(null, "در حال دریافت فهرست مدل‌ها از سرویس…")
        onLoadModels(selected, key) { models, error ->
            modelListButton.isEnabled = true
            modelListButton.text = when (selected) {
                AiProviderStore.Provider.GEMINI -> "مدل‌های پیشنهادی و در دسترس Gemini"
                AiProviderStore.Provider.GROQ -> "دریافت فهرست مدل‌های Groq"
                AiProviderStore.Provider.OPENROUTER -> "فهرست مدل‌های رایگان Vision"
                else -> "دریافت فهرست مدل‌ها"
            }
            if (models == null) {
                setStatus(false, error ?: "دریافت فهرست مدل‌ها ناموفق بود.")
                return@onLoadModels
            }
            val adapter = ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, models)
            model.setAdapter(adapter)
            model.setOnItemClickListener { parent, _, position, _ ->
                val option = parent.getItemAtPosition(position) as? AiProviderClient.ModelOption
                if (option != null) model.setText(option.id, false)
            }
            if (models.isNotEmpty()) {
                model.showDropDown()
                setStatus(true, "${models.size} مدل دریافت شد؛ مدل‌های برچسب‌خورده رایگان پیشنهاد شده‌اند. می‌توانی شناسه را دستی هم وارد کنی.")
            } else setStatus(false, "مدل رایگان Vision در دسترس پیدا نشد؛ شناسه را دستی وارد کن.")
        }
    }

    private fun testApi() {
        val config = readConfig() ?: return
        testButton.isEnabled = false
        testButton.text = "در حال آزمایش…"
        setStatus(null, "در حال ارسال درخواست آزمایشی به API…")
        onTest(config) { success, message ->
            testButton.isEnabled = true
            testButton.text = "تست API"
            setStatus(success, message)
        }
    }

    private fun save() {
        val config = readConfig() ?: return
        formError.visibility = GONE
        onSave(config)
    }

    private fun readConfig(): AiProviderStore.Config? {
        val key = apiKey.text.toString().trim()
        val modelId = model.text.toString().trim().removePrefix("models/")
        val url = when (selected) {
            AiProviderStore.Provider.GROQ, AiProviderStore.Provider.OPENROUTER -> AiProviderStore.defaultBaseUrl(selected)
            else -> baseUrl.text.toString().trim().trimEnd('/')
        }
        when {
            key.isBlank() -> showError("API Key را وارد کن.")
            modelId.isBlank() -> showError("مدل را از فهرست انتخاب یا دستی وارد کن.")
            (selected == AiProviderStore.Provider.ZOOMJO || selected == AiProviderStore.Provider.CUSTOM) &&
                !url.startsWith("https://", true) -> showError("آدرس API معتبر با HTTPS وارد کن.")
            else -> return AiProviderStore.Config(selected, key, modelId, url)
        }
        return null
    }

    private fun showError(message: String) {
        formError.text = message
        formError.visibility = VISIBLE
    }

    private fun setStatus(ok: Boolean?, message: String) {
        statusText.text = message
        statusDot.setTextColor(when (ok) {
            true -> 0xff49c78b.toInt()
            false -> 0xffff7777.toInt()
            null -> 0xffe0b45c.toInt()
        })
    }

    private fun title(text: String) = TextView(context).apply {
        this.text = text
        textSize = 26f
        letterSpacing = -0.015f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.WHITE)
        includeFontPadding = false
    }

    private fun body(text: String) = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTextColor(0xffa4a4ae.toInt())
        includeFontPadding = false
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun sectionTitle(text: String) = TextView(context).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(0xffd2d2da.toInt())
        includeFontPadding = false
    }

    private fun editField(hintText: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(context).apply {
        hint = hintText
        textDirection = View.TEXT_DIRECTION_LTR
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setTextColor(Color.WHITE)
        setHintTextColor(0xff777780.toInt())
        textSize = 15f
        setSingleLine(true)
        inputType = type
        setPadding(dp(15), dp(14), dp(15), dp(14))
        background = fieldBackground()
    }

    private fun fieldBackground() = GradientDrawable().apply {
        setColor(0xff19191f.toInt())
        cornerRadius = dp(13).toFloat()
        setStroke(dp(1), 0xff35353e.toInt())
    }

    private fun cardBackground() = GradientDrawable().apply {
        setColor(0xff17171d.toInt())
        cornerRadius = dp(15).toFloat()
        setStroke(dp(1), 0xff33333c.toInt())
    }

    private fun actionButton(text: String, primary: Boolean) = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 15f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(if (primary) 0xff101015.toInt() else 0xffededf2.toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(if (primary) 0xffe6e6e6.toInt() else 0xff24242c.toInt())
            setStroke(dp(1), if (primary) 0xffe6e6e6.toInt() else 0xff3a3a45.toInt())
        }
        isClickable = true
        isFocusable = true
    }

    private fun dp(value: Int) = context.dp(value)
    private fun topMargin(value: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(value) }
}
