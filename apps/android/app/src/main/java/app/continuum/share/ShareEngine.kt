package app.continuum.share

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.infinity.quickshare.p0.QuickShareInboxService
import app.infinity.quickshare.p0.QuickSharePrefs

/**
 * المحرّك الواحد للاكتشاف والاستقبال.
 *
 * قبل كده كل لهجة كانت بتقرر لوحدها: `QuickShareBle` بيقرا مفتاحه،
 * `QuickShareMdns` بيقرا مفتاحه ونافذة الاستقبال، والخدمة بتقرا نافذتها —
 * فكان ممكن تلاقي سجل معلن ومستقبل واقف، أو مفتاح مفتوح ومفيش إعلان.
 * هنا المصدر الواحد: مفتاح واحد، ومنه بتتشتق كل الحالات.
 *
 * التقسيم:
 *  - **السياسة** (مفتاح، ترتيب التشغيل، إعادة المحاولة): هنا بس.
 *  - **التنفيذ**: `QuickShareMdns` (سجل `_FC9F5ED42C8A._tcp`)، `QuickShareBle`
 *    (إعلان `0xFEF3` ومسح `0xFE2C`)، `QuickShareBrowser` (البحث عن أجهزة
 *    Quick Share)، و`QuickShareInboxService` (مستقبل TCP بتاع البروتوكول).
 *  - **لهجة LocalSend/`_continuum-share`** بتاعة النواة (Rust) مش بتتحكم من هنا
 *    عن قصد: شغالة على طول مع `TransferService`، وربطها بالمفتاح ده كان هيقفل
 *    النقل بين تطبيقين لما المستخدم يقفل مفتاح Quick Share. بتتسجّل هنا
 *    **للقراءة بس** (`dialects`) عشان الواجهة تشوف الحالة الكاملة من مكان واحد.
 *
 * قاعدة الترتيب: مفيش تسجيل قبل ما يكون فيه منفذ سامع فعلًا. لو المنفذ لسه
 * ما ظهرش، بنعيد المحاولة كل [TICK_MS] لحد ما يظهر — مش بنسجّل وبنشيل.
 */
object ShareEngine {
    /** اللهجات اللي بنتكلمها، وحالتها من مكان واحد. */
    enum class Dialect { LOCAL_SEND, QUICK_SHARE_MDNS, QUICK_SHARE_BLE, QUICK_SHARE_BROWSER }

    /** حالة مختصرة للواجهة: "qsOn" / "qsWaiting" / "qsOff" / فاضي. */
    var note by mutableStateOf("")
        private set

    @Volatile
    private var running = false

    @Volatile
    private var foreground = true

    /** آخر منفذ شفناه للمستقبل — بنقارن بيه عشان نعيد التسجيل أول ما يتغيّر. */
    @Volatile
    private var lastPort: Int? = null

    private var ctx: Context? = null

    private val main = Handler(Looper.getMainLooper())

    /** كل قد إيه بنعيد الفحص. صغير عن قصد: المنفذ بيظهر بعد فتح السوكيت مش فورًا. */
    private const val TICK_MS = 1_500L

    /** المفتاح لوحده. مفيش نافذة زمنية هنا: المفتاح مفتوح = إحنا ظاهرين. */
    fun enabled(context: Context) = QuickSharePrefs.keyOn(context)

    fun setEnabled(context: Context, value: Boolean) {
        // مفيش تزامن بين مفتاحين: QuickSharePrefs بيكتب نفس المفتاح الواحد
        // اللي الخدمة والـboot provider بيقروا منه، فمفيش حالة تتناقض.
        runCatching { QuickSharePrefs.setKeyOn(context, value) }
        if (value) {
            if (running) reconcile() else start(context)
        } else {
            stop()
        }
    }

    /** يتنادى مع onResume. مابيعملش حاجة لو المفتاح مقفول. */
    fun start(context: Context) {
        val c = context.applicationContext
        ctx = c
        foreground = true
        if (!enabled(c)) {
            // مفتاح مقفول = مفيش تكة شغالة أصلًا، عشان ما نفضلش بنقفل حاجة كل ثانية ونص
            note = ""
            return
        }
        if (running) {
            reconcile()
            return
        }
        // استقبال Quick Share اللي بيفشل بعد الموافقة لازم يسيب أثر: صف فاشل في
        // سجل التحويلات. الموديول مش شايف :app، فالجسر دالة بيحطها التطبيق هنا.
        runCatching {
            QuickShareInboxService.onReceiveFailed = { name, size ->
                TransferLog.add(c, name, size, sent = false, ok = false)
            }
        }
        running = true
        note = ""
        reconcile()
        main.postDelayed(tick, TICK_MS)
    }

