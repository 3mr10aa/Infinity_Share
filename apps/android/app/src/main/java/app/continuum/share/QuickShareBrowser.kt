package app.continuum.share

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * البحث عن أجهزة Quick Share على الشبكة — النوع `_FC9F5ED42C8A._tcp`.
 *
 * ده الاتجاه اللي كان ناقص: التطبيق كان بيسجّل السجل بتاعه (فالتابلت يشوفنا)،
 * بس مفيش أي حاجة عنده بتدوّر على أجهزة Quick Share تانية. من غير الجزء ده
 * إحنا بنعلن ومش بنشوف.
 *
 * بيقرا نفس اللي `QuickShareMdns` بيكتبه:
 *  - **اسم الـinstance**: base64url لـ١٠ بايت، البايتات ١..٤ فيها معرّف الـendpoint.
 *  - **TXT `n`**: base64url لـEndpointInfo — `[header][metadata 16][len][اسم UTF-8]`.
 *  - **المنفذ** من SRV، و**العنوان** من الـresolve.
 *
 * قيدان من أندرويد بيتعامل معاهم هنا:
 *  1. `resolveService` واحد في المرة على API < 30، وبيترمي `IllegalStateException`
 *     لو نادى واحد لسه شغال — فبنستخدم طابور ومسّاح واحد.
 *  2. كل التعديلات على الـmain thread، لأن قوائم Compose مش thread-safe.
 */
object QuickShareBrowser {
    /** جهاز Quick Share اتشاف على الشبكة. */
    data class Peer(
        val instance: String,
        val name: String,
        val host: String,
        val port: Int,
        val endpointId: String,
    )

    /** حالة مختصرة للواجهة: "qsBOn" / "qsBFailed" / "qsBNoNsd" / فاضي. */
    var note by mutableStateOf("")
        private set

    /** الأجهزة المكتشفة، الأحدث الأول. */
    val peers = mutableStateListOf<Peer>()

    /** صيغة NsdManager: من غير نقطة في الآخر ومن غير `local.` */
    private const val SERVICE_TYPE = "_FC9F5ED42C8A._tcp"

    private val main = Handler(Looper.getMainLooper())

    private var ctx: Context? = null
    private var nsd: NsdManager? = null
    private var listener: NsdManager.DiscoveryListener? = null

    /** فيه resolve ماشي دلوقتي — على API < 30 مينفعش اتنين. */
    private var resolving = false

    private val queue = ArrayDeque<NsdServiceInfo>()

    fun start(context: Context) {
        val c = context.applicationContext
        ctx = c
        if (listener != null) return
        val manager = c.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (manager == null) {
            note = "qsBNoNsd"
            return
        }
        nsd = manager
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                note = "qsBOn"
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                note = "qsBFailed"
                // لازم نلغي المسجّل، وإلا كل نداء start جديد هيقول «شغال» وهو مش شغال
                listener = null
                runCatching { manager.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                note = ""
            }

            override fun onDiscoveryStopped(serviceType: String) {
                note = ""
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post { enqueue(info) }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                val gone = info.serviceName
                main.post { peers.removeAll { it.instance == gone } }
            }
        }
        listener = l
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure {
                listener = null
                note = "qsBFailed"
            }
    }

    fun stop() {
        val l = listener
        listener = null
        queue.clear()
        resolving = false
        if (l != null) runCatching { nsd?.stopServiceDiscovery(l) }
        peers.clear()
        note = ""
    }

    // ------------------------------------------------------------ الطابور

    private fun enqueue(info: NsdServiceInfo) {
        // سجلنا إحنا بيظهر هنا كمان — بنستثنيه بمعرّف الـendpoint بتاعنا.
        val c = ctx
        if (c != null && decodeEndpointId(info.serviceName) == ownEndpointId(c)) return
        queue.addLast(info)
        drain()
    }

    private fun drain() {
        if (resolving) return
        val manager = nsd ?: return
        val next = queue.removeFirstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        val started = runCatching {
            manager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        resolving = false
                        main.post { drain() }
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        resolving = false
                        val peer = parse(serviceInfo)
                        main.post {
                            if (peer != null) {
                                peers.removeAll { it.instance == peer.instance }
                                peers.add(0, peer)
                            }
                            drain()
                        }
                    }
                },
            )
        }
        if (started.isFailure) {
            resolving = false
            main.post { drain() }
        }
    }

    // ------------------------------------------------------------ التحليل

    @Suppress("DEPRECATION")
    private fun parse(info: NsdServiceInfo): Peer? {
        val port = info.port
        if (port <= 0) return null
        val host = runCatching { info.host?.hostAddress }.getOrNull()
        if (host.isNullOrBlank()) return null
        // انعكاس ذاتي: الجهاز بيلاقي نفسه (R4)
        if (isOwnAddress(host)) return null
        val raw = runCatching { info.attributes?.get("n") }.getOrNull()
        val name = raw?.let { decodeName(it) } ?: decodeInstanceName(info.serviceName) ?: info.serviceName
        return Peer(
            instance = info.serviceName,
            name = name,
            host = host,
            port = port,
            endpointId = decodeEndpointId(info.serviceName) ?: "",
        )
    }

    /** TXT `n`: `[header][metadata 16][len][اسم UTF-8]` مشفّر base64url. */
    private fun decodeName(txt: ByteArray): String? = runCatching {
        val raw = Base64.decode(
            String(txt, Charsets.US_ASCII),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        if (raw.size < 18) return@runCatching null
        val length = raw[17].toInt() and 0xFF
        if (length <= 0 || raw.size < 18 + length) return@runCatching null
        String(raw, 18, length, Charsets.UTF_8).trim().ifEmpty { null }
    }.getOrNull()

    /** اسم الـinstance: base64url لـ١٠ بايت، البايتات ١..٤ معرّف الـendpoint. */
    private fun decodeInstanceName(instance: String): String? =
        decodeEndpointId(instance)?.let { "Quick Share · $it" }

    private fun decodeEndpointId(instance: String): String? = runCatching {
        val raw = Base64.decode(
            instance,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        if (raw.size < 5) return@runCatching null
        String(raw, 1, 4, Charsets.US_ASCII)
    }.getOrNull()

    /** عنوان من عناوين الجهاز نفسه — الصف ده مش جهاز تاني. */
    private fun isOwnAddress(host: String): Boolean = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress }
            .toSet()
            .contains(host)
    }.getOrDefault(false)

    private fun ownEndpointId(context: Context): String =
        runCatching { String(QuickShareBle.endpointId(context), Charsets.US_ASCII) }.getOrDefault("")
}
