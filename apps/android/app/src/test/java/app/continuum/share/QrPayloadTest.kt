package app.continuum.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

/** الحمولة اللي التطبيق بيكتبها في الـQR، والقارئ اللي بيرجّعها لجهاز. */
class QrPayloadTest {

    private val sample =
        "infinity://r/1?c=482913&l=192.168.1.7:53317,10.0.0.4:53317&p=aa:bb:cc:dd:ee:ff&s=abc123"

    @Test
    fun parsesOwnPayload() {
        val link = Handshake.parse(sample)
        assertNotNull(link)
        assertEquals("482913", link!!.code)
        assertEquals(2, link.lan.size)
        assertEquals("aa:bb:cc:dd:ee:ff", link.p2p)
        assertEquals("abc123", link.instance)
    }

    @Test
    fun pairCodeIsNotShiftedByScheme() {
        // كان بيرجّع «148291»: بياخد أرقام «r/1» والعنوان قبل الكود
        assertEquals("482913", QrScan.pairCodeFrom(sample))
    }

    @Test
    fun endpointComesFromLanList() {
        val ep = QrScan.endpointFrom(sample)
        assertEquals(true, ep == "192.168.1.7:53317" || ep == "10.0.0.4:53317")
    }

    @Test
    fun legacyTextStillWorks() {
        assertEquals("123456", QrScan.pairCodeFrom("123456"))
        assertEquals("192.168.1.9:5000", QrScan.endpointFrom("192.168.1.9:5000"))
        assertNull(QrScan.endpointFrom("hello"))
        assertNull(QrScan.pairCodeFrom("hello"))
    }

    @Test
    fun payloadWithCodeOnlyHasNoEndpoint() {
        val onlyCode = "infinity://r/1?c=111222"
        assertEquals("111222", QrScan.pairCodeFrom(onlyCode))
        assertNull(QrScan.endpointFrom(onlyCode))
    }

    @Test
    fun macAddressIsNotTreatedAsIp() {
        val p2pOnly = "infinity://r/1?p=aa:bb:cc:dd:ee:ff"
        assertNull(QrScan.endpointFrom(p2pOnly))
    }
    @Test
    fun instanceOnlyIsAValidLink() {
        // كود الواي فاي مباشر: مفيش عنوان محلي ومفيش IP، بس اسم الخدمة.
        val onlyService = "infinity://r/1?s=abc123"
        val link = Handshake.parse(onlyService)
        assertNotNull(link)
        assertEquals("abc123", link!!.instance)
        assertNull(link.code)
        assertEquals(0, link.lan.size)
        assertNull(link.p2p)
        assertEquals("abc123", QrScan.p2pServiceFrom(onlyService))
        assertEquals(0, QrScan.candidatesFrom(onlyService).size)
    }

    @Test
    fun roundTripEveryFieldCombination() {
        // كل تركيبة من الحقول بتتكتب وتتقري زي ما هي.
        data class Case(val code: String?, val lan: List<String>, val p2p: String?, val service: String)
        val cases = listOf(
            Case("482913", emptyList(), null, ""),
            Case(null, listOf("192.168.1.7:53317"), null, ""),
            Case(null, emptyList(), "192.168.49.1", ""),
            Case(null, emptyList(), null, "abc123"),
            Case("482913", listOf("192.168.1.7:53317"), null, ""),
            Case("482913", emptyList(), null, "abc123"),
            Case(null, listOf("192.168.1.7:53317"), null, "abc123"),
            Case("482913", listOf("192.168.1.7:53317", "10.0.0.4:53317"), "192.168.49.1", "abc123"),
        )
        for (c in cases) {
            val text = Handshake.payload(c.code, c.lan, c.p2p, c.service)
            assertNotNull("payload empty for " + c, text.takeIf { it.isNotEmpty() })
            val back = Handshake.parse(text)
            assertNotNull("parse rejected " + text, back)
            assertEquals("code in " + text, c.code, back!!.code)
            assertEquals("lan in " + text, c.lan, back.lan)
            // MAC بيتشال من الحمولة (القارئ بيرفضه)، فالمتوقع هو نفسه لو كان IP
            assertEquals("p2p in " + text, c.p2p, back.p2p)
            assertEquals("service in " + text, c.service.takeIf { it.isNotEmpty() }, back.instance)
        }
    }

    @Test
    fun macAddressTravelsInItsOwnField() {
        // عنوان الواي فاي مباشر (MAC) مكانه `d` مش `p`: ده اللي بيدّي الماسح
        // جهازًا يعمل معاه مجموعة من غير أي شبكة مشتركة.
        val text = Handshake.payload(null, emptyList(), "aa:bb:cc:dd:ee:ff", "abc123")
        assertEquals("infinity://r/1?d=aa:bb:cc:dd:ee:ff&s=abc123", text)
        assertNull("MAC must not land in p", Handshake.parse(text)!!.p2p)
        assertEquals("aa:bb:cc:dd:ee:ff", QrScan.p2pDeviceFrom(text))
        assertEquals("abc123", QrScan.p2pServiceFrom(text))
        // ومش بيتحسب عنوان IP للاتصال
        assertEquals(emptyList<String>(), QrScan.candidatesFrom(text))
    }

    @Test
    fun ipAddressStillTravelsInP() {
        val text = Handshake.payload(null, listOf("192.168.1.7:53317"), "192.168.49.1", "abc")
        assertEquals("192.168.49.1", Handshake.parse(text)!!.p2p)
        assertNull("an IPv4 must not be read as a device address", QrScan.p2pDeviceFrom(text))
    }

    @Test
    fun emptyPayloadStaysEmpty() {
        assertEquals("", Handshake.payload(null, emptyList(), null, ""))
        // عنوان جهاز لوحده حمولة صحيحة: ده كود الواي فاي مباشر بلا شبكة.
        assertEquals("infinity://r/1?d=aa:bb:cc:dd:ee:ff", Handshake.payload(null, emptyList(), "aa:bb:cc:dd:ee:ff", ""))
    }
}
