package app.continuum.share

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import uniffi.continuum_share_ffi.NodeHandle
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * بطاقة الاتصال المباشر — نفس الكائن في تاب الاستقبال وتاب الإرسال.
 *
 * **حالة واحدة بس بتتحكم في الـQR:** البوابة جاهزة أو لأ. الـQR مش بيتعرض غير لما
 * تكون جاهزة فعلًا، ومفيش حالة «تقريبًا جاهز» ومفيش QR بديل ومفيش سبينر. لما تكون
 * مش جاهزة، البطاقة بتقول السبب بكلمة واحدة من مفاتيح موجودة، وبتدي إجراء واحد —
 * والشاشة نفسها **عمرها ما بتطلب صلاحية**؛ بتنده [onFix] وسايباه للمضيف يقرر،
 * لأن المفاتيح المانعة محتاجة تلات إجراءات مختلفة.
 */
object P2pGate {

    /** أي مفتاح من دول معناه: مفيش QR. */
    private val BLOCKING = setOf(
        "wdPermission", "wdPermissionLoc", "wdLocationOff", "wdWifiOff", "wdUnsupported"
    )

    /**
     * [ready] هي اللي بتفتح الـQR. [noteKey] مفتاح نص موجود في [Strings]
     * (فاضي = مفيش حاجة تتقال)، و[instanceName] اسم خدمتنا اللي بيتحط في الحمولة
     * وبيبعت معاه الباعت بدل ما يعتمد على عنوان بيتغيّر.
     */
    data class State(
        val ready: Boolean,
        val noteKey: String,
        val instanceName: String,
        val selfAddress: String?,
    )

    /**
     * اسم الخدمة ثابت طول عمر العملية (مشتق من ANDROID_ID)، وحسابه SHA-256 —
     * فبيتحسب مرة واحدة بدل ما يتحسب مع كل recomposition.
     */
    private var instanceCache: String? = null

    private fun instanceOf(ctx: Context): String {
        instanceCache?.let { return it }
        val v = runCatching { WifiDirectLink.serviceInstanceName(ctx) }.getOrDefault("")
        if (v.isNotEmpty()) instanceCache = v
        return v
    }

    /** قراءة واحدة للحالة — مفيش أي طلب صلاحية ومفيش أي تشغيل من هنا. */
    fun state(ctx: Context): State {
        val key = runCatching { WifiDirectLink.noteTextKey() }.getOrDefault("")
        val ready = runCatching {
            WifiDirectLink.enabled(ctx) && WifiDirectLink.supported(ctx) && key !in BLOCKING
        }.getOrDefault(false)
        return State(
            ready = ready,
            noteKey = key,
            instanceName = instanceOf(ctx),
            selfAddress = WifiDirectLink.selfAddress,
        )
    }

    fun advertise(ctx: Context, alias: String) {
        runCatching { WifiDirectLink.advertise(ctx, alias) }
    }

    fun stopAdvertising() {
        runCatching { WifiDirectLink.stopAdvertise() }
    }
}

/**
 * حمولة الاتصال: حزمة مسارات لجهاز واحد، بإصدار.
 *
 * كل حقل ما عدا الكود اختياري، فـQR ناقص عنوان P2P لسه QR صح — الباعت بيلاقي
 * الخدمة باسمها ([P2pGate.State.instanceName]) مش بعنوان بيتغيّر بعد كل ريستارت.
 * الترتيب مش جزء من المعنى: الباعت هو اللي بيقرر يجرّب إيه الأول.
 */
object Handshake {

    const val SCHEME = "infinity://r/1"

    fun payload(
        code: String?,
        lan: List<String>,
        selfAddress: String?,
        instance: String,
    ): String {
        val parts = mutableListOf<String>()
        code?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += "c=$it" }
        if (lan.isNotEmpty()) parts += "l=" + lan.joinToString(",")
        selfAddress?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += "p=$it" }
        instance.trim().takeIf { it.isNotEmpty() }?.let { parts += "s=$it" }
        return if (parts.isEmpty()) "" else "$SCHEME?" + parts.joinToString("&")
    }
}

