package ir.sadteam.loancalc.notifications

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dagger.hilt.android.AndroidEntryPoint
import ir.sadteam.loancalc.core.BankSmsParser
import ir.sadteam.loancalc.core.smsDedupeFingerprint
import ir.sadteam.loancalc.core.JalaliCalendar
import ir.sadteam.loancalc.core.MerchantCategoryGuesser
import ir.sadteam.loancalc.core.TransactionType
import ir.sadteam.loancalc.ui.jibak.faDigits
import ir.sadteam.loancalc.core.fmt
import ir.sadteam.loancalc.ui.jibak.rialToToman
import ir.sadteam.loancalc.data.AccountRepository
import ir.sadteam.loancalc.data.InboxRepository
import ir.sadteam.loancalc.data.ParsingRuleRepository
import ir.sadteam.loancalc.data.db.InboxMessageEntity
import ir.sadteam.loancalc.data.prefs.UiPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * خوندنِ خودکارِ **اعلانِ** اپ‌های بانکی و ثبتِ خودکارِ تراکنش.
 *
 * **چرا لازم شد**: بانک‌های دیجیتال (بلوبانک و…) اصلاً پیامک نمی‌فرستن و فقط اعلانِ درون‌اپی
 * می‌دن، پس [BankSmsReceiver] براشون بی‌فایده‌ست - خواسته‌ی صریحِ کاربر.
 *
 * **مغزِ تشخیص همون [BankSmsParser]ِ پیامکه** - از صفر نوشته نشد. متنِ اعلان (عنوان + متن) به هم
 * چسبونده و به همون پارسر داده می‌شه؛ الگوهای «برداشت/واریز + مبلغ» تو هر دو کانال یکسانن.
 *
 * **حریمِ خصوصی (مهم برای بازبینِ استور)**:
 * - پیش‌فرض کاملاً خاموشه ([UiPrefs.notifAutoImportEnabled]).
 * - حتی وقتی روشنه، **فقط اعلانِ اپ‌هایی خونده می‌شه که خودِ کاربر تو تنظیمات انتخاب کرده**
 *   ([UiPrefs.notifAutoImportPackages]) - نه همه‌ی اپ‌ها. اگه لیست خالی باشه هیچ کاری نمی‌کنه.
 * - هیچ داده‌ای هیچ‌جا فرستاده نمی‌شه؛ فقط یه تراکنشِ محلی ساخته می‌شه که مثلِ هر تراکنشِ دیگه
 *   قابلِ‌حذف/ویرایشه.
 * - مجوزش (`BIND_NOTIFICATION_LISTENER_SERVICE`) دیالوگِ Runtime نداره؛ کاربر باید دستی از
 *   تنظیماتِ گوشی بده - دکمه‌ش تو صفحه‌ی تنظیماتِ اپه.
 *
 * ⚠️ تشخیصِ حساب همون ترتیبِ [BankSmsReceiver]ه با یه تفاوت: به‌جای سرشماره‌ی پیامک، **بسته‌نامِ
 * اپ** به حساب وصل می‌شه (فیلدِ `smsSender` همون حساب می‌تونه بسته‌نام هم باشه) - و اگه پیدا نشد،
 * چهار رقمِ آخرِ کارت. عمداً به «حسابِ اول» فال‌بک نمی‌کنه چون بر خلافِ پیامک، اینجا کاربر ممکنه
 * چند اپِ بانکی انتخاب کرده باشه و حدسِ اشتباه پول رو رو حسابِ اشتباه بشونه.
 */
@AndroidEntryPoint
class BankNotificationListener : NotificationListenerService() {

    @Inject lateinit var accountRepository: AccountRepository

    @Inject lateinit var inboxRepository: InboxRepository

    @Inject lateinit var parsingRuleRepository: ParsingRuleRepository

    @Inject lateinit var uiPrefs: UiPrefs

