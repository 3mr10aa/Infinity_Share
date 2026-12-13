package app.continuum.share

import android.content.Context
import android.content.Intent
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/* المحدث الداخلي: بيقرأ إصدارات ريبو المشروع (قراءة فقط — مفيش أي كتابة على الريبو)،
   بينزّل الـAPK، ويراجع بصمة شهادة التوقيع قبل ما يفتح التثبيت. */
object Updater {
    const val DEF_REPO = "https://github.com/3mr10aa/Infinity_Share"

    /* بصمة SHA-256 لشهادة توقيع التطبيق. أي ملف ببصمة مختلفة بيترفض قبل التثبيت،
       فمفيش حد يقدر يمرر APK متوقّع بمفتاح تاني على أنه تحديث. */
    const val PINNED_SHA256 = "d2fa6c56102747d50be896c803611517c6b4f43d987858723883cdddc014ac7c"

    sealed class Result {
        data class Found(val tag: String, val url: String, val name: String, val size: Long) : Result()
        object None : Result()                       // لسه مفيش إصدارات منشورة
        object UpToDate : Result()                   // انت على آخر إصدار
        data class Failed(val why: String) : Result()
    }

    fun repoOf(input: String): String {
        val s = input.trim().trimEnd('/')
        val m = Regex("github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)").find(s)
            ?: return "3mr10aa/Infinity_Share"
        return m.groupValues[1] + "/" + m.groupValues[2].removeSuffix(".git")
    }

    private fun http(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 12000
        c.readTimeout = 12000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "continuum-share-android")
        try {
            if (c.responseCode !in 200..299) throw RuntimeException("HTTP " + c.responseCode)
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    /** قراءة الإصدارات واختيار أصل الـAPK المناسب. */
    fun check(repoInput: String, current: String): Result = try {
        val repo = repoOf(repoInput)
        val arr = JSONArray(http("https://api.github.com/repos/$repo/releases"))
        if (arr.length() == 0) Result.None else {
            val rel = arr.getJSONObject(0)
            val tag = rel.optString("tag_name", "")
            val assets = rel.optJSONArray("assets")
            var best: JSONObject? = null
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val n = a.optString("name", "").lowercase()
                if (n.endsWith(".apk")) { best = a; if (n.contains("arm64")) break }
            }
            val b = best ?: return Result.Failed("مفيش ملف APK في الإصدار " + tag)
            if (tag.removePrefix("v").trim() == current.trim()) Result.UpToDate
            else Result.Found(tag, b.optString("browser_download_url"), b.optString("name"), b.optLong("size"))
        }
    } catch (e: Exception) { Result.Failed(e.message ?: "فشل الاتصال") }

    fun download(url: String, dest: File): File {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "continuum-share-android")
        try {
            if (c.responseCode !in 200..299) throw RuntimeException("HTTP " + c.responseCode)
            dest.parentFile?.mkdirs()
            c.inputStream.use { inp -> dest.outputStream().use { out -> inp.copyTo(out, 64 * 1024) } }
        } finally { c.disconnect() }
        return dest
    }

    /** بصمة SHA-256 لشهادة توقيع ملف APK. */
    @Suppress("DEPRECATION")
    fun certSha256(ctx: Context, apk: File): String? = try {
        val info = ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, android.content.pm.PackageManager.GET_SIGNATURES)
        val sigs = info?.signatures
        if (sigs == null || sigs.isEmpty()) null else {
            val d = MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray())
            d.joinToString("") { String.format("%02x", it) }
        }
    } catch (e: Exception) { null }

    /** يفتح تثبيت الـAPK بعد التحقق من البصمة. بيرجع نص الخطأ أو null لو تمام. */
    fun install(ctx: Context, apk: File): String? {
        val fp = certSha256(ctx, apk) ?: return "مقدرتش أقرا توقيع الملف"
        if (!fp.equals(PINNED_SHA256, ignoreCase = true))
            return "توقيع الملف مختلف عن توقيع التطبيق — التثبيت مرفوض"
        return try {
            val uri = fileUri(ctx, apk)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
            null
        } catch (e: Exception) { e.message ?: "مقدرتش أفتح المثبّت" }
    }
}

/* إعدادات التحديث محلية على الجهاز — مش جزء من إعدادات التطبيق المشتركة. */
object UpdPrefs {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("infinity_updates", Context.MODE_PRIVATE)
    fun auto(ctx: Context): Boolean = sp(ctx).getBoolean("auto", true)
    fun setAuto(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean("auto", v).apply() }
    fun repo(ctx: Context): String = sp(ctx).getString("repo", Updater.DEF_REPO) ?: Updater.DEF_REPO
    fun setRepo(ctx: Context, v: String) { sp(ctx).edit().putString("repo", v).apply() }
}
