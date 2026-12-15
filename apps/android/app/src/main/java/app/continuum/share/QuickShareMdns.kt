package app.continuum.share

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.infinity.quickshare.p0.QuickShareInboxService
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * إعلان Quick Share على الواي فاي (mDNS) — الخدمة `_FC9F5ED42C8A._tcp`.
 *
 * إعلان البلوتوث بيخلّي الجهاز يبان، لكن شيت Quick Share بيبني قايمته من الـmDNS
 * أساسًا: جهاز مالوش سجل على الخدمة دي مش بيظهر في الشيت أصلاً. السجل هنا هو اللي
 * بيكمّل الصورة — نفس اسم الجهاز، ونفس معرّف الـendpoint اللي على البلوتوث، وعنوان
 * IPv4 والمنفذ اللي بنسمع عليه فعلاً.
 *
 * الشكل على السلك ثابت في البروتوكول، مفيش قيمة مخترعة هنا:
 *  - **اسم الـinstance** = base64url لـ١٠ بايت: `0x23` + ٤ حروف/أرقام (معرّف
 *    الـendpoint) + `FC 9F 5E` + بايتين أصفار. الـ٤ حروف هما نفسهم اللي في إطار
 *    البلوتوث، فالطرف التاني بيربط الرؤيتين لجهاز واحد.
 *  - **TXT `n`** = base64url لـEndpointInfo. الخام بيخلّي GMS يرمي
 *    `EndpointParsingFailure` ويشيل الجهاز من الشيت.
 *  - **TXT `IPv4`** = عنواننا على الشبكة، **`f`** = تردد الواي فاي، **`b`** = ماك
 *    البلوتوث (لـRFCOMM fallback عند المرسل — بينزل بس لو النظام رجّعه حقيقي).
 *
 * مقفول افتراضيًا وورا **نفس** toggle البلوتوث: مفيش أي تسجيل قبل ما المستخدم
 * يفعّله، وبيتشال أول ما الـtoggle يتقفل. وفي الخلفية بيسكت إلا لو المستخدم مفعّل
 * «الاستقبال في الخلفية».
 *
 * مفيش تغيير في `device_id` ولا `endpoint_id`: المعرّف بيتقرا من نفس المكان اللي
 * البلوتوث بيقرا منه، فالإعلانين بيفضلوا نفس الجهاز.
 */
object QuickShareMdns {
    /** حالة مختصرة للواجهة: "mdnsOn" / "mdnsNoWifi" / "mdnsFailed" / "mdnsUnsupported" / فاضي. */
    var note by mutableStateOf("")
        private set

    // ------------------------------------------------- ثوابت البروتوكول

    /** صيغة NsdManager: من غير نقطة في الآخر ومن غير `local.` */
    private const val SERVICE_TYPE = "_FC9F5ED42C8A._tcp"
    private const val INSTANCE_LEN = 10
    private const val ENDPOINT_ID_LEN = 4
    private const val PCP_BYTE = 0x23
    private val SERVICE_HASH = byteArrayOf(0xFC.toByte(), 0x9F.toByte(), 0x5E.toByte())

    /** version=1 | ظاهر (مش مخفي) | PHONE — الاسم بيتبعت مع الإعلان عشان يبان في الشيت. */
    private const val HEADER_VISIBLE_PHONE = 0x22
    private const val METADATA_LEN = 16
    private const val MAX_NAME_LEN = 0xFF

    /** كل ما الـIP أو المنفذ يتغيّر، بنعيد التسجيل في التكة اللي بعدها. */
    private const val REFRESH_MS = 20_000L

    /**
     * أول إعادة محاولة بعد فشل تسجيل، بالمللي ثانية. الفشل الأول بيحصل غالبًا
     * عشان NsdManager لسه بيفتح، والثانية اللي بعده هي اللي بتفرق — استنّى
     * التكة (٢٠ ثانية) كان بيخلّي الجهاز مختفي طول الوقت ده.
     */
    private const val RETRY_MIN_MS = 300L

    private val main = Handler(Looper.getMainLooper())

