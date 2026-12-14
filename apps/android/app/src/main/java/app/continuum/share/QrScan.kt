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

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.CHARACTER_SET to "UTF-8"
            )
        )
    }

    /** بيرجّع نص الكود من الفريم، أو null لو مفيش كود واضح في الفريم ده. */
    fun decode(image: ImageProxy): String? {
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return null
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val data = ByteArray(w * h)
        if (pixelStride == 1 && rowStride == w) {
            buf.get(data, 0, minOf(buf.remaining(), data.size))
        } else {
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
        }
        val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (e: Exception) {
            null
        } finally {
            runCatching { reader.reset() }
        }
    }

    /** أول ٦ أرقام في الكود — كود الاقتران في التطبيق ٦ أرقام. */
    fun pairCodeFrom(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length >= 6) digits.take(6) else null
    }

    /**
     * `host` أو `host:port` ← (host, port).
     *
     * النواة بتاخد العنوان والمنفذ **كوسيطين منفصلين**: الوسيط الأول بيتقرا كـIP
     * لوحده، فـ`192.168.1.5:53317` كله في وسيط واحد بيرجع «invalid IP». عشان كده
     * التقسيم بيحصل هنا مرة واحدة، والماسح والكتابة اليدوية بيمرّوا من نفس المكان.
     */
    fun splitHostPort(raw: String): Pair<String, Int?> {
        val s = raw.trim()
            .removePrefix("http://").removePrefix("https://").removePrefix("infinity://")
        val head = s.substringBefore("/").substringBefore("?").substringBefore(" ")
        val parts = head.split(":").map { it.trim() }.filter { it.isNotEmpty() }
        val host = parts.firstOrNull().orEmpty()
        val port = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..65535 }
        return host to port
    }

    /** عنوان الجهاز للعرض من كود فيه ip أو ip:port أو ip:port:code. */
    fun endpointFrom(raw: String): String? {
        val (host, port) = splitHostPort(raw)
        if (!host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) return null
        return if (port != null) "$host:$port" else host
    }
}
