package app.continuum.share

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import uniffi.continuum_share_ffi.NodeHandle

/**
 * جهاز P2P ظاهر في القايمة — **باسمه الحقيقي زي ما النظام رجّعه**، مفيش أي فلترة
 * ومفيش أي حجب. [candidate] مجرد ترتيب للعرض (الاسم مطابق لاسم تطبيقنا)، ومش شرط
 * للاتصال: المستخدم حر يختار أي جهاز.
 */
data class P2pPeer(val address: String, val name: String, val available: Boolean) {
    val candidate: Boolean get() = DeviceName.isValid(name)
}

/**
 * خدمة Wi-Fi Direct اتعلنت بـDNS-SD — يعني **بالاسم مش بالعنوان**.
 *
 * [instanceName] هو اللي بنطابق عليه (هو نفسه اللي بيتحط في الـQR على شاشة
 * الاستقبال)، و[address] هو عنوان الجهاز اللي أعلن، وبنستخدمه للاتصال كـclient.
 * [alias] بييجي من سجل TXT اللي الجهاز التاني كتبه بنفسه — **مش** اسم الجهاز
 * اللي أندرويد بيعلنه (ده اسم الموبايل في النظام، ومطابقته بتقفل الباب على أي
 * حد ما غيّرش اسم موبايله).
 */
data class P2pService(
    val instanceName: String,
    val address: String,
    val alias: String,
)

/**
 * مسار أوفلاين بـWi-Fi Direct (P2P): الجهازين يلاقوا بعض من غير راوتر ومن غير إنترنت.
 *
 * **الهوية بتتأكد بعد الاتصال، مش قبله.** مفيش أي فلتر أسماء على مستوى الاكتشاف:
 * القايمة بتعرض كل الأجهزة المتاحة بأسمائها زي ما النظام بيرجّعها (مفيش
 * `setDeviceName` ولا أي API مخفي)، واللي اسمه مطابق لاسم تطبيقنا بيتعرض الأول
 * كـ«مرشّح» كمساعدة بصرية بس.
 *
 * المستخدم يدوس على جهاز → بنعمل `connect` → اللي بيطلع عميل بياخد عنوان الـgroup
 * owner ويبلّغه للنواة بـ`addPeer` → **بروتوكولنا** (TLS + discover + device_id)
 * هو اللي بيقول ده جهاز Infinity ولا لأ. لو البروتوكول مردّش، بنفصل فورًا وبنقول
 * للمستخدم «ده مش جهاز Infinity».
 *
 * **قاعدة إجبارية: أي استثناء هنا بيتحوّل لحالة ورسالة، وعمره ما بيطلع برّه.**
 * كل مدخل (lifecycle / receiver / callback / thread) متلفّف بـtry/catch، ولو
 * `start()` فشل بنقفل المفتاح تلقائيًا — ميزة بتقفل التطبيق أسوأ من ميزة مش موجودة.
 * طلب الصلاحية **مش** بيحصل هنا خالص: بيحصل من دوسة المستخدم على المفتاح بس.
 *
 * مقفول افتراضيًا: مفيش مسح ولا إعلان ولا اتصال قبل ما المستخدم يفعّله، ومفيش أي
 * اتصال تلقائي بأي جهاز في أي حالة.
 */
object WifiDirectLink {
    /** مفتاح رسالة للواجهة — فاضي = مفيش حاجة تتقال. */
    var note by mutableStateOf("")
        private set

    /** آخر خطأ بالحرف (نوعه ورسالته) — بيتعرض في الإعدادات عشان نعرف السبب بدل التخمين. */
    var lastError by mutableStateOf("")
        private set

    /** الأجهزة المتاحة دلوقتي — كلها، من غير فلترة. */
    var peers by mutableStateOf<List<P2pPeer>>(emptyList())
        private set

    /**
     * عنوان الجهاز اللي اتربطنا بيه ونجح التحقق (MAC)، أو null.
     * بيستخدمه مسار الإرسال عشان ما يعرضش صفّين لنفس الجهاز: صف P2P وصف النواة.
     */
    var linkedPeerAddress by mutableStateOf<String?>(null)
        private set

    /** مين مستني نتيجة الربط دلوقتي (مسار الإرسال)، أو null. */
    private var linkWaiter: ((String?) -> Unit)? = null
    private var linkTimeout: Runnable? = null

    /** حالة المجموعة الحالية زي ما النظام بيرجّعها — بتتحدّث مع كل تغيير اتصال. */
    var groupFormed by mutableStateOf(false)
        private set
    var isGroupOwner by mutableStateOf(false)
        private set
    var groupOwnerAddress by mutableStateOf<String?>(null)
        private set

    /**
     * عنوان P2P بتاعنا (المعرّف العشوائي لإنترفيس Wi-Fi Direct).
     *
     * ثابت طول ما الإنترفيس عايش، وبيتغيّر بعد ريستارت أو قفل/فتح الواي فاي — فمينفعش
     * يتحفظ ويتعتمد عليه. ده اللي شاشة الاستقبال بتحطه في الـQR كـ«تلميح»،
     * واللي بيفضل شغّال لو العنوان اتغيّر هو اسم الخدمة ([serviceInstanceName]).
     */
    var selfAddress by mutableStateOf<String?>(null)
        private set

