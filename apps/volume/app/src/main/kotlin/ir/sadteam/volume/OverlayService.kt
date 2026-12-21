package ir.sadteam.volume

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.WindowManager

/**
 * باریکه‌ی صدا با پنجره‌ی معمولیِ «نمایش روی برنامه‌های دیگر».
 * اگر [VolumeA11yService] روشن باشد، این کنار می‌رود: آن یکی وسطِ تماس هم دیده می‌شود
 * (صفحه‌ی تماسِ گوشی پنجره‌های معمولی را پنهان می‌کند).
 */
class OverlayService : Service() {

    private lateinit var host: PillHost
    private lateinit var prefs: Prefs

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        instance = this
        host = PillHost(this, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        goForeground()
        if (VolumeA11yService.running || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        addPill()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || VolumeA11yService.running || !prefs.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        // add() خودش چک می‌کند: اگر چسبیده باشد کاری نمی‌کند، اگر گوشی برداشته باشد برمی‌گرداند.
        if (Settings.canDrawOverlays(this)) addPill()
        if (intent?.action == ACTION_SHOW) host.show()
        return START_STICKY
    }

    private fun addPill() {
        val ok = host.add()
        lastError = if (ok) null else "add_failed"
        showing = ok
    }

    /** اگر کاربر برنامه را از فهرستِ اخیر کنار زد، دوباره بالا بیا. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // اگر میزبانِ باریکه دسترسی‌پذیری است، کنارزدنِ برنامه نباید پنجره‌ی معمولی را روشن کند.
        if (prefs.enabled && !Setup.a11yEnabled(this)) start(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        host.remove()
        showing = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        host.onConfigurationChanged()
    }

    // ── اعلانِ ثابت (اندروید بدونِ آن سرویس را می‌بندد) ──────────────────────────────

    private fun goForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "دکمه‌ی صدا", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                description = "تا وقتی این اعلان هست، دکمه‌ی صدا روی صفحه می‌ماند."
            },
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle("دکمه‌ی صدا روشن است")
            .setContentText("برای تنظیمات بزن")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        }.onFailure { lastError = "fg_failed" }
    }

    companion object {
        private const val CHANNEL = "pill"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "ir.sadteam.volume.STOP"
        const val ACTION_SHOW = "ir.sadteam.volume.SHOW"

        /** برای صفحه‌ی اصلی: دکمه الان روی صفحه است؟ */
        @Volatile var showing = false
        @Volatile var lastError: String? = null
        @Volatile private var instance: OverlayService? = null
        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        private val FALLBACK_TOKEN = Any()

        /**
         * روشن کردن. میزبانِ اصلی دسترسی‌پذیری است (وسطِ تماس هم دیده می‌شود).
         * ۳۰ آذر (کاربر: «خودش قطع میشه، خاموش روشن میشه، بعضی اوقات بالا نمیاد»):
         * اگر دسترسی‌پذیری در تنظیمات روشن است ولی سرویس هنوز وصل نشده، فوری پنجره‌ی
         * معمولی روشن نمی‌شود (رفت‌وبرگشتِ دو میزبان باریکه را خاموش‌وروشن می‌کرد)؛
         * کمی صبر می‌شود و فقط اگر گوشی سرویس را وصل نکرد، پنجره‌ی معمولی پشتیبان می‌شود.
         */
        fun start(context: Context) {
            if (VolumeA11yService.running) {
                VolumeA11yService.instance?.ensurePill()
                return
            }
            if (Setup.a11yEnabled(context)) {
                val app = context.applicationContext
                // ۳۰ آذر (بهینه‌سازیِ باتری): بازشدنِ قفل و بازشدنِ برنامه هر کدام یکی از این
                // بررسی‌های تأخیری می‌گذاشتند؛ فقط یکی در صف بماند، نه چندتا روی هم.
                handler.removeCallbacksAndMessages(FALLBACK_TOKEN)
                handler.postDelayed({
                    if (!VolumeA11yService.running && Prefs(app).enabled &&
                        Settings.canDrawOverlays(app)
                    ) {
                        runCatching {
                            app.startForegroundService(Intent(app, OverlayService::class.java))
                        }
                    }
                }, FALLBACK_TOKEN, 2500)
                return
            }
            runCatching { context.startForegroundService(Intent(context, OverlayService::class.java)) }
        }

        fun show(context: Context) {
            if (VolumeA11yService.running) {
                VolumeA11yService.instance?.let { it.ensurePill(); it.showPill() }
                return
            }
            if (Setup.a11yEnabled(context)) { start(context); return }
            val i = Intent(context, OverlayService::class.java).setAction(ACTION_SHOW)
            runCatching { context.startForegroundService(i) }
        }

        fun stop(context: Context) {
            VolumeA11yService.instance?.hidePill()
            // stopService نه startService با ACTION_STOP: دومی وقتی سرویس خواب است
            // اول آن را بیدار و باریکه را یک لحظه نشان می‌داد، بعد خاموش می‌کرد.
            runCatching { context.stopService(Intent(context, OverlayService::class.java)) }
        }

        /** باریکه الان واقعاً روی صفحه چسبیده است (از هر کدام از دو راه)؟ */
        fun isShowing() = instance?.host?.attached == true ||
            VolumeA11yService.instance?.pillShowing == true
    }
}
