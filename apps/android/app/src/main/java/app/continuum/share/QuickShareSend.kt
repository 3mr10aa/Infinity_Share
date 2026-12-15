package app.continuum.share

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.bluehouse.bada.protocol.connection.FileSource
import dev.bluehouse.bada.protocol.connection.OutboundConnection
import dev.bluehouse.bada.protocol.connection.OutboundResult
import java.net.InetAddress
import java.nio.channels.Channels

/**
 * إرسال لجهاز Quick Share رسمي. بنستخدم مسار الإرسال اللي جوه المكتبة
 * (ukey2 + sharing FSM)، مش بنكتب بروتوكول جديد.
 *
 * التوقيعات هنا متأكدة من السورس في الشجرة، مش من الـAPK:
 *  - `OutboundConnection(targetAddress: InetAddress, port: Int, endpointId: String,
 *    endpointInfo: ByteArray, ...)` — constructor عام في `:core-protocol`.
 *  - `suspend fun run(files: List<FileSource>, texts: List<TextSource> = emptyList()):
 *    OutboundResult` — بيشتغل مرة واحدة لكل اتصال.
 *  - `FileSource(name, size, mimeType, lastModifiedTimestampMillis, payloadId,
 *    parentFolder, open: () -> ReadableByteChannel)`.
 */
object QuickShareSend {

    suspend fun send(ctx: Context, peer: QuickShareBrowser.Peer, uris: List<Uri>): Result<Unit> =
        runCatching {
            require(uris.isNotEmpty()) { "no files selected" }
            IdleShutdown.transferStarted()
            try {
                val files = uris.mapIndexed { index, uri -> source(ctx, uri, index + 1L) }
                val connection = OutboundConnection(
                    targetAddress = InetAddress.getByName(peer.host),
                    port = peer.port,
                    endpointInfo = QuickShareMdns.endpointInfoBytes(ctx),
                    logger = { line -> android.util.Log.d("QuickShareSend", line) },
                )
                when (val result = connection.run(files)) {
                    is OutboundResult.Completed -> Unit
                    is OutboundResult.Rejected -> error("rejected: ${result.status}")
                    is OutboundResult.Cancelled -> error("cancelled")
                    is OutboundResult.Failed -> error(result.reason)
                }
            } finally {
                IdleShutdown.transferFinished()
            }
        }

    private fun source(ctx: Context, uri: Uri, payloadId: Long): FileSource {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file.bin"
        var size = -1L
        runCatching {
            ctx.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
        if (size < 0) {
            // الحجم مش معروف من الـprovider: ننسخ في الكاش الأول عشان
            // الاستقبال ما يرفضش الحمولة على إنها أصغر من المعلن.
            val staged = stageUri(ctx, uri)
            return FileSource(name, staged.length(), mime, staged.lastModified(), payloadId, "") {
                java.io.FileInputStream(staged).channel
            }
        }
        return FileSource(name, size, mime, 0L, payloadId, "") {
            val input = ctx.contentResolver.openInputStream(uri)
                ?: throw java.io.IOException("cannot open $uri")
            Channels.newChannel(input)
        }
    }
}
