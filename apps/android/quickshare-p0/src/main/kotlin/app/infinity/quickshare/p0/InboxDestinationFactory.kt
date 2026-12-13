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

/**
 * تنفيذ [FileDestinationFactory] بيستقبل ملفات Quick Share جوه inbox بتاع Infinity.
 *
 * كل ملف بيتكتب في `<inbox>/.quickshare-<payloadId>-<name>.part`، ولما آخر
 * chunk يوصل بنعمل rename لاسم نهائي في نفس المجلد، فملف ناقص ما يظهرش أبدًا
 * في لستة Infinity. لو الاتصال اتقطع بنمسح الـ`.part`.
 */
public class InboxDestinationFactory(
    private val inboxDir: File,
) : FileDestinationFactory {
    private data class Pending(val part: File, val target: File)

    private val pending = ConcurrentHashMap<Long, Pending>()

    override fun open(header: PayloadHeader): SeekableByteChannel {
        inboxDir.mkdirs()
        val safeName = sanitize(header.fileName.ifEmpty { "quickshare-file" })
        val part = File(inboxDir, ".quickshare-${header.id}-$safeName.part")
        val target = uniqueTarget(safeName)
        pending[header.id] = Pending(part, target)
        val randomAccess = RandomAccessFile(part, "rw")
        randomAccess.setLength(0)
        return randomAccess.channel
    }

    override fun commit(payloadId: Long): Boolean {
        val entry = pending.remove(payloadId) ?: return false
        return runCatching {
            if (entry.target.exists()) entry.target.delete()
            entry.part.renameTo(entry.target)
        }.getOrDefault(false)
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

    private fun uniqueTarget(name: String): File {
        var candidate = File(inboxDir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(inboxDir, "$base ($index)$extension")
            index += 1
        }
        return candidate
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
