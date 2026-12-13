package app.continuum.share

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import uniffi.continuum_share_ffi.NodeHandle
import java.io.File

object Prefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("infinity", Context.MODE_PRIVATE)
    fun theme(ctx: Context) = p(ctx).getString("theme", "system") ?: "system"
    fun setTheme(ctx: Context, v: String) = p(ctx).edit().putString("theme", v).apply()
    fun lang(ctx: Context) = p(ctx).getString("lang", "ar") ?: "ar"
    fun setLang(ctx: Context, v: String) = p(ctx).edit().putString("lang", v).apply()
    fun alias(ctx: Context) = p(ctx).getString("alias", null)
    fun setAlias(ctx: Context, v: String) = p(ctx).edit().putString("alias", v).apply()
    fun inbox(ctx: Context) = p(ctx).getString("inbox", null)
    fun setInbox(ctx: Context, v: String?) = p(ctx).edit().putString("inbox", v).apply()
    fun acceptLocalSend(ctx: Context) = p(ctx).getBoolean("acceptLocalSend", true)
    fun setAcceptLocalSend(ctx: Context, v: Boolean) =
        p(ctx).edit().putBoolean("acceptLocalSend", v).apply()
}

object NodeHolder {
    @Volatile var handle: NodeHandle? = null
        private set

    fun defaultInbox(ctx: Context): File {
        val ext = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        return File(ext ?: ctx.filesDir, "inbox").apply { mkdirs() }
    }

    @Synchronized
    fun init(ctx: Context): NodeHandle {
        handle?.let { return it }
        val dataDir = File(ctx.filesDir, "continuum-share").apply { mkdirs() }
        val alias = Prefs.alias(ctx) ?: "Infinity"
        val inbox = Prefs.inbox(ctx) ?: defaultInbox(ctx).absolutePath
        File(inbox).mkdirs()
        val h = NodeHandle(dataDir.absolutePath, alias, inbox, Prefs.acceptLocalSend(ctx))
        handle = h
        return h
    }
}

data class Device(
    val deviceId: String, val alias: String, val presence: String,
    val paired: Boolean, val endpoints: List<String>, val lastSeen: Long?,
    val via: String?, val localsend: Boolean
) {
    val endpoint: String? get() = endpoints.firstOrNull()
    val sendTarget: String? get() = when {
        paired -> deviceId
        localsend -> endpoint?.let { "ls:$it" }
        else -> null
    }
}

fun parseDevices(json: String): List<Device> {
    val arr = JSONArray(json)
    return List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        val eps = o.optJSONArray("endpoints") ?: JSONArray()
        Device(
            deviceId = o.optString("deviceId"),
            alias = o.optString("alias"),
            presence = o.optString("presence"),
            paired = o.optBoolean("paired"),
            endpoints = List(eps.length()) { eps.optString(it) },
            lastSeen = if (o.isNull("lastSeenUnix")) null else o.optLong("lastSeenUnix"),
            via = o.optString("lastDiscoveryVia").ifEmpty { null },
            localsend = o.optBoolean("localsendCompatible")
        )
    }
}

fun displayName(ctx: Context, uri: Uri): String {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst()) c.getString(0)?.let { return it } }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "file.bin"
}

fun mimeOf(ctx: Context, uri: Uri): String =
    ctx.contentResolver.getType(uri) ?: "application/octet-stream"

/** Copy a picked/shared Uri into cache staging so the Rust core gets a real path. */
fun stageUri(ctx: Context, uri: Uri): File {
    val dir = File(ctx.cacheDir, "staged").apply { mkdirs() }
    val name = displayName(ctx, uri).replace(Regex("[\\\\/:*?\"<>|]"), "_")
    val out = File(dir, "${System.currentTimeMillis()}_$name")
    ctx.contentResolver.openInputStream(uri)?.use { input ->
        out.outputStream().use { input.copyTo(it) }
    } ?: throw IllegalStateException("cannot open $uri")
    return out
}

/** Recursively copy a SAF tree into cache staging, preserving structure. */
fun stageTree(ctx: Context, treeUri: Uri): File {
    val rootId = DocumentsContract.getTreeDocumentId(treeUri)
    val rootName = queryDocName(ctx, treeUri, rootId) ?: "folder"
    val dest = File(File(ctx.cacheDir, "staged").apply { mkdirs() },
        "${System.currentTimeMillis()}_$rootName").apply { mkdirs() }
    copyTree(ctx, treeUri, rootId, dest)
    return dest
}

private fun queryDocName(ctx: Context, treeUri: Uri, docId: String): String? {
    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
    ctx.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst()) return c.getString(0) }
    return null
}

private fun copyTree(ctx: Context, treeUri: Uri, parentId: String, destDir: File) {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
    val cols = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    )
    ctx.contentResolver.query(childrenUri, cols, null, null, null)?.use { c ->
        while (c.moveToNext()) {
            val id = c.getString(0); val name = c.getString(1) ?: continue
            val mime = c.getString(2)
            val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                val sub = File(destDir, safe).apply { mkdirs() }
                copyTree(ctx, treeUri, id, sub)
            } else {
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                ctx.contentResolver.openInputStream(docUri)?.use { input ->
                    File(destDir, safe).outputStream().use { input.copyTo(it) }
                }
            }
        }
    }
}

