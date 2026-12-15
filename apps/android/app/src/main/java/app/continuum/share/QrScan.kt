package app.continuum.share

import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer

/* فك الـQR من فريمات الكاميرا: ZXing core بياخد مستوى السطوع (Y) من فريم
   YUV_420_888 ويفكّه. مفيش Activity ولا واجهة جاهزة — الكاميرا والواجهة بتاعتنا.
   الـreader مش thread-safe، فبيتنده من ثريد واحد بس (الـImageAnalysis executor). */
object QrScan {

    private val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    private fun reader(): MultiFormatReader = MultiFormatReader().apply { setHints(hints) }

    /** بيرجّع نص الكود من الفريم، أو null لو مفيش كود واضح في الفريم ده. */
    fun decode(image: ImageProxy): String? {
        val frame = luma(image) ?: return null
        // ١) الفريم زي ما هو
        decodeOnce(frame.data, frame.width, frame.height)?.let { return it }
        // ٢) الفريم بيوصل باتجاه المستشعر، وفي البورتريه الـQR بيبقى مدوّر ٩٠°.
        //    ZXing مش بيلفّ لوحده، فبنجرّب الدوران اللي الكاميرا بتقوله، وبعده
        //    ٩٠/٢٧٠ كاحتياط لو الإبلاغ عن الدوران مش مطابق.
        val reported = runCatching { image.imageInfo.rotationDegrees }.getOrDefault(0)
        val attempts = LinkedHashSet<Int>()
        if (reported != 0) attempts += reported
        attempts += 90
        attempts += 270
        for (degrees in attempts) {
            val rotated = rotate(frame.data, frame.width, frame.height, degrees) ?: continue
            decodeOnce(rotated.data, rotated.width, rotated.height)?.let { return it }
        }
        return null
    }

    private class Frame(val data: ByteArray, val width: Int, val height: Int)