    private var ctx: Context? = null
    private var running = false
    private var foreground = true

    /** فيه نداء تسجيل أو إلغاء ماشي دلوقتي — بنستنى رد NsdManager قبل أي خطوة تانية. */
    @Volatile
    private var inFlight = false

    /** اللي المفروض نعلنه دلوقتي `"ip:port"`، أو null لو المفروض نسكت. */
    @Volatile
    private var desired: String? = null

    /** المسجل فعلاً `"ip:port"`، أو null لو مفيش تسجيل حي. */
    @Volatile
    private var live: String? = null
    private var listener: NsdManager.RegistrationListener? = null

    /** تأخير إعادة المحاولة الحالي — بيتضاعف مع كل فشل لحد التكة. */
    private var retryDelayMs = RETRY_MIN_MS

    private val retry = Runnable { if (running) step() }

    // ---------------------------------------------------------------- الإعداد

    private fun prefs(context: Context) =
        context.getSharedPreferences("infinity", Context.MODE_PRIVATE)

    /**
     * المفتاح لوحده — مفيش نافذة زمنية هنا.
     *
     * السجل ده هو اللي بيعرّفنا، وربطه بنافذة الاستقبال كان بيخلّي الجهاز يختفي
     * في صمت بعد ربع ساعة. القرار كله بقى في ShareEngine.
     */
    fun enabled(context: Context) =
        prefs(context).getBoolean("bleQuickShare", false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("bleQuickShare", value).apply()
        if (value) {
            if (running) reconcile() else start(context)
        } else {
            stop()
        }
    }

    // ------------------------------------------------------------- دورة الحياة

    /** يتنادى مع onResume. مابيعملش حاجة لو الـtoggle مقفول. */
    fun start(context: Context) {
        ctx = context.applicationContext
        // مفيش فرض «مقدمة» هنا: المحرك بينادي start كل تكة، والفرض كان بيلغي
        // setForeground اللي جاي بعده. الوضع الحقيقي بييجي من setForeground.
        if (running) {
            reconcile()
            return
        }
        running = true
        note = ""
        reconcile()
        main.postDelayed(tick, REFRESH_MS)
    }

