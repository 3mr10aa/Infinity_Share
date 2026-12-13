@file:Suppress("DEPRECATION")

package app.continuum.share

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.WifiP2pDnsSdServiceRequest
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import uniffi.continuum_share_ffi.NodeHandle

/**
 * مسار أوفلاين حقيقي: الجهازين يلاقوا بعض من غير راوتر ومن غير إنترنت.
 *
 * الطريقة: Wi-Fi Direct (P2P) مباشرة. الطرفين بيعملوا discoverPeers، ولما يظهر
 * جهاز قريب واحد منهم بيبعت connect. الإطار نفسه بيختار مين يبقى group owner،
 * واللي يطلع عميل بياخد عنوان الـowner ويبلّغه للنواة عن طريق `addPeer` — فالنواة
 * بتعمل probe عادي على الشبكة الجديدة والجهاز التاني بيشوفنا في نفس اللحظة
 * (الـprobe متبادل)، وبعدها الإرسال والاستقبال بيمشوا على نفس مسار الـLAN.
 *
 * مفيش بلوتوث ومفيش تبادل كلمات سر: الإطار بيدير المجموعة بنفسه.
 *
 * كل حاجة اختيارية: لو الجهاز مش بيدعم P2P أو الصلاحية مرفوضة، بنكتب سبب واضح
 * تحت قائمة الأجهزة وبنسيب البحث العادي شغال.
 */
object WifiDirectLink {
    /** مفتاح رسالة (بيترجم في الواجهة) — فاضي = مفيش حاجة تتقال. */
    var note by mutableStateOf("")
        private set

    private const val DELAY_MS = 8_000L      // نسيب البحث العادي يجرب الأول
    private const val RETRY_MS = 12_000L     // إعادة محاولة الاتصال لو الإطار مشغول
    private const val SERVICE_WAIT_MS = 20_000L  // نستنى رد خدمتنا قبل ما نرجع للمسار العام
    private const val SETTLE_MS = 1_500L     // نافذة تجميع الردود اللي بتيجي في نفس اللحظة

    private val main = Handler(Looper.getMainLooper())
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var node: NodeHandle? = null
    private var ctx: Context? = null
    private var connecting = false
    private var asked = false
    private var running = false
    // عناوين الأجهزة اللي ردّت على خدمتنا (مرتبة = اختيار ثابت)، وآخر ميعاد نستنى فيه الرد
    private val servicePeers = sortedSetOf<String>()
    private var serviceWaitUntil = 0L
    private var localService: WifiP2pDnsSdServiceInfo? = null

    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION

