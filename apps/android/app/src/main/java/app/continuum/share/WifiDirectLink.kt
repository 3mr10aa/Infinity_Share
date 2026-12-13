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
 * للمستخدم «ده مش جهاز Infinity» — مش بنسيب اتصال مفتوح بجهاز غريب.
 *
 * مقفول افتراضيًا: مفيش مسح ولا إعلان ولا اتصال قبل ما المستخدم يفعّله، ومفيش أي
 * اتصال تلقائي بأي جهاز في أي حالة.
 */
object WifiDirectLink {
    /** مفتاح رسالة للواجهة — فاضي = مفيش حاجة تتقال. */
    var note by mutableStateOf("")
        private set

    /** الأجهزة المتاحة دلوقتي — كلها، من غير فلترة. */
    var peers by mutableStateOf<List<P2pPeer>>(emptyList())
        private set

    /** العنوان اللي بنتصل بيه دلوقتي (قفل زرار الاتصال)، أو null. */
    var busyAddress by mutableStateOf<String?>(null)
        private set

    private const val TICK_MS = 6_000L
    private const val POLL_MS = 1_200L
    private const val POLL_LIMIT_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var node: NodeHandle? = null
    private var ctx: Context? = null
    private var running = false
    private var asked = false

    // ---------------------------------------------------------------- إعدادات

    private fun prefs(context: Context) =
        context.getSharedPreferences("infinity", Context.MODE_PRIVATE)

    /** الـtoggle — مقفول افتراضيًا. */
    fun enabled(context: Context) = prefs(context).getBoolean("wifiDirect", false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("wifiDirect", value).apply()
        if (!value) stop()
    }

    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION

    fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun supported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) &&
            context.getSystemService(Context.WIFI_P2P_SERVICE) is WifiP2pManager

    // ------------------------------------------------------------- دورة الحياة

    /** يتنادى مع onResume؛ مابيعملش حاجة لو الـtoggle مقفول. */
    fun start(activity: Activity, handle: NodeHandle?) {
        node = handle
        val c = activity.applicationContext
        ctx = c
        if (!enabled(c)) {
            note = ""
            return
        }
        if (running) return
        if (!supported(activity)) {
            note = "wdUnsupported"
            return
        }
        if (ContextCompat.checkSelfPermission(activity, permission()) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            note = "wdPermission"
            if (!asked) {
                asked = true
                activity.requestPermissions(neededPermissions(), 10)
            }
            return
        }
        val mgr = activity.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        val ch = mgr.initialize(activity, Looper.getMainLooper(), null) ?: run {
            note = "wdUnsupported"
            return
        }
        manager = mgr
        channel = ch
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        val rec = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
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
                }
            }
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                activity.registerReceiver(rec, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                activity.registerReceiver(rec, filter)
            }
        }.isSuccess
        if (!registered) {
            manager = null
            channel = null
            note = "wdUnsupported"
            return
        }
        receiver = rec
        running = true
        note = "wdSearching"
        discover()
        main.postDelayed(tick, TICK_MS)
    }

    /** يتنادى مع onPause: بنفك كل حاجة وبنرجع الراديو زي ما كان. */
    fun stop() {
        running = false
        asked = false
        main.removeCallbacks(tick)
        val rec = receiver
        val c = ctx
        if (rec != null && c != null) runCatching { c.unregisterReceiver(rec) }
        receiver = null
        disconnect()
        channel = null
        manager = null
        ctx = null
        node = null
        peers = emptyList()
        busyAddress = null
        note = ""
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            discover()
            onPeers()
            main.postDelayed(this, TICK_MS)
        }
    }

    // ---------------------------------------------------------------- الاكتشاف

    private fun discover() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (running && peers.isEmpty()) note = "wdSearching"
                }

                override fun onFailure(reason: Int) {
                    if (!running) return
                    main.postDelayed({ if (running) discover() }, TICK_MS)
                }
            })
        }
    }

    private fun onPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.requestPeers(ch) { list ->
                if (!running) return@requestPeers
                val mapped = list?.deviceList.orEmpty().map { d ->
                    P2pPeer(
                        address = d.deviceAddress ?: "",
                        name = d.deviceName ?: "",
                        available = d.status == WifiP2pDevice.AVAILABLE,
                    )
                }.filter { it.address.isNotBlank() }
                // المرشّح الأول، بعده المتاح، وبعدين بالاسم — عرض بس، مفيش حجب
                peers = mapped.sortedWith(
                    compareByDescending<P2pPeer> { it.candidate }
                        .thenByDescending { it.available }
                        .thenBy { it.name.lowercase() }
                )
                if (peers.isNotEmpty() && note == "wdSearching") note = ""
            }
        }
    }

    // ---------------------------------------------------------------- الاتصال

    /** المستخدم داس على جهاز: اتصال مباشر. مفيش أي اتصال تلقائي في أي حالة. */
    fun connect(address: String) {
        if (busyAddress != null) return
        val mgr = manager ?: return
        val ch = channel ?: return
        if (address.isBlank()) return
        val config = WifiP2pConfig().apply {
            deviceAddress = address
            wps.setup = WpsInfo.PBC
        }
        busyAddress = address
        note = "wdConnecting"
        runCatching {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (running) note = "wdConnecting"
                }

                override fun onFailure(reason: Int) {
                    if (!running) return
                    busyAddress = null
                    note = "wdFailed"
                }
            })
        }.onFailure {
            busyAddress = null
            note = "wdFailed"
        }
    }

    private fun onConnection() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.requestConnectionInfo(ch) { info ->
                if (!running) return@requestConnectionInfo
                if (info == null || !info.groupFormed) {
                    if (busyAddress != null) {
                        busyAddress = null
                        note = "wdFailed"
                    }
                    return@requestConnectionInfo
                }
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
                    return@requestConnectionInfo
                }
                note = "wdChecking"
                Thread { verify(handle, go) }.start()
            }
        }
    }

    /**
     * التحقق من الهوية بعد الاتصال: النواة بتعمل discover عادي (TLS + device_id)
     * على عنوان الـgroup owner. نجح = جهاز من تطبيقنا. فشل = نفصل فورًا.
     */
    private fun verify(handle: NodeHandle, go: String) {
        val probed = runCatching { handle.addPeer(go, null) }.isSuccess
        // لو المنفذ مش الافتراضي، الـprobe بيفشل رغم إن الجهاز بتاعنا: بنسأل قايمة
        // الأجهزة نفسها لحد ما يظهر جهاز على نفس العنوان.
        val found = probed || poll(handle, go)
        main.post {
            if (!running) return@post
            busyAddress = null
            if (found) {
                note = "wdLinked"
            } else {
                note = "wdNotInfinity"
                disconnect()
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

    /** فصل فوري — بيتنادى على فشل التحقق ومع الإيقاف. */
    private fun disconnect() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching { mgr.cancelConnect(ch, null) }
        runCatching { mgr.removeGroup(ch, null) }
    }
}
