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

    /**
     * حمولة انضمام واي فاي قياسية — دي اللي كاميرا الآيفون والماك وأندرويد
     * بتفهمها وتقترح الانضمام للشبكة على طول، من غير أي تطبيق عندنا.
     */
    fun wifiJoinPayload(ssid: String, passphrase: String?): String {
        val s = ssid.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:")
        val p = (passphrase ?: "").replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:")
        return if (p.isBlank()) "WIFI:T:nopass;S:$s;;" else "WIFI:T:WPA;S:$s;P:$p;;"
    }

    fun payload(
        code: String?,
        lan: List<String>,
        selfAddress: String?,
        instance: String,
        hotspotSsid: String? = null,
        hotspotPass: String? = null,
    ): String {
        val parts = mutableListOf<String>()
        code?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += "c=$it" }
        if (lan.isNotEmpty()) parts += "l=" + lan.joinToString(",")
        // `p` بيتكتب بس لو كان عنوان IP فعلاً. اللي بيوصله من الواي فاي مباشر هو
        // عنوان MAC للجهاز، والقارئ بيدوّر على IPv4 فكان بيرمي الحقل في كل مرة —
        // يعني كان بيتكتب في الباركود وميت من الأول. الاسم (`s`) هو اللي بيتعوّل
        // عليه في الحالة دي، وده اللي بيتقرا فعلًا.
        val p2p = selfAddress?.trim().orEmpty()
        // عنوان واي فاي مباشر (MAC) بيتكتب في `d`: ده اللي بيدّي الماسح جهازًا
        // يعمل معاه مجموعة P2P من غير أي شبكة. `p` فضل لعنوان IP زي ما كان.
        if (isMac(p2p)) parts += "d=$p2p" else if (isIpv4(p2p)) parts += "p=$p2p"
        instance.trim().takeIf { it.isNotEmpty() }?.let { parts += "s=$it" }
        // شبكة التطبيق: اسم ورقم، عشان تطبيقنا ينضم لوحده. الكاميرا العادية
        // بتقرا الحمولة القياسية ([wifiJoinPayload]) اللي بتتعرض في QR تاني.
        hotspotSsid?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += "n=" + urlEncode(it) }
        hotspotPass?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += "w=" + urlEncode(it) }
        return if (parts.isEmpty()) "" else "$SCHEME?" + parts.joinToString("&")
    }

    /** ترميز الحقول اللي ممكن تحتوي على رموز تفصل بين الحقول في الـQR. */
    private fun urlEncode(v: String): String =
        java.net.URLEncoder.encode(v, "UTF-8")

    private fun urlDecode(v: String): String =
        runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)

    private fun isIpv4(host: String): Boolean =
        host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))

    private fun isMac(host: String): Boolean =
        host.matches(Regex("""[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}"""))

    /** حمولة مقروءة من QR: نفس اللي [payload] بيكتبه، بس بالعكس. */
    data class Link(
        val code: String?,
        val lan: List<String>,
        val p2p: String?,
        val instance: String?,
        /** عنوان جهاز الواي فاي مباشر (MAC) اللي بنعمل بيه مجموعة من غير شبكة. */
        val device: String? = null,
        /** شبكة نقطة الاتصال اللي الباعث فتحها: الاسم والرقم. */
        val hotspotSsid: String? = null,
        val hotspotPass: String? = null,
    )

    /**
     * بيفكّ `infinity://r/1?c=..&l=..&p=..&s=..`. أي نص تاني بيرجع `null` —
     * والرجوع للمسارات القديمة (٦ أرقام لوحدها، أو ip:port) مسؤولية [QrScan].
     */
    fun parse(raw: String): Link? {
        val s = raw.trim()
        if (!s.startsWith(SCHEME)) return null
        val query = s.substringAfter('?', "")
        if (query.isEmpty()) return null
        val fields = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=', "")
            val value = pair.substringAfter('=', "")
            if (key.isNotEmpty() && value.isNotEmpty()) fields[key] = value
        }
        val code = fields["c"]?.filter { it.isDigit() }?.takeIf { it.length == 6 }
        val lan = fields["l"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val p2p = fields["p"]?.trim()?.takeIf { it.isNotEmpty() }
        val device = fields["d"]?.trim()?.takeIf { it.isNotEmpty() }
        val hotspotSsid = fields["n"]?.let { urlDecode(it) }?.trim()?.takeIf { it.isNotEmpty() }
        val hotspotPass = fields["w"]?.let { urlDecode(it) }?.trim()?.takeIf { it.isNotEmpty() }
        val instance = fields["s"]?.trim()?.takeIf { it.isNotEmpty() }
        // اسم الخدمة لوحده حمولة صحيحة: ده بالظبط كود الواي فاي مباشر — مفيش عنوان
        // محلي يتكتب (l فاضي) ومفيش IP للطرف التاني (p عنوان MAC)، فالربط بيحصل
        // بالاسم. قبل كده السطر ده كان بيرمي الحمولة دي ويرجّع null، فالكود اللي
        // إحنا بنكتبه بنفسنا كان بيتقفل في الحالة اللي الحقل ده اتعمل عشانها.
        if (code == null && lan.isEmpty() && p2p == null && device == null && instance == null) return null
        return Link(code, lan, p2p, instance, device, hotspotSsid, hotspotPass)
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

    /**
     * ملاحظة المنفذ: النواة فتحت غير اللي طلبناه؟ بترجع `53317 → 53318` أو null.
     *
     * الملاحظة دي كانت في التشخيص بس (notes) ومحدش بيقراها، فالجهاز بيبقى
     * شغال على منفذ تاني من غير ما حد يعرف — والفحص بيضرب المنفذ الافتراضي.
     */
    fun portNote(node: NodeHandle): String? = try {
        val arr = JSONObject(node.diagnosticsJson()).optJSONArray("listening")
        var requested = 0
        var bound = 0
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                if (e.optString("name") == "tcp") {
                    requested = e.optInt("port", 0)
                    bound = e.optInt("boundPort", 0)
                }
            }
        }
        if (requested > 0 && bound > 0 && bound != requested) "$requested → $bound" else null
    } catch (t: Throwable) {
        null
    }

    private fun isCarrierInterface(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") ||
            n.startsWith("clat") || n.startsWith("seth")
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
                        // عنوان شبكة الموبايل مش شبكة محلية: اللي بياخده من الباركود
                        // بيجرّب عنوان مستحيل الوصول له.
                        if (isCarrierInterface(nif.name) || ip.startsWith("169.254.")) continue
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
        // البوابة مش جاهزة ومفيش QR: السبب والإجراء بس.
        // لكن لو الحمولة فيها عنوان محلي (l=) أو كود، الـQR بيتعرض — الوصول
        // المباشر على نفس الشبكة مش محتاج واي فاي مباشر أصلًا.
        if (!gate.ready && qr == null) {
            Text(
                t(gate.noteKey.ifBlank { "off" }), color = g.ink, fontSize = 15.sp,
                modifier = Modifier.fillMaxWidth()
            )
            if (gate.noteKey == "wdWifiOff") {
                Spacer(Modifier.height(6.dp))
                Text(t("noWifiNoPath"), color = g.mute, fontSize = 12.sp)
            }
            if (gate.noteKey.startsWith("wdPermission")) {
                Spacer(Modifier.height(6.dp))
                Text(t("wdPermWhy"), color = g.mute, fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))
            // الزرار بيعمل اللي مكتوب عليه: صلاحية ناقصة = طلب الصلاحية نفسها،
            // مش تحويل لإعدادات النظام. «افتح الإعدادات» فضل للحالات اللي فعلاً
            // محتاجة إعدادات (الواي فاي مقفول، خدمات الموقع).
            Button(onClick = { onFix(gate.noteKey) }, Modifier.fillMaxWidth()) {
                Text(if (gate.noteKey.startsWith("wdPermission")) t("wdAllow") else t("openSettings"))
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
        if (!gate.ready) {
            // الـQR شغال، لكن مسار الواي فاي مباشر لسه مقفول: بنقول السبب
            // وبنسيسيب الإجراء، من غير ما نخفي اللي شغال.
            Spacer(Modifier.height(10.dp))
            Text(
                t(gate.noteKey.ifBlank { "off" }), color = g.mute, fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth()
            )
            if (gate.noteKey.startsWith("wdPermission")) {
                Spacer(Modifier.height(6.dp))
                Text(t("wdPermWhy"), color = g.mute, fontSize = 12.sp)
            }
            Spacer(Modifier.height(8.dp))
            Button(onClick = { onFix(gate.noteKey) }, Modifier.fillMaxWidth()) {
                Text(if (gate.noteKey.startsWith("wdPermission")) t("wdAllow") else t("openSettings"))
            }
        }
    }
}
