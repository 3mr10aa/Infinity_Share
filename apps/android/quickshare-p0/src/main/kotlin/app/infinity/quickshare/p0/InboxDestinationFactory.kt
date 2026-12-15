/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadHeader
import dev.bluehouse.bada.protocol.payload.FileDestinationFactory
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.ConcurrentHashMap

/** أقصى عدد محاولات لحجز اسم فاضي قبل ما نستسلم ونرجّع فشل. */
private const val MAX_NAME_ATTEMPTS = 1000

/**
 * تنفيذ [FileDestinationFactory] بيستقبل ملفات Quick Share جوه inbox بتاع Infinity.
 *
 * كل ملف بيتكتب في `<inbox>/.quickshare-<payloadId>-<name>.part`، ولما آخر
 * chunk يوصل بنعمل rename لاسم نهائي في نفس المجلد، فملف ناقص ما يظهرش أبدًا
 * في لستة Infinity. لو الاتصال اتقطع بنمسح الـ`.part`.
 */
public class InboxDestinationFactory(
    private val inboxDir: File,
    /** بيتنادى باسم الملف النهائي بعد نجاح النقل — التطبيق بيسجّل بيه مصدر الملف. */
    private val onCommit: (String) -> Unit = {},
) : FileDestinationFactory {
    // بنحتفظ بالاسم المطلوب بس. الاسم النهائي بيتحجز وقت الاكتمال، مش وقت
    // الفتح: أي اسم بنختاره بدري ممكن يتاخد قبل ما النقل يخلص.
    private data class Pending(val part: File, val name: String)

    private val pending = ConcurrentHashMap<Long, Pending>()

    override fun open(header: PayloadHeader): SeekableByteChannel {
        inboxDir.mkdirs()
        val safeName = sanitize(header.fileName.ifEmpty { "quickshare-file" })
        val part = File(inboxDir, ".quickshare-${header.id}-$safeName.part")
        pending[header.id] = Pending(part, safeName)
        val randomAccess = RandomAccessFile(part, "rw")
        randomAccess.setLength(0)
        return randomAccess.channel
    }

    override fun commit(payloadId: Long): Boolean {
        val entry = pending.remove(payloadId) ?: return false
        // بنحجز الاسم الأول (ذرّيًا)، وبعدها بنعمل rename على البلاسهولدر بتاعنا.
        // من غير الحجز ده، `renameTo` بيستبدل أي ملف بنفس الاسم اتعمل في الفترة
        // بين اختيار الاسم والـrename — يعني نفس الحذف اللي بنمنعه، بس مستتر.
        val reserved = runCatching { reserveTarget(entry.name) }.getOrNull()
        if (reserved == null) {
            // بنسيب الـ.part زي ما هو بدل ما نمسحه: الفشل هنا مش خطأ في الملف
            // نفسه، ومحتاجينه عشان يتشخّص. اسمه مخفي ومفيش sync بيلتقطه.
            return false
        }
        val renamed = runCatching { entry.part.renameTo(reserved) }.getOrDefault(false)
        if (renamed) runCatching { onCommit(reserved.name) }
        if (!renamed) {
            // البلاسهولدر ده بتاعنا إحنا — مسحه مش مسح لملف مستخدم. الـ.part
            // بيفضل في مكانه (بايتات النقل كاملة) لحد ما يتشخّص.
            runCatching { reserved.delete() }
        }
        return renamed
    }

    override fun abort(payloadId: Long): Boolean {
        val entry = pending.remove(payloadId) ?: return false
        return runCatching { entry.part.delete() }.getOrDefault(false)
    }

    override fun abortAll(): Int {
        val entries = pending.values.toList()
        pending.clear()
        return entries.count { entry -> runCatching { entry.part.delete() }.getOrDefault(false) }
    }

    /**
     * بيحجز اسم فاضي بالذرّية ويرجّع الملف المحجوز، أو null لو مقدرش.
     *
     * `createNewFile()` هي `O_CREAT|O_EXCL`: بترجّع false لو الاسم موجود، فمفيش
     * لحظة بين «شوفت الاسم فاضي» و«خدته». الملف اللي بترجّعه بيتكتب باسم الوجهة
     * النهائي (صفر بايت) لحد ما الـrename ياخده، ومصيره يتمسح أو يتحوّل لملف
     * كامل في نفس اللحظة.
     */
    private fun reserveTarget(name: String): File? {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var index = 0
        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(inboxDir, if (index == 0) name else "$base ($index)$extension")
            if (runCatching { candidate.createNewFile() }.getOrDefault(false)) return candidate
            index += 1
        }
        return null
    }

    private fun sanitize(name: String): String {
        val cleaned =
            name.map { character ->
                when {
                    character.isLetterOrDigit() -> character
                    character == '.' || character == '-' || character == '_' -> character
                    else -> '_'
                }
            }.joinToString("")
        return cleaned.trimStart('.').ifEmpty { "quickshare-file" }
    }
}