    /** خدمات Wi-Fi Direct اللي شفناها بالإعلان — كلها، من غير فلترة أسماء. */
    var services by mutableStateOf<List<P2pService>>(emptyList())
        private set

    /** أقصى مدة انتظار للربط قبل ما نقول فشل — أقل من مهلة المستخدم في الإرسال. */
    private const val LINK_TIMEOUT_MS = 25_000L

    /** العنوان اللي بنتصل بيه دلوقتي (قفل زرار الاتصال)، أو null. */
    var busyAddress by mutableStateOf<String?>(null)
        private set

    /** نوع خدمتنا على DNS-SD فوق Wi-Fi Direct — الشكل اللي أندرويد بيطلبه: `_name._tcp`. */
    const val SERVICE_TYPE = "_infinity._tcp"

    /** قد إيه بنستنى الخدمة تظهر في المسح قبل ما نقول إنها مش موجودة. */
    private const val SERVICE_WAIT_MS = 8_000L

    /** الاسم اللي شاشة الاستقبال طلبته (بيفضل محفوظ عشان يتسجّل تاني بعد الرجوع). */
    private var advertiseAlias: String? = null
    private var serviceRequestAdded = false
    private var localServiceAdded = false
    /**
     * نفس الكائن اللي سجّلناه. `removeLocalService` بياخد الخدمة نفسها مش
     * المستمع بس، فبنحتفظ بيها عشان نقدر نشيلها بالظبط.
     */
    private var localServiceInfo: WifiP2pDnsSdServiceInfo? = null
    /** مين مستني خدمة معيّنة تظهر، والمهلة. */
    private var serviceWanted: String? = null
    private var serviceWaiter: ((String?) -> Unit)? = null
    private var serviceDeadline = 0L

    private const val TICK_MS = 6_000L
    private const val POLL_MS = 1_200L
    private const val POLL_LIMIT_MS = 10_000L
    private const val RETRY_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var node: NodeHandle? = null
    private var ctx: Context? = null
    private var running = false
    /** مرجع ضعيف للـActivity — لإعادة المحاولة بعد خطأ عابر من غير ما نمسك Activity حيّة. */
    private var activityRef: java.lang.ref.WeakReference<Activity>? = null

    /**
     * مين اللي شغّل المسار: الشاشة ولا خدمة الاستقبال.
     *
     * الخدمة هي المالك الحقيقي: مجموعة الواي فاي مباشر لازم تتفتح والتطبيق في
     * الخلفية، والاستقبال لازم يفضل شغال بعد ما الشاشة تخرج من المقدمة. الشاشة
     * بقت مالكًا ثانويًا: بتحدّث مرجعها بس، ومابتوقفش حاجة الخدمة شغّلاها.
     */
    private enum class Owner { NONE, ACTIVITY, SERVICE }
    private var owner = Owner.NONE

    // ---------------------------------------------------------------- إعدادات

    private fun prefs(context: Context) =
        context.getSharedPreferences("infinity", Context.MODE_PRIVATE)

    /**
     * الـtoggle — **مفتوح افتراضيًا**: المسار الأوفلاين جزء من التطبيق نفسه،
     * والمستخدم مش المفروض يدوّر على مفتاح عشان جهازين يتكلموا. المفتاح فاضل
     * في التفضيلات للقراءة والتشخيص، ومش بوّابة على السلوك التلقائي.
     */
    fun enabled(context: Context) = prefs(context).getBoolean("wifiDirect", true)

    fun setEnabled(context: Context, value: Boolean) {
        try {
            prefs(context).edit().putBoolean("wifiDirect", value).apply()
            if (!value) {
                stop()
                // المفتاح اتقفل: القايمة تتفرّغ كمان، مش بس الاكتشاف يقف.
                peers = emptyList()
                linkedPeerAddress = null
            } else {
                lastError = ""
            }
        } catch (t: Throwable) {
            fail("setEnabled", t)
        }
    }

    /**
     * حدود الصلاحية: من أندرويد ١٣ (API 33) بقى `NEARBY_WIFI_DEVICES`، وقبلها اكتشاف
     * الواي فاي (Wi-Fi Direct والمسح) بيحتاج **صلاحية الموقع وقت التشغيل**
     * `ACCESS_FINE_LOCATION` — والمانيفست بيعلنها بـ`maxSdkVersion="32"`.
     */
    private const val PERMISSION_SDK = 33

    fun permission(): String =
        if (Build.VERSION.SDK_INT >= PERMISSION_SDK) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION

    fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= PERMISSION_SDK) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    /**
     * على الأندرويد القديم (< ١٣) الصلاحية لوحدها مش كفاية: **خدمات الموقع** نفسها لازم
     * تكون شغالة، وإلا اكتشاف الأجهزة القريبة بيفشل (وأحيانًا بيرمي `SecurityException`).
     */
    fun locationServicesOn(context: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= 28) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE)
                as? android.location.LocationManager
            lm?.isLocationEnabled ?: true
        } else {
            android.provider.Settings.Secure.getInt(
                context.contentResolver,
                android.provider.Settings.Secure.LOCATION_MODE,
                android.provider.Settings.Secure.LOCATION_MODE_OFF
            ) != android.provider.Settings.Secure.LOCATION_MODE_OFF
        }
    } catch (t: Throwable) {
        true
    }

    /** مفتاح نص الحالة: صلاحية الموقع على الأندرويد القديم ليها كلمة مختلفة. */
    fun noteTextKey(): String =
        if (note == "wdPermission" && Build.VERSION.SDK_INT < PERMISSION_SDK) "wdPermissionLoc" else note

    fun supported(context: Context): Boolean = try {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) &&
            context.getSystemService(Context.WIFI_P2P_SERVICE) is WifiP2pManager
    } catch (t: Throwable) {
        false
    }

    // ------------------------------------------------------------- دورة الحياة

    /**
     * يتنادى مع onResume. لو الخدمة شغّالة المسار، بيسجّل الشاشة بس وبيخرج —
     * مش بيفك حاجة ومش بيعيد التسجيل.
     */
    fun start(activity: Activity, handle: NodeHandle?) {
        try {
            activityRef = java.lang.ref.WeakReference(activity)
            if (handle != null) node = handle
            if (running && owner == Owner.SERVICE) return
            startInner(activity.applicationContext, handle, Owner.ACTIVITY)
        } catch (t: Throwable) {
            fail("start", t)
        }
    }

    /**
     * يتنادى من خدمة الاستقبال: المسار بيفضل شغال والتطبيق في الخلفية، والمجموعة
     * بتتفتح والمستقبل سامع من غير ما الشاشة تكون موجودة أصلًا.
     */
    fun startFromService(context: Context, handle: NodeHandle?) {
        try {
            if (handle != null) node = handle
            if (running && owner == Owner.SERVICE) return
            startInner(context.applicationContext, handle, Owner.SERVICE)
        } catch (t: Throwable) {
            fail("startFromService", t)
        }
    }

    /** الشاشة خرجت من المقدمة: بنسيب مرجعها بس. الخدمة لو شغّالة، الشغل بيكمل. */
    fun detachActivity() {
        activityRef = null
        if (owner == Owner.ACTIVITY) stop()
    }

    /**
     * تفريغ الراديو لصاحب تاني (نقطة الاتصال): بنوقف المسار كله، وبعدها
     * بنشيل أي مجموعة P2P إحنا فاتحاها، وبنستنى الإنترفيس يختفي فعلًا قبل ما
     * نقول خلصنا — لأن النظام بيعتبر أي مجموعة قائمة «هوت سبوت» وبيطلب إطفاءه.
     */
    fun releaseRadio(context: Context, onDone: () -> Unit) {
        stop()
        val app = context.applicationContext
        Thread {
            runCatching {
                val mgr = app.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
                val ch = mgr?.initialize(app, Looper.getMainLooper(), null)
                if (mgr != null && ch != null) {
                    runCatching { mgr.cancelConnect(ch, null) }
                    runCatching { mgr.removeGroup(ch, null) }
                }
                // بنستنى الإنترفيس يروح (حد أقصى ~٢.٤ ثانية)
                for (i in 0 until 12) {
                    if (!p2pInterfacePresent()) break
                    Thread.sleep(200)
                }
            }
            main.post { onDone() }
        }.start()
    }

    private fun p2pInterfacePresent(): Boolean = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList().any { ni ->
            val n = ni.name?.lowercase() ?: ""
            (n.startsWith("p2p") || n.startsWith("ap") || n.startsWith("swlan")) && ni.isUp
        }
    } catch (t: Throwable) {
        false
    }

    /** الخدمة وقفت: بنفك بس لو هي اللي مالكاها. */
    fun stopFromService() {
        if (owner == Owner.SERVICE) stop()
    }

    private fun startInner(c: Context, handle: NodeHandle?, who: Owner) {
        node = handle
        ctx = c
        if (!enabled(c)) {
            note = ""
            return
        }
        if (running) {
            // شغّال بالفعل: بنرقّي الملكية لو الخدمة هي اللي طلبت، بدل ما نعيد التسجيل.
            if (who == Owner.SERVICE) owner = Owner.SERVICE
            return
        }
        if (!supported(c)) {
            note = "wdUnsupported"
            return
        }
        // الصلاحية بتتطلب من دوسة المستخدم على المفتاح بس (في الإعدادات)، مش من هنا
        if (ContextCompat.checkSelfPermission(c, permission()) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            note = "wdPermission"
            return
        }
        // قبل أندرويد ١٣: الصلاحية + خدمات الموقع شغالة، وإلا الاكتشاف بيفشل
        if (Build.VERSION.SDK_INT < PERMISSION_SDK && !locationServicesOn(c)) {
            note = "wdLocationOff"
            return
        }
        val mgr = c.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        val ch = mgr.initialize(c, Looper.getMainLooper(), null) ?: run {
            note = "wdUnsupported"
            return
        }
        manager = mgr
        channel = ch
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            // عنواننا إحنا — أول مرة بنعرفه من هنا (كان ناقص تمامًا قبل كده).
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        val rec = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                try {
                    onAction(intent)
                } catch (t: Throwable) {
                    fail("receiver", t)
                }
            }
        }
        val registered = try {
            if (Build.VERSION.SDK_INT >= 33) {
                c.registerReceiver(rec, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                c.registerReceiver(rec, filter)
            }
            true
        } catch (t: Throwable) {
            fail("registerReceiver", t)
            false
        }
        if (!registered) {
            manager = null
            channel = null
            return
        }
        receiver = rec
        running = true
        owner = who
        note = "wdSearching"
        discover()
        requestSelf()
        discoverServices()
        applyAdvertise()
        main.postDelayed(tick, TICK_MS)
    }

    /** يتنادى مع onPause: بنفك كل حاجة وبنرجع الراديو زي ما كان. */
    fun stop() {
        try {
            teardown()
            note = ""
        } catch (t: Throwable) {
            fail("stop", t)
        }
    }

    /** الفك نفسه — كل خطوة فيه محمية، ومابيرميش استثناء. */
    private fun teardown() {
        running = false
        owner = Owner.NONE
        main.removeCallbacks(tick)
        main.removeCallbacks(retry)
        val rec = receiver
        val c = ctx
        if (rec != null && c != null) runCatching { c.unregisterReceiver(rec) }
        receiver = null
        // بنلغي اتصال إحنا بدأناه بس — ومش بنلمس أي مجموعة قائمة.
        // `removeGroup` هنا كان بيقفل مجموعة الواي فاي مباشر اللي على الجهاز
        // التاني (192.168.49.1) كل مرة الشاشة تخرج من المقدمة، وهي مش بتاعتنا.
        cancelConnectOnly()
        linkedPeerAddress = null
        groupFormed = false
        isGroupOwner = false
        groupOwnerAddress = null
        // الإعلان عن خدمتنا بيقف مع الخروج من المقدمة (الـQR مش معروض أصلًا)،
        // والقايمة اللي شفناها بتفضل زي قايمة الأجهزة: المستخدم ممكن يكون لسه
        // مختار جهاز وفتح منتقي الملفات.
        dropServices()
        channel = null
        manager = null
        ctx = null
        node = null
        busyAddress = null
        // القايمة بتفضل زي ما هي: المستخدم ممكن يكون اختار جهاز وفتح منتقي الملفات
        // (والنشاط بيتوقف في اللحظة دي)، ومسح القايمة كان بيضيّع الاختيار.
        finishLink(null)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                // البحث الدوري بيخلق ويدمّر إنترفيس p2p على أجهزة كتير، والخلخلة
                // دي هي اللي النظام بيفسّرها «هوت سبوت شغال» وبيطلب إطفاءه.
                // فبنبحث بس والشاشة موجودة؛ في الخلفية مفيش مسح خالص.
                if (activityRef?.get() == null) {
                    main.postDelayed(this, TICK_MS)
                    return
                }
                discover()
                onPeers()
                // مفيش اكتشاف خدمات هنا: ده بيشتغل عند الطلب بس (start،
                // connectToService، والـpoll بتاعه). تشغيله كل تكة كان بضاعف
                // شغل الراديو عشان شاشة استقبال لسه مش موجودة.
                main.postDelayed(this, TICK_MS)
            } catch (t: Throwable) {
                fail("tick", t)
            }
        }
    }

    /** إعادة محاولة بعد خطأ عابر: بترجع تحاول لو المفتاح لسه مفتوح. */
    private val retry = Runnable {
        val c = ctx ?: return@Runnable
        if (!enabled(c)) return@Runnable
        val who = owner
        if (who != Owner.NONE) startInner(c, node, who)
    }

    // ---------------------------------------------------------------- الاكتشاف

    private fun onAction(intent: Intent) {
        if (!running) return
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) discover()
                else {
                    note = "wdWifiOff"
                    peers = emptyList()
                }
            }
            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> onPeers()
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> onConnection()
            WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> onSelf(intent)
        }
    }

    private fun discover() {
        val mgr = manager ?: return
        val ch = channel ?: return
        try {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    try {
                        if (running && peers.isEmpty()) note = "wdSearching"
                    } catch (t: Throwable) {
                        fail("discover.onSuccess", t)
                    }
                }

                override fun onFailure(reason: Int) {
                    try {
                        if (!running) return
                        main.postDelayed({ if (running) discover() }, TICK_MS)
                    } catch (t: Throwable) {
                        fail("discover.onFailure", t)
                    }
                }
            })
        } catch (t: Throwable) {
            fail("discover", t)
        }
    }

    private fun onPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        try {
            mgr.requestPeers(ch) { list ->
                try {
                    if (!running) return@requestPeers
                    val mapped = list?.deviceList.orEmpty().map { d ->
                        P2pPeer(
                            address = d.deviceAddress ?: "",
                            name = d.deviceName ?: "",
                            // «متاح» هنا = ينفع نبعت له: إما متاح للاتصال، أو متصل
                            // بينا فعلًا (الحالة اللي بيشوفها الـgroup owner).
                            available = d.status == WifiP2pDevice.AVAILABLE ||
                                d.status == WifiP2pDevice.CONNECTED,
                        )
                    }.filter { it.address.isNotBlank() }
                    // المرشّح الأول، بعده المتاح، وبعدين بالاسم — عرض بس، مفيش حجب
                    peers = mapped.sortedWith(
                        compareByDescending<P2pPeer> { it.candidate }
                            .thenByDescending { it.available }
                            .thenBy { it.name.lowercase() }
                    )
                    if (peers.isNotEmpty() && note == "wdSearching") note = ""
                } catch (t: Throwable) {
                    fail("requestPeers", t)
                }
            }
        } catch (t: Throwable) {
            fail("onPeers", t)
        }
    }


    // ------------------------------------------- عنواننا + خدمتنا على DNS-SD

    /**
     * اسم نسخة خدمتنا: قصير، ثابت للجهاز، ومن غير أي حاجة سرية.
     * ده اللي شاشة الاستقبال بتحطه في الـQR، واللي الباعت بيدوّر بيه — عشان
     * العنوان بيتغيّر والاسم لأ.
     */
    fun serviceInstanceName(context: Context): String = try {
        val seed = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID,
        ).orEmpty() + "|" + context.packageName
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray())
        "infinity-" + digest.take(4).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    } catch (t: Throwable) {
        "infinity-" + (Build.MODEL ?: "device")
            .filter { it.isLetterOrDigit() }
            .take(8)
            .lowercase()
            .ifBlank { "device" }
    }

    /**
     * **جانب الاستقبال بس.** بيعرض خدمتنا على DNS-SD باسم النسخة اللي في الـQR،
     * فاللي بيبعت بيلاقينا بالاسم مش بعنوان بيتغيّر بعد كل ريستارت.
     *
     * الدالة دي **مابتدوّرش ومابتوصلش بأي جهاز** — الاستقبال بيعرض نفسه وبس،
     * واللي بيبدأ الاتصال دايمًا هو الباعت. الطلب بيتحفظ، فلو الشاشة خرجت من
     * المقدمة ورجعت الإعلان بيرجع لوحده.
     */
    fun advertise(context: Context, alias: String) {
        advertiseAlias = alias
        try {
            applyAdvertise()
        } catch (t: Throwable) {
            fail("advertise", t)
        }
    }

    /** يقفل الإعلان (شاشة الاستقبال اتقفلت أو المستخدم قفل الاستقبال). */
    fun stopAdvertise() {
        advertiseAlias = null
        val mgr = manager
        val ch = channel
        val info = localServiceInfo
        if (mgr != null && ch != null && info != null && localServiceAdded) {
            runCatching { mgr.removeLocalService(ch, info, null) }
        }
        localServiceAdded = false
        localServiceInfo = null
    }

    private fun applyAdvertise() {
        val alias = advertiseAlias ?: return
        val mgr = manager ?: return
        val ch = channel ?: return
        val c = ctx ?: return
        if (!running || localServiceAdded) return
        ensureServiceRequest(mgr, ch)
        val txt = mapOf(
            "alias" to alias.take(40),
            "v" to "1",
        )
        // الكود السداسي **مش** بيتحط هنا: اللي بيعلن نفسه على الرابط مش المفروض
        // يقول الكود بتاعه لأي حد شايفه — الكود في الـQR بس.
        val info = WifiP2pDnsSdServiceInfo.newInstance(serviceInstanceName(c), SERVICE_TYPE, txt)
        localServiceInfo = info
        mgr.addLocalService(ch, info, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                try {
                    if (running) localServiceAdded = true
                } catch (t: Throwable) {
                    fail("addLocalService.onSuccess", t)
                }
            }

            override fun onFailure(reason: Int) {
                try {
                    if (!running) return
                    // BUSY = الراديو مشغول، وده بيحصل في الاستخدام العادي: مش خطأ.
                    if (reason != WifiP2pManager.BUSY) {
                        lastError = "addLocalService: reason $reason"
                    }
                } catch (t: Throwable) {
                    fail("addLocalService.onFailure", t)
                }
            }
        })
    }

    /**
     * طلب خدمة واحد على مستوى النوع كله، مرة واحدة: أندرويد بيرفض
     * `addLocalService` و`discoverServices` من غير طلب مسجّل.
     */
    private fun ensureServiceRequest(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        if (serviceRequestAdded) return
        mgr.addServiceRequest(
            ch,
            WifiP2pDnsSdServiceRequest.newInstance(SERVICE_TYPE),
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    try {
                        serviceRequestAdded = true
                    } catch (t: Throwable) {
                        fail("addServiceRequest.onSuccess", t)
                    }
                }

                override fun onFailure(reason: Int) {
                    try {
                        if (running && reason != WifiP2pManager.BUSY) {
                            lastError = "addServiceRequest: reason $reason"
                        }
                    } catch (t: Throwable) {
                        fail("addServiceRequest.onFailure", t)
                    }
                }
            },
        )
    }

    /** **جانب الإرسال بس.** بيدوّر على خدمتنا على الرابط وبيحدّث [services]. */
    private fun discoverServices() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!running) return
        ensureServiceRequest(mgr, ch)
        mgr.setDnsSdResponseListeners(ch, serviceFound, serviceTxt)
        mgr.discoverServices(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}

            override fun onFailure(reason: Int) {
                try {
                    if (running && reason != WifiP2pManager.BUSY) {
                        lastError = "discoverServices: reason $reason"
                    }
                } catch (t: Throwable) {
                    fail("discoverServices.onFailure", t)
                }
            }
        })
    }

    /** خدمة ظهرت: الاسم + الجهاز اللي أعلنها. مفيش أي مطابقة على اسم الجهاز. */
    private val serviceFound = object : WifiP2pManager.DnsSdServiceResponseListener {
        override fun onDnsSdServiceAvailable(
            instanceName: String?,
            registrationType: String?,
            srcDevice: WifiP2pDevice?,
        ) {
            try {
                if (!running) return
                val name = instanceName?.trim().orEmpty()
                val address = srcDevice?.deviceAddress?.trim().orEmpty()
                if (name.isBlank() || address.isBlank()) return
                val known = services.firstOrNull { it.instanceName == name && it.address == address }
                if (known == null) {
                    services = services + P2pService(name, address, "")
                }
            } catch (t: Throwable) {
                fail("dnsSdService", t)
            }
        }
    }

    /** سجل TXT: منه بناخد اسم صاحب الجهاز زي ما هو كتبه بنفسه (مش اسم الموبايل). */
    private val serviceTxt = object : WifiP2pManager.DnsSdTxtRecordListener {
        override fun onDnsSdTxtRecordAvailable(
            fullDomainName: String?,
            txtRecordMap: Map<String, String>?,
            srcDevice: WifiP2pDevice?,
        ) {
            try {
                if (!running) return
                val name = fullDomainName?.substringBefore('.')?.trim().orEmpty()
                val alias = txtRecordMap?.get("alias")?.trim().orEmpty()
                if (name.isBlank() || alias.isBlank()) return
                services = services.map { service ->
                    if (service.instanceName == name) service.copy(alias = alias) else service
                }
            } catch (t: Throwable) {
                fail("dnsSdTxt", t)
            }
        }
    }

    /**
     * **جانب الإرسال بس.** بيدوّر على الخدمة بالاسم اللي جه في الـQR ويتصل
     * بجهازها كـclient — بنفس مسار [connectAndAwait] بالحرف، مفيش مسار تاني.
     *
     * لو الخدمة لسه مش ظاهرة، بيطلب مسح ويسأل تاني لحد [SERVICE_WAIT_MS]، وبعدها
     * بيرجّع `null` (نفس عقد [connectAndAwait]).
     */
    fun connectToService(instanceName: String, onResult: (String?) -> Unit) {
        try {
            val name = instanceName.trim()
            if (name.isEmpty()) {
                main.post { runCatching { onResult(null) } }
                return
            }
            val found = services.firstOrNull { it.instanceName == name && it.address.isNotBlank() }
            if (found != null) {
                connectAndAwait(found.address, onResult)
                return
            }
            serviceWanted = name
            serviceWaiter = onResult
            serviceDeadline = System.currentTimeMillis() + SERVICE_WAIT_MS
            discoverServices()
            main.removeCallbacks(servicePoll)
            main.postDelayed(servicePoll, POLL_MS)
        } catch (t: Throwable) {
            fail("connectToService", t)
            serviceWanted = null
            serviceWaiter = null
            main.post { runCatching { onResult(null) } }
        }
    }

    private val servicePoll = object : Runnable {
        override fun run() {
            try {
                val wanted = serviceWanted ?: return
                val found = services.firstOrNull {
                    it.instanceName == wanted && it.address.isNotBlank()
                }
                if (found != null) {
                    serviceWanted = null
                    val waiter = serviceWaiter
                    serviceWaiter = null
                    if (waiter != null) connectAndAwait(found.address, waiter) else connect(found.address)
                    return
                }
                if (!running || System.currentTimeMillis() >= serviceDeadline) {
                    serviceWanted = null
                    val waiter = serviceWaiter
                    serviceWaiter = null
                    main.post { runCatching { waiter?.invoke(null) } }
                    return
                }
                discoverServices()
                main.postDelayed(this, POLL_MS)
            } catch (t: Throwable) {
                fail("servicePoll", t)
            }
        }
    }

    /** عنواننا إحنا: الإذاعة هي المصدر، والطلب الصريح (أندرويد ٢٩+) بيسرّعه. */
    private fun requestSelf() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (Build.VERSION.SDK_INT < 29) return
        runCatching {
            mgr.requestDeviceInfo(ch, object : WifiP2pManager.DeviceInfoListener {
                override fun onDeviceInfoAvailable(wifiP2pDevice: WifiP2pDevice?) {
                    try {
                        val address = wifiP2pDevice?.deviceAddress?.trim().orEmpty()
                        if (address.isNotBlank() && running) selfAddress = address
                    } catch (t: Throwable) {
                        fail("requestDeviceInfo", t)
                    }
                }
            })
        }
    }

    private fun onSelf(intent: Intent) {
        try {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<WifiP2pDevice>(
                WifiP2pManager.EXTRA_WIFI_P2P_DEVICE,
            )
            val address = device?.deviceAddress?.trim().orEmpty()
            if (address.isNotBlank()) selfAddress = address
        } catch (t: Throwable) {
            fail("onSelf", t)
        }
    }

    /** الفك: الإعلان والطلبات بتتشال، وقايمة الخدمات اللي شفناها بتفضل. */
    private fun dropServices() {
        val mgr = manager
        val ch = channel
        val info = localServiceInfo
        if (mgr != null && ch != null) {
            if (localServiceAdded && info != null) {
                runCatching { mgr.removeLocalService(ch, info, null) }
            }
            runCatching { if (serviceRequestAdded) mgr.clearServiceRequests(ch, null) }
            runCatching { mgr.setDnsSdResponseListeners(ch, null, null) }
        }
        localServiceAdded = false
        localServiceInfo = null
        serviceRequestAdded = false
        main.removeCallbacks(servicePoll)
        serviceWanted = null
        serviceWaiter = null
    }

    // ---------------------------------------------------------------- الاتصال

    /** المستخدم داس على جهاز: اتصال مباشر. مفيش أي اتصال تلقائي في أي حالة. */
    fun connect(address: String) {
        try {
            if (busyAddress != null) return
            val mgr = manager ?: return
            val ch = channel ?: return
            if (address.isBlank()) return
            if (groupFormed && isGroupOwner) {
                // إحنا الـowner: الاستقبال مابيبدأش اتصال أبدًا — اللي يدوس هو الطرف التاني.
                note = "wdWaiting"
                finishLink(null)
                return
            }
            val config = WifiP2pConfig().apply {
                deviceAddress = address
                wps.setup = WpsInfo.PBC
            }
            busyAddress = address
            note = "wdConnecting"
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    try {
                        if (running) note = "wdConnecting"
                    } catch (t: Throwable) {
                        fail("connect.onSuccess", t)
                    }
                }

                override fun onFailure(reason: Int) {
                    try {
                        if (!running) return
                        busyAddress = null
                        note = "wdFailed"
                        finishLink(null)
                    } catch (t: Throwable) {
                        fail("connect.onFailure", t)
                    }
                }
            })
        } catch (t: Throwable) {
            busyAddress = null
            fail("connect", t)
        }
    }

    private fun onConnection() {
        val mgr = manager ?: return
        val ch = channel ?: return
        try {
            mgr.requestConnectionInfo(ch) { info ->
                try {
                    if (!running) return@requestConnectionInfo
                    if (info == null || !info.groupFormed) {
                        groupFormed = false
                        isGroupOwner = false
                        groupOwnerAddress = null
                        if (busyAddress != null) {
                            busyAddress = null
                            note = "wdFailed"
                        }
                        finishLink(null)
                        return@requestConnectionInfo
                    }
                    groupFormed = true
                    isGroupOwner = info.isGroupOwner
                    groupOwnerAddress = info.groupOwnerAddress?.hostAddress
                    if (info.isGroupOwner) {
                        // إحنا الـowner: الطرف التاني هو اللي بيعملنا probe وبيثبت نفسه
                        note = "wdWaiting"
                        return@requestConnectionInfo
                    }
                    val go = info.groupOwnerAddress?.hostAddress
                    val handle = node
                    if (go == null || handle == null) {
                        busyAddress = null
                        note = "wdFailed"
                        finishLink(null)
                        return@requestConnectionInfo
                    }
                    note = "wdChecking"
                    val target = busyAddress ?: ""
                    Thread {
                        try {
                            verify(handle, go, target)
                        } catch (t: Throwable) {
                            fail("verify", t)
                        }
                    }.start()
                } catch (t: Throwable) {
                    fail("connectionInfo", t)
                }
            }
        } catch (t: Throwable) {
            fail("onConnection", t)
        }
    }

    /**
     * التحقق من الهوية بعد الاتصال: النواة بتعمل discover عادي (TLS + device_id)
     * على عنوان الـgroup owner. نجح = جهاز من تطبيقنا. فشل = نفصل فورًا.
     */
    private fun verify(handle: NodeHandle, go: String, address: String) {
        val probed = runCatching { handle.addPeer(go, null) }.isSuccess
        // لو المنفذ مش الافتراضي، الـprobe بيفشل رغم إن الجهاز بتاعنا: بنسأل قايمة
        // الأجهزة نفسها لحد ما يظهر جهاز على نفس العنوان.
        val found = probed || poll(handle, go)
        main.post {
            try {
                if (!running) return@post
                val connected = busyAddress ?: address
                busyAddress = null
                if (found) {
                    linkedPeerAddress = connected
                    note = "wdLinked"
                    finishLink(go)
                } else {
                    note = "wdNotInfinity"
                    disconnect()
                    finishLink(null)
                }
            } catch (t: Throwable) {
                fail("verify.done", t)
            }
        }
    }

    private fun poll(handle: NodeHandle, go: String): Boolean {
        val deadline = System.currentTimeMillis() + POLL_LIMIT_MS
        while (running && System.currentTimeMillis() < deadline) {
            val hit = runCatching {
                parseDevices(handle.devicesJson()).any { d ->
                    d.endpoints.any { it.substringBeforeLast(':') == go }
                }
            }.getOrDefault(false)
            if (hit) return true
            runCatching { Thread.sleep(POLL_MS) }
        }
        return false
    }

    /** فصل فوري — للاتصال اللي إحنا بدأناه وطلع مش جهاز Infinity. */
    private fun disconnect() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching { mgr.cancelConnect(ch, null) }
        runCatching { mgr.removeGroup(ch, null) }
    }

    /**
     * إلغاء اتصال إحنا اللي بدأناه، من غير أي لمس للمجموعة القائمة.
     * ده اللي بيستخدمه الفك (teardown): مجموعة الواي فاي مباشر اللي شغّالة على
     * الجهاز التاني مالهاش علاقة بينا، و`removeGroup` كان بيقفلها.
     */
    private fun cancelConnectOnly() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching { mgr.cancelConnect(ch, null) }
    }

    // ------------------------------------------------------ اتصال وانتظار النتيجة

    /**
     * اتصال ثم انتظار نتيجة التحقق — ده اللي بيستخدمه مسار الإرسال لما المستخدم
     * يدوس على جهاز اتشاف بـWi-Fi Direct.
     *
     * النتيجة بترجع **مرة واحدة**: عنوان الـgroup owner لو الاتصال نجح والطرف
     * التاني أثبت إنه جهازنا، أو `null` لو فشل الاتصال أو التحقق أو عدت المهلة.
     */
    fun connectAndAwait(address: String, onResult: (String?) -> Unit) {
        try {
            finishLink(null)
            linkWaiter = onResult
            val timeout = Runnable { finishLink(null) }
            linkTimeout = timeout
            main.postDelayed(timeout, LINK_TIMEOUT_MS)
            val handle = node
            val go = groupOwnerAddress
            if (Hotspot.isOn()) {
                // نقطة اتصال البوابة ماسكة الراديو: مفيش اتصال مباشر في نفس
                // الوقت. بنقولها صريحة بدل ما نفشل بصمت.
                note = "hsHoldsRadio"
                finishLink(null)
                return
            }
            if (groupFormed && isGroupOwner) {
                // إحنا الـowner: إحنا اللي بنستقبل، مبنبتديش إحنا. اللي يدوس هو الطرف التاني.
                note = "wdWaiting"
                finishLink(null)
                return
            }
            if (groupFormed && go != null && handle != null) {
                // المجموعة قائمة فعلًا (زي التابلت وهو داخل على الموبايل): مفيش
                // داعي لاتصال جديد — بنتحقق على العنوان الحالي على طول.
                note = "wdChecking"
                Thread {
                    try {
                        verify(handle, go, address)
                    } catch (t: Throwable) {
                        fail("verify", t)
                    }
                }.start()
                return
            }
            // محاولة قديمة عالقة ما تمنعش محاولة جديدة
            busyAddress = null
            connect(address)
        } catch (t: Throwable) {
            fail("connectAndAwait", t)
            finishLink(null)
        }
    }

    private fun finishLink(go: String?) {
        val waiter = linkWaiter ?: return
        linkWaiter = null
        linkTimeout?.let { main.removeCallbacks(it) }
        linkTimeout = null
        main.post { runCatching { waiter(go) } }
    }

    // ------------------------------------------------------------- مسار الفشل

    /**
     * أي استثناء بيوقف هنا: بيتسجّل بالحرف وبيتعرض في الواجهة (`note` + `lastError`).
     *
     * **التفضيل المحفوظ ما بيتغيّرش من أي مسار خطأ — أبدًا.** المفتاح بيفضل زي ما
     * المستخدم اختاره، مهما حصل: خطأ قاتل (صلاحية/جهاز مش مدعوم) بيسيب المفتاح
     * مفتوح ومابيعملش محاولة تانية لحد ما المستخدم يرجع، وخطأ عابر (شبكة،
     * `ENETUNREACH`، راديو) بيعيد المحاولة بعد شوية. سبب الفشل بيظهر تحت الصف.
     */
    private fun fail(where: String, t: Throwable) {
        lastError = where + ": " + t.javaClass.simpleName +
            (t.message?.let { " — " + it } ?: "")
        runCatching { android.util.Log.e("InfinityWD", "wifidirect " + where, t) }
        if (t is SecurityException) {
            // صلاحية مش ممنوحة (أو الموقع مقفول على الأندرويد القديم): حالة واضحة
            // في الواجهة + زر يفتح شاشة الصلاحيات — مش «اتقفل تلقائيًا»
            note = "wdPermission"
            return
        }
        if (isFatal(where, t)) {
            note = "wdError"
            runCatching { teardown() }
            return
        }
        note = "wdRetry"
        if (!running) {
            main.removeCallbacks(retry)
            main.postDelayed(retry, RETRY_MS)
        }
    }

    /** الأخطاء اللي معناها إن الميزة مش ممكن تشتغل على الجهاز ده خالص. */
    private fun isFatal(where: String, t: Throwable): Boolean = when {
        where == "registerReceiver" -> true
        t is UnsupportedOperationException -> true
        t is ClassCastException -> true
        t is LinkageError -> true
        else -> false
    }
}