    @Inject lateinit var authPrefs: ir.sadteam.loancalc.data.prefs.AuthPrefs

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 🚨 (۱۴ مهر) بعد از نصبِ نسخه‌ی تازه، اندروید گاهی سرویسِ خواندنِ اعلان را دوباره وصل
    // نمی‌کند تا کاربر مجوز را خاموش/روشن کند - یعنی «قبلاً درجا می‌فهمید، حالا نه». هر قطعی
    // فوراً درخواستِ اتصالِ دوباره می‌دهد؛ شروعِ برنامه هم همین را صدا می‌زند ([requestRebind]).
    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        NotifDebugLog.markConnected(applicationContext)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
        requestRebind(applicationContext)
    }

    companion object {
        /** همین حالا سیستم سرویس را وصل نگه داشته؟ (در حافظه - با مرگِ پروسه صفر می‌شود.) */
        @Volatile var connected = false

        private fun granted(context: android.content.Context) = runCatching {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        }.getOrDefault(false)

        fun requestRebind(context: android.content.Context) {
            runCatching {
                if (granted(context) && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    NotificationListenerService.requestRebind(android.content.ComponentName(context, BankNotificationListener::class.java))
                }
            }
        }

        /**
         * شروعِ برنامه: اگر مجوز داده شده ولی چند ثانیه بعد هنوز سیستم سرویس را وصل نکرده
         * (رایج روی شیائومی بعد از نصبِ نسخه‌ی تازه)، سرویس را یک بار خاموش/روشن می‌کنیم تا
         * سیستم مجبور به اتصالِ دوباره شود - همان کاری که کاربر با خاموش/روشن‌کردنِ مجوز می‌کرد.
         */
        fun ensureConnected(context: android.content.Context) {
            if (connected || !granted(context)) return
            runCatching {
                val pm = context.packageManager
                val cn = android.content.ComponentName(context, BankNotificationListener::class.java)
                pm.setComponentEnabledSetting(cn, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, android.content.pm.PackageManager.DONT_KILL_APP)
                pm.setComponentEnabledSetting(cn, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, android.content.pm.PackageManager.DONT_KILL_APP)
            }
            requestRebind(context)
        }
    }

    override fun onDestroy() {
        connected = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val packageName = sbn.packageName ?: return
        // اعلانِ خودِ این اپ رو هرگز نخون (وگرنه یادآوری‌های خودمون دوباره پارس می‌شن).
        if (packageName == applicationContext.packageName) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        // 🧠 (۱۴ مهر) بعضی اپ‌ها متن را در خط‌ها/زیرمتن/تیکر می‌گذارند، نه در EXTRA_TEXT.
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString(" ") { it.toString() }.orEmpty()
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val summary = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString().orEmpty()
        val ticker = notification.tickerText?.toString().orEmpty()
        val main = big.ifBlank { text }.ifBlank { lines }.ifBlank { ticker }
        val body = listOf(title, main, sub, summary).filter { it.isNotBlank() }.distinct().joinToString(" ")
        if (body.isBlank()) return
        val notifIdentity = "${sbn.key}@${notification.`when`.takeIf { it > 0 } ?: sbn.postTime}"

        scope.launch {
            // اپی که به یک حساب وصل شده هم «انتخاب‌شده» است (فهرستِ جدا از تنظیمات برداشته شد).
            val allowed = uiPrefs.notifAutoImportPackages.first()
            val linked = accountRepository.observeAccounts().first().any { acc -> acc.smsSender.orEmpty().split(',').any { it.trim() == packageName } }
            if (packageName !in allowed && !linked) return@launch
            // فقط شمارش (بی متن/مبلغ): «اعلانِ بانک رسید» - تا بدانیم مسیر کجا قطع می‌شود.
            ir.sadteam.loancalc.data.UsageStats.action("notif_bank_seen")
            fun log(r: String) = NotifDebugLog.record(applicationContext, appLabelOf(packageName), body, r)
            if (!uiPrefs.notifAutoImportEnabled.first()) { log("off"); ir.sadteam.loancalc.data.UsageStats.error("notif_off"); return@launch }
            // بازبینیِ ۹ مهر: مثلِ پیامکِ بانکی، ثبتِ خودکار از اعلان هم مالِ اشتراک است.
            if (!authPrefs.subscribed.first()) { log("not_subscribed"); ir.sadteam.loancalc.data.UsageStats.error("notif_not_subscribed"); return@launch }

            val parsed = BankSmsParser.parse(body, trustedSource = true)
                ?: run { log("parse_fail"); ir.sadteam.loancalc.data.UsageStats.error("notif_parse_fail"); return@launch }
            // 🚨 اپ‌های بانکی همان اعلان را دوباره منتشر/به‌روزرسانی می‌کنند و این تابع هر بار
            // اجرا می‌شود؛ بی این کنترل، یک واریز دو تراکنشِ منتظرِ تایید می‌ساخت و با تاییدِ
            // هر دو، موجودی دو برابر جابه‌جا می‌شد.
            // 🚨 (۱۴ مهر) شناسه‌ی **خودِ اعلان** (کلید + زمانِ ساختش) هم در کلید است: دو انتقالِ
            // هم‌مبلغ به یک نفر متنِ کاملاً یکسان دارند و قبلاً دومی تا ۶ ساعت «تکراری» دور ریخته
            // می‌شد. به‌روزرسانیِ همان اعلان همان کلید و زمان را دارد، پس تکرارِ واقعی هنوز گرفته می‌شود.
            val importKey = "notif|$packageName|${parsed.type}|${parsed.amountRial}|${parsed.cardSuffix.orEmpty()}|${smsDedupeFingerprint(body)}|$notifIdentity"
            if (!uiPrefs.claimAutoImportKey(importKey)) { log("duplicate"); ir.sadteam.loancalc.data.UsageStats.error("notif_duplicate"); return@launch }
            // 🚨 اعلانِ بانک هیچ‌وقت روی حسابِ «نقدی/غیربانکی» نمی‌نشیند (گزارشِ کاربر، ۷ مهر: واریزهای
            // بلو در حسابِ نقدی ثبت شده بود چون تنها حسابِ کاربر بود).
            val accounts = accountRepository.observeAccounts().first()
                .filter { it.type == ir.sadteam.loancalc.data.db.ACCOUNT_TYPE_BANK }
            // ⚠️ بستهٔ فرستنده اول **مجموعه‌ی نامزدها** را محدود می‌کند و بعد شماره‌ی کارت بینِ
            // همان‌ها تصمیم می‌گیرد - با دو حسابِ یک بانک، «اولین تطبیق» می‌توانست حسابِ اشتباه
            // را بردارد در حالی که چهار رقمِ آخرِ کارت صریحاً در متن آمده بود.
            val sameSender = accounts.filter { acc -> acc.smsSender.orEmpty().split(',').any { it.trim() == packageName } }
            val account = sameSender.firstOrNull { acc ->
                parsed.cardSuffix != null && acc.cardNumber?.takeLast(4) == parsed.cardSuffix
            }
                ?: sameSender.singleOrNull()
                ?: sameSender.firstOrNull()
                ?: accounts.firstOrNull { acc ->
                    parsed.cardSuffix != null && acc.cardNumber?.takeLast(4) == parsed.cardSuffix
                }
                // نامِ اپ (مثلاً «بلو» / «بلوبانک») با نامِ بانکِ حساب - تا کاربر مجبور نباشد بسته‌نام وصل کند.
                ?: appLabelOf(packageName).let { label ->
                    accounts.filter { acc ->
                        val b = acc.bankName.replace("بانک", "").trim()
                        b.length >= 2 && (label.contains(b) || b.contains(label.replace("بانک", "").trim().ifBlank { "\u0000" }))
                    }.singleOrNull()
                }
                ?: accounts.singleOrNull() // فقط اگه کلاً یه حساب داره، حدس بی‌خطره
                ?: run {
                    ir.sadteam.loancalc.data.UsageStats.error("notif_no_account")
                    log("no_account")
                    inboxRepository.post(
                        kind = InboxMessageEntity.Kind.SYSTEM,
                        title = "اعلانِ بانکی بی‌حساب ماند",
                        body = "یک تراکنش از «${appLabelOf(packageName)}» دیدیم ولی نمی‌دانیم مالِ کدام حساب است. حسابش را همین‌جا انتخاب کن تا از این به بعد خودکار ثبت شود.",
                        // یافته‌ی ۸۱: پیام دکمه‌ی یک‌لمسیِ «وصل به حساب» می‌گیرد (InboxScreen).
                        refId = ir.sadteam.loancalc.data.LINK_SOURCE_PREFIX + packageName,
                        sourceLabel = "اعلانِ ${appLabelOf(packageName)}",
                        sourceText = body,
                    )
                    return@launch
                }

            val today = JalaliCalendar.today()
            val isWithdrawal = parsed.type == TransactionType.WITHDRAWAL
            // همون ترتیبِ BankSmsReceiver: قاعده‌ی دستیِ کاربر، بعد حدسِ کلیدواژه‌ای، بعد دسته‌ی
            // کور - رجوع کن به کامنتِ BankSmsReceiver برای توضیحِ کامل.
            val ruleCategory = parsingRuleRepository.firstMatch(body, isWithdrawal)?.category
            val guessedCategory = ruleCategory ?: MerchantCategoryGuesser.guess(body, isWithdrawal)
            val confident = guessedCategory != null
            val category = guessedCategory ?: if (isWithdrawal) "سایر هزینه" else "سایر درآمد"
            // ⚠️ **تاییدنشده** ثبت می‌شه (تصمیمِ صریحِ کاربر): تا وقتی خودش تاییدش نکرده رو
            // موجودی اثر نمی‌ذاره. کارتِ اقدام‌دارِ مرکزِ پیام‌ها ازش ساخته می‌شه.
            ir.sadteam.loancalc.data.UsageStats.action("notif_auto_tx")
            if (accountRepository.hasRecentAutoTwin(account.id, parsed.type, parsed.amountRial, "اعلانِ ${appLabelOf(packageName)}")) { log("twin"); return@launch }
            log("ok")
            // ۱۲ آذر ۱۴۰۵: «ثبتِ خودکار بدونِ تایید» - وقتی روشنه، تراکنش مستقیم تاییدشده
            // ثبت می‌شه و اعلانِ «آره، ثبت کن» نمی‌آد (تایید با همون مسیرِ دکمه انجام می‌شه،
            // شاملِ هر دو سمتِ جابه‌جایی).
            val autoConfirm = uiPrefs.autoTxAutoConfirmEnabled.first()
            val txId = accountRepository.addTransaction(
                accountId = account.id,
                type = parsed.type,
                amount = parsed.amountRial,
                // 🧠 (۱۴ مهر) اسمِ طرفِ حساب («به مبینا فتحی») - هم خواناتر، هم کلیدِ یادگیریِ دسته.
                description = ir.sadteam.loancalc.core.Counterparty.extract(body, isWithdrawal)
                    ?.let { (if (isWithdrawal) "به " else "از ") + it } ?: "خودکار از اعلانِ بانکی",
                year = today.y,
                month = today.m,
                day = today.d,
                category = category,
                confirmed = false,
                // `71a`: منبع روی خودِ تراکنش می‌نشیند، نه فقط در مرکزِ پیام‌ها.
                originLabel = "اعلانِ ${appLabelOf(packageName)}",
            )
            // برداشت از یک حسابِ خودت + واریزِ همان مبلغ به حسابِ دیگرت = جابه‌جایی، نه خرج و درآمد.
            // اول: اگر مقصدِ برداشت شماره‌کارت/حساب/شبای یکی از حساب‌های خودت است، همین حالا جابه‌جایی.
            runCatching {
                val dest = if (parsed.type == TransactionType.WITHDRAWAL) accountRepository.ownDestinationOf(body, account.id) else null
                if (dest != null) accountRepository.markOwnTransfer(txId, dest.id) else accountRepository.pairAutoTransfer(txId)
            }
            // ۱۱ آبان: جابه‌جایی؟ اعلان/پیام باید همین را بگویند. تکراریِ حذف‌شده (سمتِ دیگرش قبلاً از
            // پیامکِ اول ساخته شده) نه پیام می‌خواهد نه اعلان.
            val transfer = runCatching { accountRepository.transferInfo(txId) }.getOrNull()
            val skipNotice = transfer?.removed == true
            // پیامِ «برداشتِ تازه»ِ سمتِ اول دیگر معنا ندارد - همین جابه‌جایی جایش را می‌گیرد.
            transfer?.otherLegId?.let { runCatching { inboxRepository.resolveByRefId(it.toString(), done = true) } }
            // منبعِ واحد: پیام اول اینجا ساخته می‌شه؛ اعلانِ گوشی از رو همین ردیف ساخته
            // می‌شه، نه مستقل.
            // واحد **تومان** و رقمِ فارسی (بندِ ۲ی README + لایه‌ی ارقام) - قبلاً «ریال»ِ
            // لاتین بود، هم این‌جا هم تو BankSmsReceiver.
            val amountToman = fmt(rialToToman(parsed.amountRial.toLong()).toDouble()).faDigits()
            if (!skipNotice) inboxRepository.post(
                kind = InboxMessageEntity.Kind.DETECTED_TX,
                title = if (transfer != null) "جابه‌جایی بینِ حساب‌هایت" else if (isWithdrawal) "برداشتِ تازه" else "واریزِ تازه",
                body = if (transfer != null) {
                    "$amountToman ${ir.sadteam.loancalc.core.CoreMoneyUnit.label} از «${transfer.fromName}» به «${transfer.toName}» - خرج یا درآمد حساب نمی‌شود." + if (autoConfirm) " ثبت شد ✓" else " درست است؟"
                } else if (confident) {
                    "$amountToman ${ir.sadteam.loancalc.core.CoreMoneyUnit.label} از «${account.name}» - دسته: $category." + if (autoConfirm) " ثبت شد ✓" else " تایید می‌کنی؟"
                } else {
                    "$amountToman ${ir.sadteam.loancalc.core.CoreMoneyUnit.label} از «${account.name}» - دسته‌بندیش نامشخصه، " + if (autoConfirm) "بعداً از خودِ تراکنش عوضش کن." else "لمس کن و خودت انتخاب کن."
                },
                refId = txId.toString(),
                sourceLabel = "اعلانِ ${appLabelOf(packageName)}",
                sourceText = body,
            )
            // 🚨 این تکه **نبود**: تراکنشی که خودکار ثبت می‌شد هیچ اعلانی نمی‌داد و کاربر
            // تا باز کردنِ برنامه خبردار نمی‌شد. فریمِ 50b و AutoTxNotifier همین را می‌بندند.
            // تصمیمِ ثبت‌شده: **همیشه** اعلان بدهد، چون دومین کارش گفتنِ «سیستم کار می‌کند»
            // است - کسی که خبری نمی‌گیرد فرض می‌کند خراب است.
            // ۱۲ آذر ۱۴۰۵ («ثبتِ خودکار بدونِ تایید»): وقتی روشنه، تراکنش همین‌جا با همون
            // مسیرِ دکمه‌ی «آره، ثبت کن» تایید می‌شه (شاملِ هر دو سمتِ جابه‌جایی) و اعلانِ
            // تایید نمی‌آد؛ فقط وقتی دسته نامشخصه یه اعلانِ بی‌صدا برای انتخابِ دسته می‌آد.
            if (!skipNotice) {
                if (autoConfirm) {
                    accountRepository.confirmTransaction(txId)
                    inboxRepository.resolveByRefId(txId.toString(), done = true)
                    ir.sadteam.loancalc.data.UsageStats.action("autotx_auto_confirmed")
                    if (!confident) AutoTxNotifier.askCategory(
                        applicationContext,
                        txId,
                        CategoryLearning.topCategories(
                            accountRepository,
                            accountRepository.transactionById(txId)?.type ?: "WITHDRAWAL",
                        ),
                    )
                } else if (uiPrefs.autoTxNotifyEnabled.first()) AutoTxNotifier.notify(
                    context = applicationContext,
                    txId = txId,
                    amountRial = parsed.amountRial,
                    accountName = account.name,
                    category = category,
                    isWithdrawal = isWithdrawal,
                    confident = confident,
                    privacyMode = uiPrefs.privacyModeEnabled.first(),
                    sourceLabel = "اعلانِ ${appLabelOf(packageName)}",
                    transfer = transfer,
                )
            }
            uiPrefs.setLastSmsImportAt("${today.y}/${today.m}/${today.d}")
            val updated = account.copy(lastSmsAt = System.currentTimeMillis())
            runCatching { accountRepository.updateAccount(updated) }
            // 🧠 با کارت/نامِ بانک پیدا شد → اپِ اعلان از این به بعد به همین حساب وصل باشد.
            if (account !in sameSender) runCatching { accountRepository.learnSender(updated, packageName) }
            // 🧠 مانده‌ی بانک در برابرِ موجودیِ ثبت‌شده - روزی یک بار برای هر حساب.
            parsed.balanceRial?.let { bankBal ->
                runCatching {
                    ir.sadteam.loancalc.ui.inbox.reportBalanceGap(accountRepository, inboxRepository, uiPrefs, updated, bankBal, "اعلانِ ${appLabelOf(packageName)}", body)
                }
            }
        }
    }

    /** نامِ فارسی/نمایشیِ اپِ فرستنده؛ اگر پیدا نشد خودِ نامِ بسته. */
    private fun appLabelOf(packageName: String): String = runCatching {
        val pm = applicationContext.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault(packageName)
}
