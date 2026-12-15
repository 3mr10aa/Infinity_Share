package app.continuum.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File

/**
 * تنزيل التحديث في خدمة في المقدمة.
 *
 * **السبب:** التنزيل كان جوه `SettingsScreen` على `rememberCoroutineScope`، فأي
 * قفل للشاشة (تقليب تاب، خروج من التطبيق، إعادة إنشاء الشاشة) كان بيلغي الكوروتين
 * والتنزيل يقطع في نصه. الخدمة دي مالهاش علاقة بأي composition: بتكمل مهما حصل
 * للشاشة، والحالة بتتكتب في [UpdateState] اللي أي شاشة تقدر تقراها.
 *
 * **الإشعار** بيستخدم السترينجات الموجودة بس: اسم القناة `updates`، ونص
 * `downloading` أثناء التنزيل و`updateReady` عند الخلاص، و`updFailed` عند الفشل.
 * مفيش أي نص جديد.
 *
 * فتح المثبّت **مش** من هنا: الخدمة في الخلفية ممنوع عليها تفتح شاشة على
 * أندرويد ١٠+، والواجهة هي اللي بتفتحه لما تكون ظاهرة ([UpdateState.installPending]).
 */
class UpdateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
        if (url.isBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // تنزيل شغال بالفعل؟ مش هنعيده ومش هنقطعه.
        if (job?.isActive == true) return START_NOT_STICKY
        startForegroundNow()
        job = scope.launch { download(url) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun t(key: String) = Strings.t(Prefs.lang(this), key)

    private fun startForegroundNow() {
        // إشعار الخدمة الوحيد المخفي — مفيش تقدم ومفيش «التحديث جاهز»:
        // الحالة موجودة في UpdateState والإعدادات بتعرضها.
        Notifications.startForeground(this, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, NOTIF_ID)
    }

    private suspend fun download(url: String) {
        UpdateState.begin()
        val dest = File(cacheDir, UPDATE_FILE)
        try {
            // مفيش سقف زمني ثابت للتنزيل: Updater بيراقب السكون (٣٠ ثانية
            // من غير بايت) ويفشل. تنزيل بطيء بس شغال مبيتقصش.
            Updater.download(url, dest) { done, total -> UpdateState.progress(done, total) }
            UpdateState.ready(dest)
        } catch (timeout: TimeoutCancellationException) {
            UpdateState.failed(t("updFailed"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            UpdateState.failed(e.message?.takeIf { it.isNotBlank() } ?: t("updFailed"))
        } finally {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    companion object {
        private const val CHANNEL = "updates"
        private const val NOTIF_ID = 7711
        private const val EXTRA_URL = "url"
        private const val UPDATE_FILE = "update.apk"
        private const val DOWNLOAD_TIMEOUT_MS = 240_000L

        /** يبدأ التنزيل في الخدمة. مفيش أي حالة بتتحفظ في الشاشة اللي نادت. */
        fun start(ctx: Context, url: String) {
            val i = Intent(ctx, UpdateService::class.java).putExtra(EXTRA_URL, url)
            runCatching { ContextCompat.startForegroundService(ctx, i) }
        }
    }
}