    /** يتنادى مع onPause: بنسكت إلا لو المستخدم طالب استقبال في الخلفية. */
    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (running) reconcile()
    }

    /**
     * نكزة فورية: بنعيد التقييم حالًا بدل ما نستنى التكة الجاية.
     *
     * المحرك بيناديها أول ما منفذ المستقبل يظهر، فالسجل بيتسجل في اللحظة اللي
     * بيبقى فيها المنفذ حقيقي — مش بنسجّل بمنفذ غلط ونستبدله بعد ٢٠ ثانية.
     */
    fun refresh() {
        if (running) reconcile() else ctx?.let { start(it) }
    }

    /** إيقاف كامل — بيتنادى لما الـtoggle يتقفل. */
    fun stop() {
        running = false
        foreground = false
        main.removeCallbacks(tick)
        main.removeCallbacks(retry)
        desired = null
        unregister()
        note = ""
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            reconcile()
            main.postDelayed(this, REFRESH_MS)
        }
    }

    // ---------------------------------------------------------------- البوابة

    /**
     * بيحدد المطلوب: مفعّل + (في المقدمة أو استقبال في الخلفية) + فيه IPv4.
     * أي شرط ناقص = مفيش إعلان، والسبب بيتكتب للحالة.
     */
    private fun reconcile() {
        if (!running) return
        val c = ctx ?: return
        if (!enabled(c)) {
            desired = null
            step()
            note = ""
            return
        }
        if (!foreground && !Prefs.receiveBg(c)) {
            desired = null
            step()
            note = ""
            return
        }
        val ip = localIpv4()
        if (ip == null) {
            desired = null
            step()
            note = "mdnsNoWifi"
            return
        }
        // المنفذ من مستقبل Quick Share نفسه. لو المستقبل مش شغال مفيش سجل
        // خالص: إعلان منفذ ميت أسوأ من عدم الإعلان، لأن الطرف التاني بيجرّب
        // يتصل ويفشل بدل ما يشوفنا من الأساس.
        val port = port()
        if (port == null) {
            desired = null
            step()
            note = "mdnsNoReceiver"
            return
        }
        desired = "$ip:$port"
        step()
    }

    /**
     * خطوة واحدة في الآلة: المسجل مش المطلوب = نشيله، ومفيش تسجيل = نسجل،
     * والمسجل هو المطلوب = مفيش حاجة. إعادة التسجيل بتحصل بعد رد الإلغاء،
     * لأن NsdManager بيرفض تسجيل جديد قبل ما الإلغاء يخلص.
     */
    private fun step() {
        val want = desired
        if (want == null) {
            if (live != null) unregister()
            return
        }
        if (inFlight) return
        if (live == want) {
            note = "mdnsOn"
            return
        }
        if (live != null) {
            unregister()
            return
        }
        register(want)
    }

    // -------------------------------------------------------------- التسجيل

    private fun register(target: String) {
        val c = ctx ?: return
        val ip = target.substringBeforeLast(':')
        val p = target.substringAfterLast(':').toIntOrNull() ?: return
        val nsd = c.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            note = "mdnsUnsupported"
            return
        }
        val service = buildInfo(c, ip, p)
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                inFlight = false
                live = target
                retryDelayMs = RETRY_MIN_MS
                main.removeCallbacks(retry)
                // لو الوجهة اتغيّرت (أو الـtoggle اتقفل) وإحنا بنسجل، بنصحّح بعد كده
                if (desired == target) note = "mdnsOn" else main.post { step() }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                inFlight = false
                live = null
                listener = null
                if (running) {
                    note = "mdnsFailed"
                    // إعادة محاولة فورية بدل استنّاء التكة. التأخير بيتضاعف لو
                    // الفشل اتكرر (٣٠٠ms ← ٦٠٠ ← … ← ٢٠ ثانية) عشان ما نلفّش
                    // على الفاضي لو NsdManager رافض على طول.
                    scheduleRetry()
                }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                inFlight = false
                live = null
                listener = null
                step()
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                inFlight = false
                live = null
                listener = null
                if (running) note = "mdnsFailed"
            }
        }
        listener = l
        inFlight = true
        runCatching { nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure {
                inFlight = false
                listener = null
                note = "mdnsFailed"
            }
    }

    /** بترتّب محاولة تسجيل قريبة، وبتباعد المحاولات لو الفشل مستمر. */
    private fun scheduleRetry() {
        main.removeCallbacks(retry)
        main.postDelayed(retry, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(REFRESH_MS)
    }

    private fun unregister() {
        if (inFlight) return
        val l = listener
        val nsd = ctx?.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (l == null || nsd == null) {
            listener = null
            live = null
            return
        }
        inFlight = true
        runCatching { nsd.unregisterService(l) }
            .onFailure {
                inFlight = false
                listener = null
                live = null
            }
    }

    /** السجل نفسه: اسم الـinstance + المنفذ + TXT. */
    private fun buildInfo(c: Context, ip: String, port: Int): NsdServiceInfo {
        val info = NsdServiceInfo()
        info.serviceType = SERVICE_TYPE
        info.serviceName = instanceName(c)
        info.port = port
        info.setAttribute("n", base64Url(endpointInfo(c)))
        info.setAttribute("IPv4", ip)
        frequencyMhz(c)?.let { info.setAttribute("f", it.toString()) }
        // `b` بيرجع فاضي على أندرويد الحديث (النظام بيرجّع ماك وهمي)، فبينزل بس
        // لما يبقى حقيقي — ماك غلط أسوأ من غيابه لأن المرسل بيجرّب RFCOMM عليه.
        bluetoothMac(c)?.let { mac ->
            info.setAttribute("b", base64(mac.toByteArray(Charsets.US_ASCII)))
        }
        return info
    }

    /** base64url لـ١٠ بايت — نفس تخطيط البروتوكول بالبايت. */
    private fun instanceName(c: Context): String {
        val raw = ByteArray(INSTANCE_LEN)
        raw[0] = PCP_BYTE.toByte()
        val id = QuickShareBle.endpointId(c)
        id.copyInto(raw, destinationOffset = 1, startIndex = 0, endIndex = minOf(id.size, ENDPOINT_ID_LEN))
        SERVICE_HASH.copyInto(raw, destinationOffset = 1 + ENDPOINT_ID_LEN)
        // آخر بايتين أصفار (ByteArray بتبدأ مصفّرة)
        return base64Url(raw)
    }

    /** EndpointInfo ظاهر: هيدر + ١٦ بايت metadata + طول الاسم + الاسم UTF-8. */
    /** نفس البايتات اللي بنعلنها — الإرسال بياخدها عشان الطرف التاني يشوف اسمنا. */
    internal fun endpointInfoBytes(c: Context): ByteArray = endpointInfo(c)

    /** الاسم الظاهر: مميز عن الرسمي، عشان يبانوا صفين مختلفين من نفس الموبايل. */
    private fun displayName(c: Context): String {
        val base = Prefs.alias(c)?.takeIf { it.isNotBlank() } ?: "Infinity"
        val suffix = Strings.t(Prefs.lang(c), "qsNameSuffix")
        return "$base $suffix".take(40)
    }

    private fun endpointInfo(c: Context): ByteArray {
        val name = nameBytes(displayName(c))
        val out = ByteArray(1 + METADATA_LEN + 1 + name.size)
        out[0] = HEADER_VISIBLE_PHONE.toByte()
        QuickShareBle.metadata(c).copyInto(out, destinationOffset = 1, startIndex = 0, endIndex = METADATA_LEN)
        out[1 + METADATA_LEN] = name.size.toByte()
        name.copyInto(out, destinationOffset = 2 + METADATA_LEN)
        return out
    }

    /** الاسم بيتقص على حد حرف كامل، مش على حد بايت (الطول في بايت UTF-8). */
    private fun nameBytes(name: String): ByteArray {
        val full = name.toByteArray(Charsets.UTF_8)
        if (full.size <= MAX_NAME_LEN) return full
        var end = name.length
        while (end > 0 && name.substring(0, end).toByteArray(Charsets.UTF_8).size > MAX_NAME_LEN) end--
        return name.substring(0, end).toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------------------------------ الشبكة

    /** IPv4 الحقيقي بتاعنا: بنفضّل الواي فاي، ومفيش loopback ولا 0.0.0.0. */
    private fun localIpv4(): String? = runCatching {
        val found = mutableListOf<Pair<String, String>>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        // Collections.list بدل التكرار على Enumeration مباشرة — أوضح وأأمن للقراءة
        for (nif in java.util.Collections.list(interfaces)) {
            if (!nif.isUp || nif.isLoopback) continue
            for (addr in java.util.Collections.list(nif.inetAddresses)) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    found += nif.name to (addr.hostAddress ?: continue)
                }
            }
        }
        (found.firstOrNull { it.first.startsWith("wlan") } ?: found.firstOrNull())?.second
    }.getOrNull()

    /**
     * المنفذ اللي بنعلنه: منفذ مستقبل Quick Share الحقيقي، مفيش غيره.
     * (قبل كده كان منفذ النواة 53317 — وده مستمع TLS مش مستقبل Quick Share،
     * فأول اتصال من الطرف التاني كان بيفشل.)
     */
    private fun port(): Int? = QuickShareInboxService.listeningPort()

    @Suppress("DEPRECATION")
    private fun frequencyMhz(c: Context): Int? = runCatching {
        val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return@runCatching null
        val f = wm.connectionInfo?.frequency ?: return@runCatching null
        if (f > 0) f else null
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun bluetoothMac(c: Context): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(c, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@runCatching null
        }
        val mgr = c.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val mac = mgr?.adapter?.address ?: return@runCatching null
        if (mac.isBlank() || mac == "02:00:00:00:00:00") null else mac
    }.getOrNull()

    // ---------------------------------------------------------------- ترميز

    private fun base64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun base64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)
}
