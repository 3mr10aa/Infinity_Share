package app.continuum.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * نقطة اتصال محلية (Local-Only Hotspot) بيفتحها التطبيق بنفسه.
 *
 * المشكلة اللي بتحلها: بوابة المتصفح محتاجة الجهازين على نفس الشبكة، ولو
 * التاني على شبكة تانية أو على بيانات الموبايل، الـQR بيوصل لمكان مسدود.
 * هنا الموبايل بيفتح شبكة بنفسه، والـQR بيحمل اسمها ورقمها وعنوان البوابة.
 *
 * الصلاحية: `NEARBY_WIFI_DEVICES` (أندرويد ١٣+) أو `ACCESS_FINE_LOCATION`
 * (قبل كده) — نفس الصلاحية اللي التطبيق بيطلبها للواي فاي مباشر، ومفيش أي
 * صلاحية جديدة ولا نافذة زيادة.
 *
 * الحقيقة اللي لازم تتقال: أغلب الأجهزة بتفصل عن شبكة الواي فاي الموجودة
 * لحظة ما تفتح نقطة اتصال (راديو واحد). يعني لو الجهاز كان على راوتر،
 * هيفصل عنه ويفضل بشبكته الخاصة — وده مقصود: الشبكة الخاصة بتوصّل الجهازين
 * ببعض، والإنترنت مش جزء من المسار.
 */
object Hotspot {
    /** اسم الشبكة ورقمها — بيتكتبوا في الـQR. */
    var ssid: String? = null
        private set
    var passphrase: String? = null
        private set

    /** عنوان الموبايل جوه الشبكة اللي فتحها (لو عرفناه). */
    var address: String? = null
        private set

    /** إحنا فتحنا الشبكة ولا لقيناها مفتوحة أصلًا؟ */
    enum class Mode { NONE, CREATED, EXISTING }
    var mode: Mode = Mode.NONE
        private set

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var callback: WifiManager.LocalOnlyHotspotCallback? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false

    fun isOn(): Boolean = running

