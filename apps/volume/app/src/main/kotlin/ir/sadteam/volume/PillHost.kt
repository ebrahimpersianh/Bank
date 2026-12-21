package ir.sadteam.volume

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * باریکه‌ی صدا روی صفحه. هم [OverlayService] (پنجره‌ی معمولی) و هم [VolumeA11yService]
 * (پنجره‌ی دسترسی‌پذیری که وسطِ تماس هم دیده می‌شود) از همین استفاده می‌کنند.
 *
 * ۱۴ آبان (کاربر): همیشه همان باریکه‌ی کنارِ صفحه است و هیچ‌وقت بیرون نمی‌آید.
 * - کشیدنِ بالا/پایین روی باریکه → صدا کم و زیاد
 * - زدن روی نیمه‌ی بالا/پایین → یک پله
 * - دو بار زدن → بی‌صدا / برگشت
 * - نگه‌داشتن تا بلرزد → جابه‌جا کردن در طولِ لبه (یا بردن به لبه‌ی دیگر)
 *
 * [context] باید خودِ سرویس باشد تا نوعِ پنجره‌ی دسترسی‌پذیری پذیرفته شود.
 */
class PillHost(private val context: Context, private val windowType: Int) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val volume = Volume(context)
    private val prefs = Prefs(context)
    private val handler = Handler(Looper.getMainLooper())

    // ۳۰ آذر (کاربر: «دوتا خط هست، یکی وسط یکی پایین‌تر»): نما و پارامترهایش فقط یک بار
    // ساخته می‌شوند و همیشه همان یکی دوباره اضافه می‌شود. قبلاً هر بار که گوشی لحظه‌ای
    // پنجره را «چسبیده» نشان نمی‌داد (درست بعد از addView یا هنگامِ عوض‌شدنِ پنجره)،
    // نمای تازه‌ای ساخته و اضافه می‌شد بی‌آن‌که قبلی برداشته شود؛ پس دو باریکه می‌ماند:
    // یکی سرِ جای ذخیره‌شده و یکی وسط (وقتی «نشانم بده» فقط نمای تازه را وسط می‌برد).
    private var view: PillView? = null
    private var lp: WindowManager.LayoutParams? = null
    var added = false
        private set
    private var addedAtMs = 0L
    private var displayListenerRegistered = false

    private val density get() = context.resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).roundToInt()

    /** باریکه واقعاً به صفحه چسبیده است؟ (گوشی گاهی پنجره را بی‌خبر برمی‌دارد) */
    val attached: Boolean get() = added && view?.isAttachedToWindow == true

    private var removing = false

    /** true = روی صفحه آمد. در هر لحظه فقط یک باریکه در کلِ برنامه روی صفحه است. */
    @SuppressLint("ClickableViewAccessibility")
    fun add(): Boolean = synchronized(LOCK) {
        // همین میزبان از قبل روی صفحه است (یا تازه اضافه شده و چسبیدنش هنوز گزارش نشده):
        // دوباره اضافه نکن، وگرنه باریکه‌ی دوم ساخته می‌شود.
        if (activeHost === this && added &&
            (attached || SystemClock.uptimeMillis() - addedAtMs < ATTACH_GRACE_MS)
        ) return@synchronized true
        // میزبانِ دیگر (پنجره‌ی معمولی/دسترسی‌پذیری) اگر باریکه‌اش روی صفحه است،
        // همان لحظه و هم‌زمان برداشته شود؛ تحویلِ بینِ دو سرویس نباید دو باریکه نشان دهد.
        activeHost?.takeIf { it !== this }?.removeLocked()
        // اگر گوشی پنجره‌ی قبلیِ همین میزبان را بی‌خبر برداشته، اول همان نمای قبلی را
        // از پنجره‌ساز پاک کن (اگر هنوز آن‌جا باشد واقعاً برداشته می‌شود)، بعد دوباره اضافه کن.
        if (added) detachFromWindow()
        removing = false
        val v = view ?: PillView(context).also { view = it }
        landscape = isLandscape()
        v.onLeft = prefs.left(landscape)
        val params = lp ?: WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // LEFT نه START: مختصات در گوشیِ فارسی هم از چپ شمرده شود.
            gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }.also { lp = it }
        params.y = savedY()
        params.x = edgeX()
        v.setOnTouchListener { _, e -> onTouch(e) }
        if (!listenersSet) {
            listenersSet = true
            // کشیدنِ بالا/پایین نباید «برگشتِ» اشاره‌ای گوشی را فعال کند.
            v.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                if (Build.VERSION.SDK_INT >= 29) {
                    view.systemGestureExclusionRects = listOf(Rect(0, 0, view.width, view.height))
                }
            }
            v.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: android.view.View) {}
                override fun onViewDetachedFromWindow(view: android.view.View) {
                    if (!removing) {
                        added = false
                        if (activeHost === this@PillHost) activeHost = null
                    }
                }
            })
        }
        // بعضی گوشی‌ها (شیائومی) بی اجازه خطا می‌دهند؛ برنامه نباید بسته شود.
        // «از قبل اضافه شده» یعنی همان یک باریکه سرِ جایش است، نه خطا.
        added = try {
            wm.addView(v, params)
            true
        } catch (e: IllegalStateException) {
            true
        } catch (e: Exception) {
            false
        }
        if (added) {
            addedAtMs = SystemClock.uptimeMillis()
            activeHost = this
            refresh()
            if (!displayListenerRegistered) {
                displayListenerRegistered =
                    runCatching { displays.registerDisplayListener(displayListener, handler) }.isSuccess
            }
        }
        added
    }

    private var listenersSet = false

    /** برداشتنِ نمای همین میزبان از پنجره‌ساز، اگر هنوز آن‌جا باشد. */
    private fun detachFromWindow() {
        val v = view ?: return
        val wasRemoving = removing
        removing = true
        runCatching { wm.removeViewImmediate(v) }
        removing = wasRemoving
        added = false
    }

    fun remove() = synchronized(LOCK) { removeLocked() }

    private fun removeLocked() {
        removing = true
        handler.removeCallbacksAndMessages(null)
        if (displayListenerRegistered) {
            runCatching { displays.unregisterDisplayListener(displayListener) }
            displayListenerRegistered = false
        }
        // فقط نمای خودِ همین میزبان برداشته می‌شود؛ اگر میزبانِ فعال آن یکی است، دست نمی‌خورد.
        detachFromWindow()
        if (activeHost === this) activeHost = null
    }

    /** «نشانم بده»: وسطِ لبه، و یک لحظه پررنگ. */
    fun show() {
        // اگر باریکه‌ی میزبانِ دیگر روی صفحه است، اول همان یکی برداشته و این یکی بیاید؛
        // وسط‌بردن فقط روی همان تک‌باریکه انجام می‌شود.
        if (activeHost !== this || !added) {
            if (!add()) return
        }
        val v = view ?: return
        val params = lp ?: return
        params.y = (screenH() - pillH()) / 2
        savePosition()
        runCatching { wm.updateViewLayout(v, params) }
        v.active = true
        handler.postDelayed({ if (added) v.active = false }, 1500)
        refresh()
    }

    fun onConfigurationChanged() {
        applyPosition()
        // بعضی گوشی‌ها اندازه‌ی تازه‌ی صفحه را کمی دیرتر می‌دهند.
        handler.postDelayed({ applyPosition() }, 300)
    }

    // ── جای دستگیره، جدا برای عمودی و افقی (۱۹ آبان، خواسته‌ی کاربر) ─────────────────

    private var landscape = false
    private val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            // ۳۰ آذر (بهینه‌سازیِ باتری): این با تغییرِ روشنایی هم صدا زده می‌شود؛
            // چکِ ارزان از اندازه‌های آماده‌ی خودِ برنامه، بدونِ پرس‌وجو از پنجره‌ساز.
            val m = context.resources.displayMetrics
            if ((m.widthPixels > m.heightPixels) != landscape) onConfigurationChanged()
        }
    }

    private fun isLandscape() = screenW() > screenH()

    private fun savedY(): Int {
        val f = prefs.yFrac(landscape)
        val legacy = prefs.y
        val frac = when {
            f >= 0f -> f
            !landscape && legacy >= 0 && screenH() > 0 -> legacy.toFloat() / maxY().coerceAtLeast(1)
            else -> 0.38f
        }
        return (frac.coerceIn(0f, 1f) * maxY()).roundToInt()
    }

    private fun savePosition() {
        val params = lp ?: return
        prefs.setYFrac(landscape, params.y.toFloat() / maxY().coerceAtLeast(1))
    }

    private fun applyPosition() {
        if (!added || moving) return
        val v = view ?: return
        val params = lp ?: return
        landscape = isLandscape()
        v.onLeft = prefs.left(landscape)
        params.y = savedY()
        params.x = edgeX()
        runCatching { wm.updateViewLayout(v, params) }
    }

    private fun screenW(): Int = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.width() else context.resources.displayMetrics.widthPixels
    private fun screenH(): Int = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.height() else context.resources.displayMetrics.heightPixels
    private fun pillW() = dp(PillView.WIDTH_DP)
    private fun pillH() = dp(PillView.HEIGHT_DP)
    private fun maxY() = (screenH() - pillH()).coerceAtLeast(0)
    private fun edgeX() = if (prefs.left(landscape)) 0 else screenW() - pillW()

    private fun refresh() {
        val v = view ?: return
        v.level = volume.level()
        v.muted = volume.isMuted()
    }

    // ── لمس ──────────────────────────────────────────────────────────────────────

    private var downX = 0f
    private var downY = 0f
    private var startY = 0
    private var startVol = 0
    private var sliding = false
    private var moving = false
    private var lastTapAt = 0L
    private var pendingTap: Runnable? = null

    private val holdRunnable = Runnable {
        if (!sliding) {
            moving = true
            view?.moving = true
            buzz()
        }
    }

    private fun onTouch(e: MotionEvent): Boolean {
        val view = view ?: return false
        val lp = lp ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                volume.beginGesture()
                downX = e.rawX; downY = e.rawY
                startY = lp.y
                startVol = volume.current()
                sliding = false
                moving = false
                view.active = true
                refresh()
                handler.postDelayed(holdRunnable, HOLD_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = e.rawY - downY
                if (moving) {
                    lp.y = (startY + dy).roundToInt().coerceIn(0, maxY())
                    runCatching { wm.updateViewLayout(view, lp) }
                    return true
                }
                if (!sliding && abs(dy) > dp(SLOP_DP)) {
                    sliding = true
                    handler.removeCallbacks(holdRunnable)
                }
                if (sliding) {
                    // خط پیوسته همراهِ انگشت می‌رود؛ صدای واقعی پله‌پله دنبالش.
                    val moved = -dy / dp(STEP_DP)
                    view.dragLevel((startVol - volume.minIndex() + moved) / volume.range())
                    val target = startVol + moved.roundToInt()
                    if (target != volume.current()) {
                        volume.set(target)
                        view.muted = volume.isMuted()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(holdRunnable)
                view.active = false
                if (moving) {
                    moving = false
                    view.moving = false
                    // انگشت تا نیمه‌ی دیگرِ صفحه رفته → لبه‌ی دیگر.
                    prefs.setLeft(landscape, e.rawX < screenW() / 2f)
                    view.onLeft = prefs.left(landscape)
                    savePosition()
                    lp.x = edgeX()
                    runCatching { wm.updateViewLayout(view, lp) }
                } else if (!sliding && e.actionMasked == MotionEvent.ACTION_UP) {
                    onTap(e.y < view.height / 2f)
                } else if (sliding) {
                    refresh()
                }
                volume.endGesture()
            }
        }
        return true
    }

    /** یک بار زدن = یک پله؛ دو بار زدن (کمتر از [DOUBLE_TAP_MS]) = بی‌صدا. */
    private fun onTap(upperHalf: Boolean) {
        val now = SystemClock.uptimeMillis()
        pendingTap?.let { handler.removeCallbacks(it) }
        if (now - lastTapAt < DOUBLE_TAP_MS) {
            lastTapAt = 0L
            pendingTap = null
            volume.toggleMute()
            refresh()
            return
        }
        lastTapAt = now
        val r = Runnable {
            volume.step(if (upperHalf) 1 else -1)
            refresh()
        }
        pendingTap = r
        handler.postDelayed(r, DOUBLE_TAP_MS)
    }

    private fun buzz() {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        // ۱۸ آبان (کاربر: «نگه می‌دارم ویبره نمی‌زند»): شیائومی لرزشِ ساده‌ی سرویسِ پس‌زمینه را
        // گاهی نادیده می‌گیرد؛ هم لرزشِ لمسیِ خودِ نما و هم لرزشِ «لمسی»ِ صریح و قوی‌تر.
        runCatching {
            @Suppress("DEPRECATION")
            view?.performHapticFeedback(
                android.view.HapticFeedbackConstants.LONG_PRESS,
                android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING,
            )
        }
        runCatching {
            val effect = VibrationEffect.createOneShot(60, 255)
            if (Build.VERSION.SDK_INT >= 33) {
                v?.vibrate(effect, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_TOUCH))
            } else {
                v?.vibrate(effect)
            }
        }
    }

    private companion object {
        /** تنها میزبانی که باریکه‌اش الان روی صفحه است؛ دومی همیشه اولی را برمی‌دارد. */
        @Volatile var activeHost: PillHost? = null
        val LOCK = Any()
        /** بعد از addView چسبیدنِ نما کمی طول می‌کشد؛ در این مدت دوباره اضافه نمی‌شود. */
        const val ATTACH_GRACE_MS = 1500L
        const val HOLD_MS = 600L
        const val DOUBLE_TAP_MS = 280L
        const val STEP_DP = 14f
        const val SLOP_DP = 10f
    }
}
