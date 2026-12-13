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
 * مسار أوفلاين بـWi-Fi Direct (P2P): الجهازين يلاقوا بعض من غير راوتر ومن غير إنترنت.
 *
 * **الفلتر صارم ومفيش fallback**: بنقبل بس جهاز اسمه على P2P يطابق اسم تطبيقنا
 * بالظبط (`Infinity 4K7` — نفس تحقق [DeviceName]، مصدر واحد للحقيقة)، وحالته
 * «متاح». لو مفيش جهاز مطابق، القايمة تفضل فاضية — مش بنتصل بأي جهاز غريب.
 *
 * مقفول افتراضيًا: مفيش مسح ولا إعلان ولا صلاحية شغالة قبل ما المستخدم يفعّله.
 * ولما يشتغل: الإطار بيعمل المجموعة، واللي يطلع عميل بياخد عنوان الـgroup owner
 * ويبلّغه للنواة بـ`addPeer`، فالنواة بتعمل probe عادي والطرف التاني بيشوفنا في
 * نفس اللحظة (الـprobe متبادل).
 */
object WifiDirectLink {
    /** مفتاح رسالة للواجهة — فاضي = مفيش حاجة تتقال. */
    var note by mutableStateOf("")
        private set

    private const val RETRY_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var node: NodeHandle? = null
    private var ctx: Context? = null
    private var connecting = false
    private var asked = false
    private var running = false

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
            note = "wdOff"
            return
        }
        if (running) return
        if (!supported(activity)) { note = "wdUnsupported"; return }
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
                        else note = "wdWifiOff"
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
        // اسمنا على P2P = اسم التطبيق، فالطرف التاني يقدر يطابقه بالظبط
        if (Build.VERSION.SDK_INT >= 29) {
            val alias = Prefs.alias(activity) ?: "Infinity"
            runCatching { mgr.setDeviceName(ch, alias, null) }
        }
        note = "wdSearching"
        discover()
    }

    /** يتنادى مع onPause: بنفك المجموعة عشان الراديو يرجع زي ما كان. */
    fun stop() {
        running = false
        connecting = false
        main.removeCallbacksAndMessages(null)
        val rec = receiver
        val c = ctx
        if (rec != null && c != null) runCatching { c.unregisterReceiver(rec) }
        receiver = null
        val ch = channel
        val mgr = manager
        if (ch != null && mgr != null) {
            // مهما حصل: نلغي أي اتصال في النص ونفك المجموعة
            runCatching { mgr.cancelConnect(ch, null) }
            runCatching { mgr.removeGroup(ch, null) }
        }
        channel = null
        manager = null
        ctx = null
        node = null
        note = ""
    }

    // ---------------------------------------------------------------- الاكتشاف

    private fun discover() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { if (running) note = "wdSearching" }
                override fun onFailure(reason: Int) {
                    if (!running) return
                    main.postDelayed({ if (running) discover() }, RETRY_MS)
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
                val peers = list?.deviceList.orEmpty()
                // فلتر صارم: اسم مطابق لاسم تطبيقنا + حالة «متاح». مفيش استثناءات.
                val match = peers.firstOrNull { d ->
                    d.status == WifiP2pDevice.AVAILABLE &&
                        DeviceName.isValid(d.deviceName ?: "")
                }
                if (match == null) {
                    note = "wdSearching"
                    return@requestPeers
                }
                connectTo(match.deviceAddress)
            }
        }
    }

    private fun connectTo(address: String) {
        if (connecting || address.isBlank()) return
        val mgr = manager ?: return
        val ch = channel ?: return
        connecting = true
        note = "wdConnecting"
        val config = WifiP2pConfig().apply {
            deviceAddress = address
            wps.setup = WpsInfo.PBC
        }
        runCatching {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { if (running) note = "wdConnecting" }
                override fun onFailure(reason: Int) {
                    connecting = false
                    if (!running) return
                    note = "wdSearching"
                    main.postDelayed({ if (running) discover() }, RETRY_MS)
                }
            })
        }
    }

    private fun onConnection() {
        val mgr = manager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.requestConnectionInfo(ch) { info ->
                if (!running) return@requestConnectionInfo
                connecting = false
                if (info == null || !info.groupFormed) {
                    note = "wdSearching"
                    main.postDelayed({ if (running) discover() }, RETRY_MS)
                    return@requestConnectionInfo
                }
                if (info.isGroupOwner) {
                    // إحنا الـowner: الطرف التاني هو اللي بيعملنا probe وبيشوفنا لوحده
                    note = "wdLinked"
                    return@requestConnectionInfo
                }
                val go = info.groupOwnerAddress?.hostAddress ?: return@requestConnectionInfo
                note = "wdLinked"
                val handle = node
                if (handle != null) Thread {
                    runCatching { handle.addPeer(go, null) }
                }.start()
            }
        }
    }
}