    fun supported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) &&
            context.getSystemService(Context.WIFI_P2P_SERVICE) is WifiP2pManager

    /** يتنادى مع onResume. */
    fun start(activity: Activity, handle: NodeHandle?) {
        node = handle
        if (running) return
        if (!supported(activity)) { note = "wdUnsupported"; return }
        if (ContextCompat.checkSelfPermission(activity, permission()) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            note = "wdPermission"
            if (!asked) {
                asked = true
                activity.requestPermissions(arrayOf(permission()), 8)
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
        ctx = activity.applicationContext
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
            // مفيش receiver = مفيش حاجة نستقبلها؛ بننضّف ونقول للمستخدم إنها مش متاحة
            manager = null
            channel = null
            ctx = null
            note = "wdUnsupported"
            return
        }
        receiver = rec
        running = true
        note = if (locationOn(activity)) "wdSearching" else "wdLocation"
        // خدمة DNS-SD باسمنا: بنتصل بالأجهزة اللي ردّت عليها بس (فلترة حقيقية)،
        // وبعد SERVICE_WAIT_MS نرجع للمسار العام لو محدش رد.
        servicePeers.clear()
        serviceWaitUntil = System.currentTimeMillis() + SERVICE_WAIT_MS
        runCatching {
            val info = WifiP2pDnsSdServiceInfo.newInstance(
                "infinity", "_infinity._tcp", mapOf("v" to "1")
            )
            localService = info
            mgr.addLocalService(ch, info, null)
            mgr.setDnsSdResponseListeners(
                ch,
                object : WifiP2pManager.DnsSdServiceResponseListener {
                    override fun onDnsSdServiceAvailable(
                        instanceName: String?,
                        registrationType: String?,
                        srcDevice: WifiP2pDevice?,
                    ) = onServiceAnswer(srcDevice?.deviceAddress)
                },
                object : WifiP2pManager.DnsSdTxtRecordListener {
                    override fun onDnsSdTxtRecordAvailable(
                        fullDomainName: String?,
                        txtRecordMap: MutableMap<String, String>?,
                        srcDevice: WifiP2pDevice?,
                    ) = onServiceAnswer(srcDevice?.deviceAddress)
                },
            )
        }
        // البحث العادي بياخد أول ٨ ثواني؛ بعدها بنجرّب المباشر لوحده
        main.postDelayed({ if (running) discover() }, DELAY_MS)
    }

    /** يتنادى مع onPause: بنفك المجموعة عشان الراديو يرجع زي ما كان. */
    fun stop() {
        // مفيش return مبكر: أي حاجة اتسجلت بتتنضّف مهما كانت الحالة، والنداء بيتكرر بأمان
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
            // مهما حصل: نلغي أي اتصال في النص ونفك المجموعة (الراديو يرجع زي ما كان)
            runCatching { mgr.cancelConnect(ch, null) }
            runCatching { mgr.removeGroup(ch, null) }
            runCatching { localService?.let { mgr.removeLocalService(ch, it, null) } }
            runCatching { mgr.clearServiceRequests(ch, null) }
        }
        localService = null
        servicePeers.clear()
        serviceWaitUntil = 0L
        channel = null
        manager = null
        ctx = null
        node = null
        note = ""
    }

    private fun discover() {
        val mgr = manager ?: return
        val ch = channel ?: return
        // P2P محتاج الواي فاي مفتوح، والتطبيق مش مسموح له يفتحه من أندرويد ١٠
        val wifi = ctx?.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        if (wifi?.isWifiEnabled != true) {
            // بنعيد الفحص كل شوية: أول ما الواي فاي يتفتح، البحث يبدأ لوحده
            note = "wdWifiOff"
            main.postDelayed({ if (running) discover() }, RETRY_MS)
            return
        }
        runCatching {
            val request = WifiP2pDnsSdServiceRequest.newInstance()
            mgr.addServiceRequest(ch, request, null)
            mgr.discoverServices(ch, request, null)
        }
        runCatching {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { if (running) note = "wdSearching" }
                override fun onFailure(reason: Int) {
                    // FAILED/BUSY: بنعيد بعد شوية بدل ما نسيب الحالة معلّقة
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
                if (peers.isEmpty()) { note = "wdSearching"; return@requestPeers }
                // لو البحث العادي شاف حد أصلًا، مش محتاجين نفتح مجموعة P2P
                val already = runCatching {
                    node?.devicesJson()?.contains("online-nearby") == true
                }.getOrDefault(false)
                if (already) return@requestPeers
                val target = peers.firstOrNull { it.status != WifiP2pDevice.CONNECTED }
                    ?: return@requestPeers
                // فيه رد من خدمتنا؟ نختار منه (ترتيب ثابت). لسه بنستنى؟ منوصلش لحد.
                if (servicePeers.isNotEmpty()) { pickServicePeer(); return@requestPeers }
                if (System.currentTimeMillis() < serviceWaitUntil) return@requestPeers
                connectTo(target.deviceAddress)
            }
        }
    }

    /** جهاز ردّ على خدمتنا: بنجمّع الردود اللي بتيجي في نفس اللحظة وبعدها نختار واحد. */
    private fun onServiceAnswer(address: String?) {
        if (!running || address.isNullOrBlank()) return
        val first = servicePeers.isEmpty()
        if (!servicePeers.add(address)) return
        if (first) main.postDelayed({ if (running) pickServicePeer() }, SETTLE_MS)
    }

    /** الاختيار: أصغر عنوان في المجموعة — ترتيب ثابت، فالجهازين بيوصلوا لنفس القرار. */
    private fun pickServicePeer() {
        if (!running || connecting) return
        val address = servicePeers.firstOrNull() ?: return
        connectTo(address)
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
                    // الجهاز ده مشي: نشيله من قائمة الردود ونجرب اللي بعده
                    servicePeers.remove(address)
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

    private fun locationOn(context: Context): Boolean = runCatching {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
        else Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
    }.getOrDefault(true)
}
