package ir.sadteam.volume

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings

/**
 * باریکه خودش برگردد: بعد از روشن‌شدنِ گوشی، به‌روزرسانیِ برنامه، بازشدنِ قفل و
 * خاموش‌شدنِ حالتِ صرفه‌جوییِ باتری.
 * ۳۰ آذر (کاربر: «رو باتری‌سیور می‌ره خودش قطع می‌شه… بعضی اوقات بالا نمیاد»):
 * قبلاً فقط روشن‌شدنِ گوشی بود؛ اگر باتری‌سیور سرویس را می‌بست، تا بازکردنِ برنامه برنمی‌گشت.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Prefs(context).enabled) return
        if (intent.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED && Setup.powerSaveOn(context)) {
            return // تازه واردِ باتری‌سیور شده؛ برگشت هنگامِ خاموش‌شدنش است.
        }
        if (Settings.canDrawOverlays(context) || Setup.a11yEnabled(context)) {
            OverlayService.start(context)
        }
    }
}
