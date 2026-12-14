package app.continuum.share

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.Locale

/**
 * مكان الحفظ النهائي: `Downloads/Infinity` — مكان المستخدم بيوصله من تطبيق
 * الملفات ومن الجاليري.
 *
 * أندرويد ١٠+ بيمنع الكتابة المباشرة على Downloads بالـFile، فبنحفظ عن طريق
 * MediaStore (نفس اللي بيخلي الملف يبان في الملفات والجاليري). قبل ١٠ بنكتب
 * بالـFile العادي وبعدها بنعمل scan عشان يبان.
 *
 * النسخ **بس**: الملف الأصلي في مجلد التطبيق بيفضل مكانه — مفيش أي حذف.
 * عشان مايتنسخش مرتين، بنسجّل بصمة كل ملف اتنقل في التفضيلات.
 */
object InboxSaver {
    private const val DIR = "Infinity"
    private const val REL = "Download/$DIR"

    /** عنصر واحد في «الملفات المستلمة». */
    data class Saved(
        val name: String,
        val size: Long,
        val at: Long,
        val uri: Uri? = null,
        val file: File? = null,
    )

    private fun publicDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DIR)

    /** كل اللي في Downloads/Infinity، الأحدث الأول. */
    fun received(ctx: Context): List<Saved> {
        if (Build.VERSION.SDK_INT >= 29) {
            val out = ArrayList<Saved>()
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
            )
            runCatching {
                ctx.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf("$REL%"),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC",
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        out.add(
                            Saved(
                                name = c.getString(1) ?: "",
                                size = c.getLong(2),
                                at = c.getLong(3) * 1000,
                                uri = Uri.withAppendedPath(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString()
                                ),
                            )
                        )
                    }
                }
            }
            return out
        }
        return publicDir().listFiles()?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?.map { Saved(it.name, it.length(), it.lastModified(), file = it) }
            ?: emptyList()
    }

    /**
     * ينقل ملف من مجلد التطبيق لمكان مقروء ويرجّع الـURI.
     * بيرجع null لو الحفظ فشل (وقتها الملف بيفضل مكانه).
     */
    fun import(ctx: Context, file: File): Uri? {
        if (!file.isFile) return null
        return if (Build.VERSION.SDK_INT >= 29) importViaMediaStore(ctx, file) else importViaFile(ctx, file)
    }

    private fun importViaMediaStore(ctx: Context, file: File): Uri? = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, uniqueName(ctx, file.name))
            put(MediaStore.Downloads.MIME_TYPE, mimeOfName(file.name))
            put(MediaStore.Downloads.RELATIVE_PATH, REL)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        } ?: return null
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        uri
    }.getOrNull()

    private fun importViaFile(ctx: Context, file: File): Uri? = runCatching {
        val dir = publicDir().apply { mkdirs() }
        val target = File(dir, uniqueName(ctx, file.name))
        file.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
        MediaScannerConnection.scanFile(ctx, arrayOf(target.absolutePath), null, null)
        Uri.fromFile(target)
    }.getOrNull()

    /**
     * بيمر على مجلد الاستلام وينسخ كل ملف لسه مااتنسخش. **مفيش حذف**:
     * الأصل بيفضل في مجلد التطبيق، والبصمة بتتحفظ عشان مايتكررش النسخ.
     */
    fun sync(ctx: Context, inbox: File): Int {
        // ملفات الـ.part بتاعة Quick Share بتبدأ بنقطة (`.quickshare-…part`) وهي
        // نص نقل لسه ما خلصش. نسخها لـDownloads/Infinity كان بيعمل ملفات ناقصة
        // باسم مخفي، وكانت بتتحسب «اتستقبلت». الملفات المخفية مش شغلنا.
        val pending = inbox.listFiles()?.filter { it.isFile && !it.name.startsWith(".") } ?: return 0
        val done = importedKeys(ctx).toMutableList()
        var copied = 0
        pending.forEach { file ->
            val key = keyOf(file)
            if (done.contains(key)) return@forEach
            if (import(ctx, file) != null) {
                done.add(key)
                copied++
            }
        }
        if (copied > 0) saveKeys(ctx, done)
        return copied
    }

    private fun keyOf(file: File) = "${file.name}|${file.length()}|${file.lastModified()}"

    private fun importedKeys(ctx: Context): List<String> =
        ctx.getSharedPreferences("infinity", Context.MODE_PRIVATE)
            .getString("inboxImported", "")?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()

    private fun saveKeys(ctx: Context, keys: List<String>) {
        // آخر ٥٠٠ بصمة بس — القايمة ماتكبرش بلا حدود
        val trimmed = keys.takeLast(500)
        ctx.getSharedPreferences("infinity", Context.MODE_PRIVATE)
            .edit().putString("inboxImported", trimmed.joinToString("\n")).apply()
    }

    /** اسم مش مستخدم في المجلد: `name (1).ext` بدل ما نستبدل. */
    private fun uniqueName(ctx: Context, name: String): String {
        val existing = existingNames(ctx)
        if (name !in existing) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while ("$base ($i)$ext" in existing) i++
        return "$base ($i)$ext"
    }

    private fun existingNames(ctx: Context): Set<String> = runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            val set = HashSet<String>()
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("$REL%"),
                null,
            )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { set.add(it) } }
            set
        } else {
            publicDir().list()?.toHashSet() ?: HashSet()
        }
    }.getOrDefault(HashSet())

    fun mimeOfName(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        "mp4" -> "video/mp4"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    fun isImage(name: String) = mimeOfName(name).startsWith("image/")

    /** صورة مصغّرة من الـURI (بدون تحميل الصورة كاملة). */
    fun thumb(ctx: Context, uri: Uri, px: Int): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            ctx.contentResolver.loadThumbnail(uri, android.util.Size(px, px), null)
        } else {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                BitmapFactory.decodeStream(input, null, opts)
            }
        }
    }.getOrNull()

    // ------------------------------------------------------------ الأزرار

    fun open(ctx: Context, item: Saved) {
        val intent = if (item.uri != null) {
            Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, mimeOfName(item.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            val f = item.file ?: return
            Intent(Intent.ACTION_VIEW).setDataAndType(fileUri(ctx, f), mimeOfName(item.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { ctx.startActivity(intent) }
    }

    fun share(ctx: Context, item: Saved) {
        val intent = if (item.uri != null) {
            Intent(Intent.ACTION_SEND).setType(mimeOfName(item.name))
                .putExtra(Intent.EXTRA_STREAM, item.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            val f = item.file ?: return
            Intent(Intent.ACTION_SEND).setType(mimeOfName(item.name))
                .putExtra(Intent.EXTRA_STREAM, fileUri(ctx, f))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { ctx.startActivity(Intent.createChooser(intent, item.name)) }
    }

    /**
     * «عرض في المجلد»: بنفتح مجلد Downloads/Infinity في تطبيق الملفات.
     * لو مفيش تطبيق بيفتح الـURI، بنفتح مستند المجلد عن طريق ACTION_OPEN_DOCUMENT.
     */
    fun showInFolder(ctx: Context) {
        val opened = runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                if (Build.VERSION.SDK_INT >= 29) {
                    setDataAndType(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "vnd.android.document/root",
                    )
                } else {
                    val dir = publicDir()
                    setDataAndType(Uri.fromFile(dir), "resource/folder")
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        if (opened) return
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }

    /** حجم بوحدات مترجمة: «٦٣.٠ ك.ب» في العربي. */
    fun fmtBytes(n: Long, lang: String): String {
        val units = if (lang == "ar") arrayOf("ب", "ك.ب", "م.ب", "ج.ب", "ت.ب")
        else arrayOf("B", "KB", "MB", "GB", "TB")
        var v = n.toDouble()
        var i = 0
        while (v >= 1024 && i < 4) { v /= 1024; i++ }
        val digits = if (i == 0) fmtNum(n.toDouble(), lang, 0) else fmtNum(v, lang, 1)
        return "$digits ${units[i]}"
    }
}