/** Convert a SAF tree Uri to a real path when it is on primary storage. */
fun treeUriToPath(uri: Uri): String? {
    val id = try { DocumentsContract.getTreeDocumentId(uri) } catch (e: Exception) { return null }
    val parts = id.split(":", limit = 2)
    if (parts.size < 2) return null
    return if (parts[0].equals("primary", true)) {
        File(Environment.getExternalStorageDirectory(), parts[1]).absolutePath
    } else {
        File("/storage/${parts[0]}", parts[1]).absolutePath
    }
}

fun writableDir(path: String): Boolean = try {
    val dir = File(path).apply { mkdirs() }
    val probe = File(dir, ".infinity-probe")
    probe.writeText("ok"); probe.delete(); true
} catch (e: Exception) { false }

fun thumb(ctx: Context, uri: Uri, maxPx: Int = 320): Bitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
} catch (e: Exception) { null }

fun thumbFile(file: File, maxPx: Int = 320): Bitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
    BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
} catch (e: Exception) { null }

fun isImageName(name: String) = name.lowercase().let {
    it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") ||
        it.endsWith(".webp") || it.endsWith(".gif") || it.endsWith(".bmp")
}

/* الأرقام بلغة الواجهة: عربي = أرقام هندية (٠١٢٣٤٥٦٧٨٩)، إنجليزي = لاتينية.
   التنسيق بـNumberFormat على الـLocale نفسها، مش بخط ثابت. */
/* أرقام هندية جوه النص العربي؛ المعرّفات اللي بتتنسخ (IP/مسار/إصدار) تفضل لاتيني */
fun arDigits(s: String): String {
    val m = "٠١٢٣٤٥٦٧٨٩"
    return s.map { if (it in '0'..'9') m[it - '0'] else it }.joinToString("")
}

fun locNum(s: String, lang: String) = if (lang == "ar") arDigits(s) else s

fun loc(lang: String) = if (lang == "ar") Locale("ar", "EG") else Locale.US

fun fmtNum(v: Double, lang: String, decimals: Int = 1): String =
    java.text.NumberFormat.getNumberInstance(loc(lang)).apply {
        maximumFractionDigits = decimals; minimumFractionDigits = decimals
    }.format(v)

fun fmtSize(n: Long, lang: String = "en"): String {
    val u = arrayOf("B", "KB", "MB", "GB", "TB"); var v = n.toDouble(); var i = 0
    while (v >= 1024 && i < 4) { v /= 1024; i++ }
    return if (i == 0) fmtNum(n.toDouble(), lang, 0) + " B" else fmtNum(v, lang, 1) + " " + u[i]
}

fun fmtStamp(ts: Long, lang: String, pattern: String): String =
    SimpleDateFormat(pattern, loc(lang)).format(Date(ts))

fun fileUri(ctx: Context, file: File): Uri =
    FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)

fun openFile(ctx: Context, file: File) {
    val mime = when {
        isImageName(file.name) -> "image/*"
        file.name.endsWith(".pdf", true) -> "application/pdf"
        file.name.endsWith(".txt", true) -> "text/plain"
        file.name.endsWith(".mp4", true) -> "video/mp4"
        else -> "*/*"
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(fileUri(ctx, file), mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    ctx.startActivity(Intent.createChooser(intent, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

fun shareFile(ctx: Context, file: File) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "*/*"
        putExtra(Intent.EXTRA_STREAM, fileUri(ctx, file))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(intent, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

fun clipboardText(ctx: Context): String? {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(ctx)?.toString()?.takeIf { it.isNotBlank() }
}

fun clipboardImageUri(ctx: Context): Uri? {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    val uri = clip.getItemAt(0).uri ?: return null
    return if ((ctx.contentResolver.getType(uri) ?: "").startsWith("image/")) uri else null
}

fun setClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("∞", text))
}

/** Render the core's QR SVG (white bg rect + 1x1 dark rects) to a bitmap. */
fun qrBitmap(svg: String, px: Int = 640): Bitmap? {
    if (svg.isEmpty()) return null
    val sizeMatch = Regex("viewBox=\"0 0 (\\d+) (\\d+)\"").find(svg) ?: return null
    val size = sizeMatch.groupValues[1].toInt()
    val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bmp)
    canvas.drawColor(android.graphics.Color.WHITE)
    val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(16, 20, 24) }
    val cell = px.toFloat() / size
    Regex("<rect x=\"(\\d+)\" y=\"(\\d+)\"").findAll(svg).forEach { m ->
        val x = m.groupValues[1].toInt(); val y = m.groupValues[2].toInt()
        canvas.drawRect(x * cell, y * cell, (x + 1) * cell + 1f, (y + 1) * cell + 1f, paint)
    }
    return bmp
}

fun prettyJson(json: String): String = try {
    if (json.trimStart().startsWith("[")) JSONArray(json).toString(2)
    else JSONObject(json).toString(2)
} catch (e: Exception) { json }