/**
 * عناويننا على الشبكة المحلية + المنفذ اللي النواة فتحته فعلًا.
 *
 * المنفذ بيتقرا من التشخيص (`listening[].boundPort`) مش من الإعدادات: لو المنفذ
 * المطلوب كان مشغول، النواة بتفتح غيره، والـQR لازم يقول اللي بيتسمع عليه دلوقتي.
 */
object LanEndpoints {

    private fun tlsPort(node: NodeHandle): Int? = try {
        val arr = JSONObject(node.diagnosticsJson()).optJSONArray("listening")
        var found: Int? = null
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                if (e.optString("name") == "tcp") {
                    val p = e.optInt("boundPort", 0)
                    if (p > 0) found = p
                }
            }
        }
        found
    } catch (t: Throwable) {
        null
    }

    /** `ip:port` لكل واجهة شغالة — الأكثر أولوية الأول، من غير تكرار. */
    fun list(node: NodeHandle): List<String> {
        val port = tlsPort(node) ?: return emptyList()
        val out = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (nif in Collections.list(ifaces)) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        out += "$ip:$port"
                    }
                }
            }
        } catch (t: Throwable) {
            return out
        }
        return out.distinct()
    }
}

/**
 * النداء الوحيد لمرسام الـQR في النواة. لو اسمه في الـbinding اختلف، التعديل هنا
 * وبس. بيرجّع null لو المرسام رفض النص — والبطاقة ساعتها بتعرض الكود لوحده.
 */
fun handshakeQr(node: NodeHandle, text: String): Bitmap? = try {
    if (text.isEmpty()) null else qrBitmap(node.qrSvg(text))
} catch (t: Throwable) {
    null
}

/**
 * صف بوابة: اسم، وحالة حقيقية بسطر واحد، ونقطة لون. مفيش مفتاح تشغيل هنا —
 * الشاشة بتعرض الحقيقة، والتقفيل مكانه الإعدادات.
 */
@Composable
fun GatewayRow(
    g: Glass,
    title: String,
    subtitle: String,
    dot: Color,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                subtitle, color = g.mute, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        trailing?.invoke()
    }
}

/**
 * بطاقة الاتصال: الـQR والكود، أو السبب والإجراء الواحد.
 *
 * [qr] بيتحسب من الحالة في الشاشة الأم، فالبطاقة دي بترسم اللي وصلها. لما
 * [P2pGate.State.selfAddress] يوصل متأخر، الحمولة بتتغيّر والـQR بيتعاد رسمه —
 * مفيش مكان بيحتفظ بالعنوان مرة واحدة.
 */