    /** مستوى السطوع (Y) من الفريم، بأبعاده الحقيقية من غير حشو الأسطر. */
    private fun luma(image: ImageProxy): Frame? {
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return null
        val plane = image.planes.firstOrNull() ?: return null
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride <= 0 || rowStride <= 0) return null
        val data = ByteArray(w * h)
        if (pixelStride == 1 && rowStride == w) {
            buf.get(data, 0, minOf(buf.remaining(), data.size))
            return Frame(data, w, h)
        }
        // الفريم ممكن يكون فيه حشو في آخر كل سطر (rowStride > width)
        val row = ByteArray(rowStride)
        var out = 0
        for (y in 0 until h) {
            val n = minOf(rowStride, buf.remaining())
            if (n <= 0) break
            buf.get(row, 0, n)
            var i = 0
            var x = 0
            while (x < w && i < n) {
                data[out + x] = row[i]
                i += pixelStride
                x++
            }
            out += w
        }
        return Frame(data, w, h)
    }

    /** لفّ مستوى السطوع ٩٠/١٨٠/٢٧٠ درجة. */
    private fun rotate(data: ByteArray, w: Int, h: Int, degrees: Int): Frame? {
        val d = ((degrees % 360) + 360) % 360
        if (d == 0) return Frame(data, w, h)
        if (d != 90 && d != 180 && d != 270) return null
        val outW = if (d == 180) w else h
        val outH = if (d == 180) h else w
        val out = ByteArray(outW * outH)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = data[y * w + x]
                when (d) {
                    90 -> out[x * outW + (h - 1 - y)] = v
                    180 -> out[(h - 1 - y) * w + (w - 1 - x)] = v
                    else -> out[(w - 1 - x) * outW + y] = v
                }
            }
        }
        return Frame(out, outW, outH)
    }

    private fun decodeOnce(data: ByteArray, w: Int, h: Int): String? {
        val reader = reader()
        return try {
            val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (e: Throwable) {
            null
        } finally {
            runCatching { reader.reset() }
        }
    }

    /** الحمولة الكاملة من كود التطبيق نفسه (كود + عناوين + اسم الخدمة). */
    fun linkFrom(raw: String): Handshake.Link? = Handshake.parse(raw)

    /** كود الاقتران (٦ أرقام) من الكود. */
    fun pairCodeFrom(raw: String): String? {
        Handshake.parse(raw)?.let { return it.code }
        // حمولتنا ومفهاش كود صالح: مفيش داعي نطلّع أرقام من العنوان ومن الإصدار
        if (raw.trim().startsWith(Handshake.SCHEME)) return null
        val digits = raw.filter { it.isDigit() }
        return if (digits.length >= 6) digits.take(6) else null
    }

    /**
     * عنوان الجهاز التاني من الكود: عنوان محلي من نفس الشبكة لو موجود، وإلا أول
     * عنوان، وإلا عنوان واي فاي مباشر لو كان IP. وللنص العادي: `host` أو `host:port`.
     *
     * النواة بتاخد العنوان والمنفذ **كوسيطين منفصلين**: الوسيط الأول بيتقرا كـIP
     * لوحده، فـ`192.168.1.5:53317` كله في وسيط واحد بيرجع «invalid IP». عشان كده
     * التقسيم بيحصل هنا مرة واحدة، والماسح والكتابة اليدوية بيمرّوا من نفس المكان.
     */
    fun endpointFrom(raw: String): String? = candidatesFrom(raw).firstOrNull()

    /**
     * كل العناوين اللي الكود بيحملها، بالترتيب اللي بيتجرّب بيه: عناوين نفس شبكتنا
     * الأول، وبعدين الباقي، وبعدين عنوان الواي فاي مباشر لو كان IP.
     *
     * العنوان الواحد مش كفاية: الباركود بيتكتب والجهاز على شبكة، والمسح بيحصل بعد
     * ما الشبكة تتغيّر (هوت سبوت، واي فاي مباشر، راوتر تاني)، فبنجرّبهم كلهم بدل
     * ما نفشل على أول واحد.
     */
    fun candidatesFrom(raw: String): List<String> {
        Handshake.parse(raw)?.let { link ->
            val lan = link.lan.map { it.trim() }.filter { it.isNotEmpty() && isIpv4(it.substringBefore(':', it)) }
            val mine = localV4().map { it.substringBeforeLast('.', "") }.filter { it.isNotEmpty() }
            val sameNet = lan.filter { entry ->
                mine.contains(entry.substringBefore(':', entry).substringBeforeLast('.', ""))
            }
            val rest = lan.filter { it !in sameNet }
            val p2p = link.p2p?.takeIf { isIpv4(it.substringBefore(':')) }
            return (sameNet + rest + listOfNotNull(p2p)).distinct()
        }
        val (host, port) = splitHostPort(raw)
        if (!isIpv4(host)) return emptyList()
        return listOf(if (port != null) "$host:$port" else host)
    }

    /**
     * اسم خدمة الواي فاي مباشر من الكود. ده الحقل اللي بيفضل صح لو العنوان اتغيّر،
     * لأن الاسم مشتق من الجهاز نفسه مش من الشبكة.
     */
    fun p2pServiceFrom(raw: String): String? = Handshake.parse(raw)?.instance

    /**
     * عنوان جهاز الواي فاي مباشر (MAC) من الكود — المدخل الوحيد اللي بيخلّي
     * الماسح يعمل مجموعة مع الجهاز التاني من غير شبكة مشتركة.
     */
    fun p2pDeviceFrom(raw: String): String? =
        Handshake.parse(raw)?.device?.trim()?.takeIf { it.isNotEmpty() }

    /** شبكة نقطة الاتصال من الكود: (الاسم، الرقم). */
    fun hotspotFrom(raw: String): Pair<String, String>? =
        Handshake.parse(raw)?.hotspotSsid?.let { it to (Handshake.parse(raw)?.hotspotPass ?: "") }


    fun splitHostPort(raw: String): Pair<String, Int?> {
        val s = raw.trim()
            .removePrefix("http://").removePrefix("https://").removePrefix("infinity://")
        val head = s.substringBefore("/").substringBefore("?").substringBefore(" ")
        val parts = head.split(":").map { it.trim() }.filter { it.isNotEmpty() }
        val host = parts.firstOrNull().orEmpty()
        val port = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..65535 }
        return host to port
    }

    /** أول عنوان من نفس شبكتنا — العنوان اللي فعلاً بيوصل للجهاز التاني. */
    private fun bestLan(lan: List<String>): String? {
        if (lan.isEmpty()) return null
        val mine = localV4().map { it.substringBeforeLast('.', "") }.filter { it.isNotEmpty() }
        val same = lan.firstOrNull { entry ->
            val host = entry.substringBeforeLast(':', entry)
            mine.contains(host.substringBeforeLast('.', ""))
        }
        return same ?: lan.firstOrNull()
    }

    private fun localV4(): List<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun isIpv4(host: String): Boolean =
        host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
}
