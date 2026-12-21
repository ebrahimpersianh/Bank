package ir.sadteam.volume

import android.Manifest
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * صفحه‌ی اول: فهرستِ اجازه‌ها (هر کدام یک دکمه، با تیک وقتی انجام شد) و دکمه‌ی روشن/خاموش.
 * همه‌ی اجازه‌ها اولِ کار گرفته می‌شوند تا دکمه هیچ‌وقت بسته نشود و بعد از روشن‌شدنِ گوشی بالا بیاید.
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var list: LinearLayout
    private lateinit var main: Button
    private lateinit var status: TextView
    private lateinit var showMe: Button
    private var batteryTaps = 0
    private val autostartSeen get() = getSharedPreferences("volume", Context.MODE_PRIVATE)
    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val green = Color.rgb(14, 169, 104)
    private val ink = Color.rgb(22, 32, 28)
    private val muted = Color.rgb(93, 107, 101)
    private val line = Color.rgb(214, 224, 220)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = Color.rgb(238, 243, 241)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(28), dp(20), dp(28))
            setBackgroundColor(Color.rgb(238, 243, 241))
        }
        root.addView(text("ولوم", 26f, ink, bold = true))
        root.addView(text("دکمه‌ی شناورِ صدا، جای دکمه‌های کناریِ گوشی.", 14f, muted).apply { setPadding(0, dp(4), 0, dp(20)) })
        root.addView(text("یک بار این‌ها را روشن کن تا دکمه همیشه بماند و بعد از خاموش‌وروشن‌شدنِ گوشی خودش بیاید:", 14f, ink).apply { setPadding(0, 0, 0, dp(12)) })

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)

        main = Button(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = round(green, dp(16))
            setOnClickListener { toggleMain() }
        }
        root.addView(main, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(54)).apply { topMargin = dp(20) })

        // ۱۳ آبان (گوشیِ کاربر: «معلوم نیست کجاست»): وضعیت + دکمه‌ی بیرون‌آوردنِ قرص.
        status = text("", 13.5f, muted).apply { gravity = Gravity.CENTER; setPadding(0, dp(12), 0, 0) }
        root.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        showMe = Button(this).apply {
            text = "نشانم بده کجاست"
            textSize = 15f
            isAllCaps = false
            setTextColor(green)
            background = round(Color.WHITE, dp(16), green)
            setOnClickListener { OverlayService.show(this@MainActivity) }
        }
        root.addView(showMe, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(10) })

        root.addView(
            text(
                "طرزِ کار: انگشت را روی باریکه‌ی کنارِ صفحه بالا و پایین بکش تا صدا کم و زیاد شود. " +
                    "زدن روی نیمه‌ی بالا یا پایینش، یک پله. دو بار زدن، بی‌صدا. " +
                    "نگه‌داشتن تا بلرزد، بعد بالا و پایین (یا به لبه‌ی دیگر) جابه‌جا می‌شود. وسطِ تماس صدای مکالمه را عوض می‌کند.",
                13f, muted,
            ).apply { setPadding(0, dp(18), 0, 0); setLineSpacing(0f, 1.35f) },
        )

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(238, 243, 241))
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        render()
        // اجازه‌ی اصلی داده شده و کاربر خاموشش نکرده → همین حالا روشن شود.
        // (اگر فقط دسترسی‌پذیری روشن باشد هم کافی است؛ میزبان را OverlayService.start انتخاب می‌کند.)
        if ((Setup.overlayOk(this) || Setup.a11yOk(this)) && prefs.enabled) {
            OverlayService.start(this)
        }
    }

    override fun onPause() {
        status.removeCallbacks(statusTick)
        super.onPause()
    }

    /**
     * امضای وضعیتِ اجازه‌ها؛ عوض‌شدنش یعنی ردیف‌ها باید تازه شوند.
     * ۳۰ آذر (بهینه‌سازیِ باتری): a11yOk وقتی سرویس زنده است همان‌جا true است و
     * هر ثانیه از مدیرِ دسترسی‌پذیری و تنظیماتِ گوشی پرس‌وجو نمی‌کند.
     */
    private fun stateSignature() = listOf(
        Setup.overlayOk(this), Setup.batteryOk(this), Setup.a11yOk(this),
        VolumeA11yService.running, Setup.powerSaveOn(this), prefs.enabled,
        OverlayService.isShowing(),
    ).joinToString(",")
    private var lastSignature = ""

    private fun render() {
        list.removeAllViews()
        row(
            "نمایش روی برنامه‌های دیگر", "بدونِ این، دکمه روی صفحه نمی‌آید.",
            Setup.overlayOk(this),
        ) { startActivity(Setup.overlayIntent(this)) }
        row(
            "بدونِ محدودیتِ باتری",
            "تا گوشی برای صرفه‌جویی، دکمه را نبندد." +
                if (Setup.powerSaveOn(this)) {
                    " ⚠️ حالتِ صرفه‌جوییِ باتریِ گوشی همین حالا روشن است و ممکن است دکمه را ببندد؛" +
                        " این ردیف و «اجرای خودکار» را روشن کن تا در باتری‌سیور هم بماند."
                } else "",
            Setup.batteryOk(this),
        ) { Setup.openBattery(this, preferList = batteryTaps++ > 0) }
        val autoDone = autostartSeen.getBoolean("autostart_opened", false)
        row(
            "اجرای خودکار", "تا بعد از خاموش‌وروشن‌کردنِ گوشی خودش بیاید. در صفحه‌ای که باز می‌شود «ولوم» را روشن کن.",
            autoDone, manual = true,
        ) {
            autostartSeen.edit().putBoolean("autostart_opened", true).apply()
            Setup.openAutostart(this)
        }
        if (Setup.isXiaomi()) {
            val popDone = autostartSeen.getBoolean("popup_opened", false)
            row(
                "پنجره در پس‌زمینه (شیائومی)", "در صفحه‌ای که باز می‌شود «نمایشِ پنجره‌های بازشو هنگامِ اجرا در پس‌زمینه» و «نمایش روی صفحه‌ی قفل» را روشن کن.",
                popDone, manual = true,
            ) {
                autostartSeen.edit().putBoolean("popup_opened", true).apply()
                Setup.openXiaomiPopup(this)
            }
        }
        // ۱۴ آبان (کاربر: «وسطِ تماس نبود»): صفحه‌ی تماس فقط پنجره‌ی دسترسی‌پذیری را نشان می‌دهد.
        val a11yOn = Setup.a11yOk(this)
        val a11yTried = autostartSeen.getBoolean("a11y_opened", false)
        row(
            "وسطِ تماس هم باشد",
            "در صفحه‌ای که باز می‌شود «ولوم» (یا «برنامه‌های نصب‌شده» ← «ولوم») را روشن کن. " +
                if (a11yOn && !VolumeA11yService.running) {
                    "روشن شده ولی گوشی هنوز وصلش نکرده (معمولاً باتری‌سیور)؛ ردیفِ باتری و اجرای خودکار را هم روشن کن."
                } else if (a11yTried && !a11yOn) {
                    "اگر خاکستری بود و نمی‌شد: تنظیمات ← برنامه‌ها ← ولوم ← سه‌نقطه‌ی بالا ← «اجازه‌ی تنظیماتِ محدود»، بعد برگرد و همین ردیف را بزن."
                } else "",
            a11yOn,
        ) {
            // ۳۰ آذر (کاربر: «فعال کردم ولی می‌گه دوباره فعال»): این دکمه همیشه صفحه‌ی
            // دسترسی‌پذیری را باز می‌کند؛ قبلاً یک بار در میان صفحه‌ی برنامه باز می‌شد و گیج می‌کرد.
            autostartSeen.edit().putBoolean("a11y_opened", true).apply()
            Setup.openA11y(this)
        }
        // ۱۳ آبان (کاربر: «اون دوتا اعلان بالا نیان»): اعلانِ خودمان را می‌شود خاموش کرد و دکمه می‌ماند؛
        // اعلانِ «Android System» مالِ خودِ گوشی است و فقط با نگه‌داشتنش خاموش می‌شود.
        val hideDone = autostartSeen.getBoolean("hide_opened", false)
        row(
            "پنهان کردنِ اعلان‌ها",
            "در صفحه‌ای که باز می‌شود اعلان‌های «ولوم» را خاموش کن؛ دکمه سرِ جایش می‌ماند. " +
                "اعلانِ «Android System… displaying over other apps» را هم در کشوی اعلان‌ها نگه دار (نزن!) و خاموشش کن.",
            hideDone, manual = true,
        ) {
            autostartSeen.edit().putBoolean("hide_opened", true).apply()
            Setup.openNotificationSettings(this)
        }
        val on = prefs.enabled && (Setup.overlayOk(this) || Setup.a11yOk(this))
        main.text = if (on) "خاموش کردنِ دکمه" else "روشن کردنِ دکمه"
        main.background = round(if (on) Color.rgb(120, 132, 127) else green, dp(16))
        showMe.visibility = if (on) View.VISIBLE else View.GONE
        lastSignature = stateSignature()
        status.removeCallbacks(statusTick)
        status.postDelayed(statusTick, 1000)
    }

    /**
     * وضعیتِ واقعیِ قرص، هر ثانیه تا وقتی این صفحه باز است.
     * ۳۰ آذر (کاربر: «فعال کردم ولی تنظیمات نشون نمی‌ده فعال شده»): قبلاً ردیف‌ها فقط
     * یک بار هنگامِ بازشدنِ صفحه خوانده می‌شدند و سرویسِ دسترسی‌پذیری با تأخیر وصل
     * می‌شود، پس تیک نمی‌خورد. حالا با عوض‌شدنِ هر وضعیت، ردیف‌ها خودشان تازه می‌شوند.
     */
    private val statusTick: Runnable = Runnable {
        if (stateSignature() != lastSignature) {
            render()
            return@Runnable
        }
        val on = prefs.enabled && (Setup.overlayOk(this) || Setup.a11yOk(this))
        status.text = when {
            !Setup.overlayOk(this) && !Setup.a11yOk(this) ->
                "اول «نمایش روی برنامه‌های دیگر» را روشن کن."
            !on -> "دکمه خاموش است."
            OverlayService.isShowing() -> "باریکه کنارِ صفحه است. اگر نمی‌بینی‌اش «نشانم بده» را بزن."
            Setup.a11yEnabled(this) && !VolumeA11yService.running ->
                "دسترسی‌پذیری روشن است ولی گوشی سرویس را بسته (معمولاً باتری‌سیور)؛ ردیفِ باتری و اجرای خودکار را چک کن."
            OverlayService.lastError != null -> "گوشی اجازه‌ی نمایشِ دکمه را نداد. ردیف‌های بالا را دوباره نگاه کن."
            else -> "در حالِ روشن‌شدن…"
        }
        status.postDelayed(statusTick, 1000)
    }

    private fun toggleMain() {
        if (!Setup.overlayOk(this) && !Setup.a11yOk(this)) {
            startActivity(Setup.overlayIntent(this))
            return
        }
        if (prefs.enabled) {
            prefs.enabled = false
            OverlayService.stop(this)
        } else {
            prefs.enabled = true
            // روشن‌کردن = همان لحظه وسطِ لبه بیرون بیاید تا کاربر ببیند کجاست.
            OverlayService.show(this)
        }
        render()
    }

    /** یک ردیفِ اجازه: عنوان و توضیح، و سمتِ چپ یا تیکِ سبز یا دکمه‌ی «روشن کن». */
    private fun row(title: String, desc: String, done: Boolean, manual: Boolean = false, action: () -> Unit) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = round(Color.WHITE, dp(16), line)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(title, 15f, ink, bold = true))
        texts.addView(text(desc, 12.5f, muted).apply { setPadding(0, dp(2), 0, 0); setLineSpacing(0f, 1.25f) })
        r.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val right: View = if (done && !manual) {
            text("✓", 20f, green, bold = true).apply { gravity = Gravity.CENTER }
        } else {
            Button(this).apply {
                text = if (manual && done) "دوباره" else if (manual) "باز کن" else "روشن کن"
                textSize = 13f
                isAllCaps = false
                setTextColor(if (manual && done) green else Color.WHITE)
                background = if (manual && done) round(Color.WHITE, dp(12), green) else round(green, dp(12))
                minWidth = 0; minimumWidth = 0
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { action() }
            }
        }
        r.addView(right, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginStart = dp(10) })
        list.addView(r, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        textDirection = View.TEXT_DIRECTION_RTL
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun round(fill: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radius.toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }
}