    /**
     * هل فيه نقطة اتصال شغالة على الجهاز دلوقتي؟
     *
     * مفيش API عام بيقول «الهوت سبوت مفتوح». `isWifiApEnabled` مخفي،
     * و`getSoftApConfiguration` بيخصّ التطبيق اللي فتح النقطة. الطريقة
     * اللي بتشتغل من غير أي صلاحية: قراءة الإنترفيسات. لما الهوت سبوت يفتح،
     * بيظهر إنترفيس شبكة جديد (ap0 / swlan0 / wlan1 …) بعنوان IPv4 خاص،
     * **ومش** هو الإنترفيس اللي شايل الاتصال بالراوتر.
     *
     * بنستثني إنترفيس الاتصال الحالي بالشبكة، لأن ده بيبقى wlan0 وبيشبه
     * الأسماء دي في بعض الأجهزة.
     */
    fun detectExisting(ctx: Context): Pair<String, String>? {
        val activeIface = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getLinkProperties(cm.activeNetwork)?.interfaceName
        }.getOrNull()
        val apLike = Regex("^(ap\\d*|softap\\d*|swlan\\d*|wlan[1-9]\\d*)$")
        return try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                val name = ni.name ?: continue
                if (!ni.isUp || ni.isLoopback) continue
                if (name == activeIface) continue
                if (!apLike.matches(name)) continue
                val v4 = ni.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress } ?: continue
                return name to (v4.hostAddress ?: continue)
            }
            null
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * يستخدم شبكة موجودة لو فيه واحدة، ويفتح شبكة بنفسه بس لو مفيش.
     *
     * ده اللي بيمنع نافذة النظام «Turn off Mobile Hotspot?»: مش بنطلب من
     * النظام يستبدل شبكة المستخدم، إحنا بنشتغل على شبكته زي ما هي.
     */
    fun ensure(ctx: Context, onResult: (Boolean, String) -> Unit) {
        // الراديو لصاحب واحد: قبل ما نلمس نقطة الاتصال بنفك الواي فاي مباشر
        // بالكامل (مسار + مجموعة) ونستنى الإنترفيس يختفي. من غير كده النظام
        // بيعتبر مجموعة P2P «هوت سبوت» وبيعرض إطفاءه.
        WifiDirectLink.releaseRadio(ctx) { ensureInner(ctx, onResult) }
    }

    private fun ensureInner(ctx: Context, onResult: (Boolean, String) -> Unit) {
        val existing = detectExisting(ctx)
        if (existing != null) {
            mode = Mode.EXISTING
            address = existing.second
            ssid = null
            passphrase = null
            running = false
            onResult(true, "")
            return
        }
        start(ctx) { ok, why ->
            if (ok) mode = Mode.CREATED else mode = Mode.NONE
            onResult(ok, why)
        }
    }

    /**
     * بيفتح النقطة. `onResult` بيترجع على الـmain: true ومعاها السبب لو فشل.
     * مفيش أي نافذة صلاحية هنا — لو الصلاحية مرفوضة بنقولها صريحة.
     */
    fun start(ctx: Context, onResult: (Boolean, String) -> Unit) {
        if (running) { onResult(true, ""); return }
        val app = ctx.applicationContext
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                app, WifiDirectLink.permission()
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            onResult(false, "wdPermission")
            return
        }
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) { onResult(false, "noWifi"); return }
        val before = interfaces()
        val cb = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                reservation = res
                val cfg: WifiConfiguration? = res.wifiConfiguration
                ssid = cfg?.SSID?.trim('"')
                passphrase = cfg?.preSharedKey?.trim('"')
                running = true
                // عنوان الموبايل جوه الشبكة بيتحدد بعد ما الإنترفيس يطلع،
                // ومفيش API بيقوله: بنقرا الإنترفيسات ونقارن.
                Thread {
                    var found: String? = null
                    for (i in 0 until 14) {
                        found = newAddress(before)
                        if (found != null) break
                        Thread.sleep(300)
                    }
                    address = found
                    main.post { onResult(true, "") }
                }.start()
            }

            override fun onStopped() { running = false; clear() }

            override fun onFailed(reason: Int) {
                running = false
                clear()
                main.post { onResult(false, "hotspotFailed:$reason") }
            }
        }
        callback = cb
        try {
            // المسار الواحد المتاح من API 26 لحد 35: الـcallback بيرجّع
            // الحجز (LocalOnlyHotspotReservation). الاسم القديم مت-mark
            // deprecated على 33 بس لسه شغال ومش بيرمي استثناء.
            @Suppress("DEPRECATION")
            wifi.startLocalOnlyHotspot(cb, main)
        } catch (t: Throwable) {
            running = false
            clear()
            onResult(false, t.javaClass.simpleName + ": " + (t.message ?: ""))
        }
    }

    fun stop() {
        runCatching { reservation?.close() }
        reservation = null
        running = false
        clear()
    }

    private fun clear() {
        if (mode != Mode.EXISTING) mode = Mode.NONE
        ssid = null
        passphrase = null
        address = null
        callback = null
    }

    // ------------------------------------------------------- الشبكة والانضمام

    private fun interfaces(): Set<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .toSet()
    } catch (t: Throwable) {
        emptySet()
    }

    /** أول عنوان IPv4 جديد مش لوباك، بعد فتح النقطة. */
    private fun newAddress(before: Set<String>): String? = interfaces()
        .filter { it !in before && !it.startsWith("127.") }
        .firstOrNull()

    /**
     * انضمام الجهاز التاني للشبكة دي من جوه التطبيق.
     *
     * الحقيقة: أندرويد بيعرض نافذة نظام («الاتصال بـ…؟») وبيتطلب دوسة واحدة،
     * ومفيش API بيشيلها. مفيش صلاحية زيادة مطلوبة — الصلاحية نفسها اللي فوق.
     */
    fun join(ctx: Context, ssid: String, pass: String, timeoutMs: Long = 45_000L, onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < 29) { onResult(false); return }
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) { onResult(false); return }
        val spec = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .apply { if (pass.isNotBlank()) setWpa2Passphrase(pass) }
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        var done = false
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (done) return
                // مش بنقول «نجح» بمجرد الإشعار: لازم الشبكة تكون واي فاي
                // ومربوطة بالعملية فعلًا. غير كده اللي بعده هيفشل بصمت.
                val caps = cm.getNetworkCapabilities(network)
                val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                val bound = runCatching { cm.bindProcessToNetwork(network) }.getOrDefault(false)
                if (!isWifi || !bound) { done = true; main.post { onResult(false) }; return }
                done = true
                main.post { onResult(true) }
            }

            override fun onUnavailable() {
                if (done) return
                done = true
                main.post { onResult(false) }
            }
        }
        try {
            cm.requestNetwork(request, cb, timeoutMs.toInt())
        } catch (t: Throwable) {
            onResult(false)
        }
    }
}
