package app.continuum.share

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicInteger

/**
 * إغلاق ذاتي بعد ٥ دقايق سكون.
 *
 * الاستقبال شغال في الخلفية افتراضيًا (شوف `Prefs.receiveBg`)، والخدمة بتفضل
 * شغالة بعد ما المستخدم يطلع من التطبيق. اللي بيوقفها:
 *  - المستخدم بنفسه: يشيل التطبيق من الريكوتس أو يوقفه بالقوة (النظام بيوقف
 *    الخدمة، `stopWithTask`).
 *  - أو المؤقت ده: ٥ دقايق من غير أي نشاط استقبال. وأول ما التطبيق يتفتح تاني
 *    الخدمة بترجع لوحدها والمؤقت بيتصفّر — من غير أي حاجة من المستخدم.
 *
 * معنى «نشاط»: نقل شغّال دلوقتي، أو جلسة WebDrop مفتوحة، أو ملف وصل مجلد
 * الاستلام خلال الـ٥ دقايق اللي فاتوا. أي نقل جديد (إرسال أو استقبال) بيصفّر
 * العداد من أوله.
 *
 * مفيش wake locks ومفيش polling: مؤقت واحد في الـmain thread، وفحص واحد بس
 * وقت الإغلاق.
 */
object IdleShutdown {
    /** مهلة السكون. ٥ دقايق — للبطارية، مش قاعدة استقبال. */
    private const val IDLE_MS = 5 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val active = AtomicInteger(0)   // عمليات إرسال/استقبال شغّالة
    private var foreground = 0              // عدد شاشات التطبيق في المقدمة
    private var installed = false
    private var armed = false
    private var app: Application? = null

    private val timeout = Runnable {
        armed = false
        val ctx = app ?: return@Runnable
        if (foreground > 0) return@Runnable              // التطبيق مفتوح، مفيش كلام
        if (active.get() > 0) { ActivityClock.touch(); arm(); return@Runnable }   // نقل شغال
        if (ActivityClock.idleMs() < IDLE_MS) { arm(); return@Runnable }          // فيه نشاط جديد
        // المفتاح مفتوح: منقفش. إعادة التسليح كل ٥ دقايق كفحص رخيص، ومفيش أي
        // شغل في الخلفية غير إننا سامعين.
        if (Prefs.receiveBg(ctx)) { arm(); return@Runnable }
        // فحص واحد وقت الإغلاق (مش polling): هل فيه استقبال جاري؟
        //  - جلسة WebDrop مفتوحة
        //  - أو ملف بيتكتب في مجلد الاستلام دلوقتي (استقبال LocalSend مالوش إشارة في النواة)
        Thread {
            val busy = runCatching {
                val n = NodeHolder.handle ?: return@runCatching false
                val s = n.webdropStatusJson()
                if (s.isNotBlank() && s != "null") return@runCatching true
                // «نشاط استقبال في الـ٥ دقايق اللي فاتوا» — مش في آخر ١٠ ثواني بس:
                // ملف وصل قبل دقيقتين معناه إن الجهاز كان بيستقبل في النافذة دي.
                val cutoff = System.currentTimeMillis() - IDLE_MS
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
                ActivityClock.touch()
                cancel()
            }

            override fun onActivityStopped(activity: Activity) {
                foreground = (foreground - 1).coerceAtLeast(0)
                if (foreground == 0) arm()
            }

            override fun onActivityResumed(activity: Activity) {
                ActivityClock.touch()
                cancel()
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** نقل بدأ (إرسال ملف/مجلد/نص). */
    fun transferStarted() {
        active.incrementAndGet()
        ActivityClock.touch()
        cancel()
    }

    /** نقل خلص — نجح أو فشل، الحالتين بيعدّوا من هنا. */
    fun transferFinished() {
        ActivityClock.touch()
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
        val remaining = (IDLE_MS - ActivityClock.idleMs()).coerceAtLeast(0L)
        main.postDelayed(timeout, remaining)
    }
}