@Composable
fun HandshakeTile(
    g: Glass,
    lang: String,
    code: String?,
    gate: P2pGate.State,
    qr: Bitmap?,
    onFix: (String) -> Unit,
) {
    fun t(k: String) = Strings.t(lang, k)
    GlassCard(g, Modifier.fillMaxWidth(), strong = true) {
        // مفيش QR (مفيش كود أو مفيش عنوان شبكة ولا P2P جاهز): السبب والإجراء بس
        if (qr == null) {
            Text(
                t(gate.noteKey.ifBlank { "off" }), color = g.ink, fontSize = 15.sp,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { onFix(gate.noteKey) }, Modifier.fillMaxWidth()) {
                Text(t("openSettings"))
            }
            return@GlassCard
        }
        Text(
            t("pairCode"), color = g.mute, fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp
        )
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (qr != null) {
                Box(
                    Modifier.size(196.dp).clip(RoundedCornerShape(22.dp))
                        .background(Color.White)
                        .border(1.dp, g.teal.copy(alpha = 0.38f), RoundedCornerShape(22.dp))
                        .padding(9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(qr.asImageBitmap(), null, Modifier.size(178.dp))
                }
            }
        }
        if (code != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                code, color = g.teal, fontSize = 32.sp, fontWeight = FontWeight.Bold,
                letterSpacing = 8.sp, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        // الشبكة المحلية كفاية للـQR؛ واي فاي مباشر بيتضاف لما يجهز. لو مش جاهز نقول ليه.
        if (!gate.ready && gate.noteKey.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                t(gate.noteKey), color = g.mute, fontSize = 12.sp,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** المسار اللي وصّل فعلًا — للعرض في سطر التحويل لاحقًا. */
enum class Route { LAN, P2P }

data class ScanBundle(
    val code: String,
    val lan: List<String>,
    val p2pAddress: String?,
    val instance: String?,
)

sealed class ScanOutcome {
    data class Paired(val device: Device, val route: Route, val sas: String) : ScanOutcome()
    object NotOurs : ScanOutcome()
    object Unreachable : ScanOutcome()
}

/** قراءة حمولة `infinity://r/1?...` — أي حاجة تانية null. حقول مجهولة بتتسكّت (توافق للأمام). */
fun parseBundle(raw: String): ScanBundle? {
    val s = raw.trim()
    if (!s.startsWith(Handshake.SCHEME + "?")) return null
    val q = s.substringAfter('?')
    val m = q.split('&').mapNotNull {
        val i = it.indexOf('=')
        if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
    }.toMap()
    val code = m["c"]?.filter { it.isDigit() }?.takeIf { it.length == 6 } ?: return null
    val lan = m["l"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
    return ScanBundle(code, lan, m["p"]?.takeIf { it.isNotBlank() }, m["s"]?.takeIf { it.isNotBlank() })
}

/** هل العنوان ده على نفس الشبكة الفرعية بتاعة واحدة من واجهاتنا؟ */
private fun sameSubnet(host: String): Boolean = try {
    val target = java.net.InetAddress.getByName(host).address
    var hit = false
    for (nif in Collections.list(NetworkInterface.getNetworkInterfaces() ?: return false)) {
        if (!nif.isUp || nif.isLoopback) continue
        for (ia in nif.interfaceAddresses) {
            val a = ia.address
            if (a !is Inet4Address) continue
            val bits = ia.networkPrefixLength.toInt()
            val mask = if (bits == 0) 0 else (-1 shl (32 - bits))
            fun v(b: ByteArray) = ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or
                ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
            if ((v(a.address) and mask) == (v(target) and mask)) hit = true
        }
    }
    hit
} catch (t: Throwable) {
    false
}

/**
 * سلم المسارات بعد المسح، من غير ما نسأل المستخدم أي حاجة:
 * ١) عنوان شبكة محلية على نفس الشبكة الفرعية (سقف انتظار ١.٢ ثانية)،
 * ٢) واي فاي مباشر بالاسم (لو شغال)، ٣) فشل واضح.
 * بعد ما مسار يثبت إنه جهازنا: اقتران بالكود. كل مسار فاشل بينزل للي بعده لوحده.
 */
suspend fun connectFromScan(node: NodeHandle, b: ScanBundle): ScanOutcome {
    val port0 = b.lan.firstOrNull()?.substringAfterLast(':')?.toIntOrNull() ?: 53317
    var endpoint: String? = null
    var route = Route.LAN
    // ١) الشبكة المحلية
    for (ep in b.lan) {
        val host = ep.substringBeforeLast(':')
        val port = ep.substringAfterLast(':', "").toIntOrNull() ?: continue
        if (!sameSubnet(host)) continue
        // خيط منفصل: النداء بيتحجب، والمهلة لازم ترجع في ١.٢ ثانية مهما حصل
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        Thread { done.complete(runCatching { node.addPeer(host, port.toUShort()) }.isSuccess) }.start()
        val ok = kotlinx.coroutines.withTimeoutOrNull(1200) { done.await() } ?: false
        if (ok) { endpoint = ep; break }
    }
    // ٢) واي فاي مباشر
    if (endpoint == null && b.instance != null) {
        val go = kotlinx.coroutines.suspendCancellableCoroutine<String?> { c ->
            WifiDirectLink.connectToService(b.instance) { r -> if (c.isActive) c.resume(r) {} }
        }
        if (go != null) { endpoint = "$go:$port0"; route = Route.P2P }
    }
    val ep = endpoint ?: return ScanOutcome.Unreachable
    return try {
        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            JSONObject(node.pair(ep, b.code))
        }
        val d = r.optJSONObject("device") ?: return ScanOutcome.NotOurs
        val id = d.optString("deviceId")
        if (id.isEmpty()) return ScanOutcome.NotOurs
        ScanOutcome.Paired(
            Device(id, d.optString("alias"), "online-nearby", true, listOf(ep),
                System.currentTimeMillis() / 1000, null, false),
            route, r.optString("sasCode"),
        )
    } catch (t: Throwable) {
        android.util.Log.w("Infinity", "pair", t)
        ScanOutcome.Unreachable
    }
}