    /** المقدمة/الخلفية: بتغيّر وضع البلوتوث بس. الإعلان بيفضل شغال. */
    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (running) reconcile()
    }

    /** نكزة فورية (بعد موافقة صلاحية، أو من الواجهة). */
    fun refresh() {
        if (running) reconcile() else ctx?.let { start(it) }
    }

    fun stop() {
        foreground = false
        stopAll()
    }

    /** إقفال كل حاجة. idempotent: بيتنادى من stop() ومن مسار المفتاح المقفول. */
    private fun stopAll() {
        running = false
        main.removeCallbacks(tick)
        val c = ctx
        runCatching { QuickShareBle.stop() }
        runCatching { QuickShareMdns.stop() }
        runCatching { QuickShareBrowser.stop() }
        runCatching { QuickShareBle.setReceiverReady(false) }
        if (c != null) runCatching { QuickShareInboxService.stop(c) }
        lastPort = null
        note = ""
    }

    /** حالة كل لهجة، للعرض في مكان واحد. */
    fun dialects(): Map<Dialect, Boolean> {
        if (ctx == null) return emptyMap()
        val node = runCatching { NodeHolder.handle != null }.getOrDefault(false)
        return mapOf(
            Dialect.LOCAL_SEND to node,
            Dialect.QUICK_SHARE_MDNS to QuickShareMdns.note.isNotEmpty(),
            Dialect.QUICK_SHARE_BLE to QuickShareBle.note.isNotEmpty(),
            Dialect.QUICK_SHARE_BROWSER to QuickShareBrowser.note.isNotEmpty(),
        )
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            reconcile()
            main.postDelayed(this, TICK_MS)
        }
    }

    /**
     * دورة واحدة: تقرأ الواقع وتركّب عليه. كل النداءات محاطة بـrunCatching عشان
     * أي ميزة تفشل ما تقفلش التطبيق (قاعدة ثابتة في المشروع ده).
     */
    private fun reconcile() {
        if (!running) return
        val c = ctx ?: return
        if (!enabled(c)) {
            // المفتاح اتقفل من مكان تاني (مش من setEnabled): بنقفل كل حاجة بدل ما
            // نفضل بنعلن على الفاضي.
            stopAll()
            return
        }

        // ١) المستقبل الأول: منفذ سامع حقيقي هو شرط أي إعلان.
        val port = QuickShareInboxService.listeningPort()
        if (port == null) {
            runCatching { QuickShareInboxService.start(c) }
        }

        // ٢) الإعلان بيتبع المنفذ. أول ما يتغيّر بنعيد التسجيل حالًا.
        if (port != lastPort) {
            lastPort = port
            runCatching { QuickShareMdns.refresh() }
        }

        // ٣) البلوتوث: إعلان + مسح. الصلاحية بتظهر في note بتاعته (bleNoPerm)،
        //    والإعلان نفسه مش بيبدأ غير لما المنفذ يبقى موجود ومضيف GATT يبقى شغال.
        runCatching { QuickShareBle.setReceiverReady(port != null) }
        runCatching { QuickShareBle.setBleHostReady(QuickShareInboxService.bleHostActive()) }
        runCatching { QuickShareBle.start(c) }
        runCatching { QuickShareBle.setForeground(foreground) }

        // ٤) سجل mDNS. بياخد الوضع الحقيقي (مقدمة/خلفية) — قبل كده كان بيتفرض
        //    عليه «مقدمة» كل تكة، فمفتاح «الاستقبال في الخلفية» ما كانش بيفرق
        //    حاجة في مسار Quick Share. مع المفتاح مفتوح الإعلان بيفضل شغال في
        //    الخلفية زي ما هو، ومعاه مقفول بيقف — اللي هو نص وعد المفتاح.
        runCatching { QuickShareMdns.start(c) }
        runCatching { QuickShareMdns.setForeground(foreground) }

        // ٥) البحث عن أجهزة Quick Share التانية (الاتجاه اللي كان ناقص).
        runCatching { QuickShareBrowser.start(c) }

        note = if (port == null) "qsWaiting" else "qsOn"
    }
}
