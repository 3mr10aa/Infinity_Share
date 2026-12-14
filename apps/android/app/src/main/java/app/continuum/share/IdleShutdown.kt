package app.continuum.share

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicInteger

/**
 * إغلاق ذاتي بعد دقيقة سكون.
 *
 * الشرطين لازم يتحققوا مع بعض:
 *  1) مفيش أي إرسال أو استقبال شغّال.
 *  2) التطبيق مش في المقدمة (مفيش شاشة ظاهرة).
 *
 * أول ما الاتنين يتحققوا، بنستنى دقيقة. أي نشاط جديد (نقل يبدأ، أو المستخدم يرجع
 * للتطبيق) بيصفّر العداد. مفيش wake locks ومفيش polling في الخلفية: مؤقت واحد
 * في الـmain thread، وفحص واحد بس وقت الإغلاق.
 */
object IdleShutdown {
    private const val IDLE_MS = 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val active = AtomicInteger(0)   // عمليات إرسال/استقبال شغّالة
    private var foreground = 0              // عدد شاشات التطبيق في المقدمة
    private var installed = false
    private var armed = false
    private var app: Application? = null

    private val timeout = Runnable {
        armed = false
        val ctx = app
        if (ctx == null || active.get() != 0 || foreground != 0) return@Runnable
        // الاستقبال في الخلفية أو Wi-Fi Direct مفتوح؟ مفيش إغلاق ذاتي — الخدمة والنود
        // بيفضلوا شغالين (بنعيد التسليح كل دقيقة، وده فحص واحد رخيص مش polling).
        if (Prefs.receiveBg(ctx) || WifiDirectLink.enabled(ctx)) { arm(); return@Runnable }
        // فحص واحد وقت الإغلاق (مش polling): هل فيه استقبال جاري؟
        //  - جلسة WebDrop مفتوحة
        //  - أو ملف بيتكتب في مجلد الاستلام دلوقتي (استقبال LocalSend مالوش إشارة في النواة)
        Thread {
            val busy = runCatching {
                val n = NodeHolder.handle ?: return@runCatching false
                val s = n.webdropStatusJson()
                if (s.isNotBlank() && s != "null") return@runCatching true
                val cutoff = System.currentTimeMillis() - 10_000L
                val dir = java.io.File(n.inboxPath())
                dir.walkTopDown().take(200).any { it.isFile && it.lastModified() > cutoff }
            }.getOrDefault(false)
            main.post {
                if (busy) arm()
                else runCatching { TransferService.stop(ctx) }
            }
        }.start()
    }

    /** يتنادى مرة واحدة من الـActivity. */
    fun install(application: Application) {
        if (installed) return
        installed = true
        app = application
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                foreground++
                cancel()
            }

            override fun onActivityStopped(activity: Activity) {
                foreground = (foreground - 1).coerceAtLeast(0)
                if (foreground == 0) arm()
            }

            override fun onActivityResumed(activity: Activity) = cancel()

            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** نقل بدأ (إرسال ملف/مجلد/نص). */
    fun transferStarted() {
        active.incrementAndGet()
        cancel()
    }

    /** نقل خلص — نجح أو فشل، الحالتين بيعدّوا من هنا. */
    fun transferFinished() {
        if (active.decrementAndGet() <= 0) {
            active.set(0)
            if (foreground == 0) arm()
        }
    }

    private fun cancel() {
        if (armed) {
            main.removeCallbacks(timeout)
            armed = false
        }
    }

    private fun arm() {
        if (armed || active.get() > 0 || foreground > 0) return
        armed = true
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, IDLE_MS)
    }
}
