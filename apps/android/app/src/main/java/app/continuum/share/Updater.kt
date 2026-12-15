package app.continuum.share

import android.content.Context
import android.content.Intent
import android.os.Build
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


    /** "v0.3.1" -> [0,3,1]. بيرجع null لو مفيش أرقام. */
    private fun verParts(v: String): List<Int>? {
        val m = Regex("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:\\.(\\d+))?").find(v.trim().removePrefix("v").removePrefix("V"))
            ?: return null
        return (1..4).map { i -> m.groupValues.getOrNull(i)?.toIntOrNull() ?: 0 }
    }

    /** مقارنة رقمية مقطع بمقطع، مش نصية: 0.3.10 أكبر من 0.3.9. */
    private fun verCmp(a: List<Int>, b: List<Int>): Int {
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /** رموز المعمارية اللي ممكن تظهر في اسم الملف. */
    private val ABI_TOKENS = listOf(
        "arm64-v8a", "arm64", "aarch64",
        "armeabi-v7a", "armeabi", "armv7", "armhf",
        "x86_64", "x64", "x86",
    )

    /** رموز معمارية واحدة، الأشهر في أسماء الملفات الأول. */
    private fun tokensFor(abi: String): List<String> = when (abi.lowercase()) {
        "arm64-v8a" -> listOf("arm64-v8a", "arm64", "aarch64")
        "armeabi-v7a" -> listOf("armeabi-v7a", "armeabi", "armv7", "armhf")
        "x86_64" -> listOf("x86_64", "x64")
        "x86" -> listOf("x86")
        else -> listOf(abi.lowercase())
    }

    /**
     * ترتيب الملف بالنسبة للجهاز: **أقل = أنسب**. `null` = الملف بيخص معمارية
     * الجهاز مش بيدعمها، فما ينفعش ننزّله أصلًا.
     *
     * الترتيب بيتبع [abis] نفسه (Build.SUPPORTED_ABIS مرتب بالأفضلية)، والملف اللي
     * مفيهوش أي رمز معمارية بيتعامل كملف شامل وبيكون آخر الاختيارات. قبل كده كان
     * أول ملف .apk هو اللي بيتاخد، وأي اسم فيه "arm64" بس هو اللي بيتفضّل — يعني
     * ممكن ينزّل ملف معمارية تانية ويفشل عند التثبيت أو يشتغل بالغلط.
     */
    fun assetRank(name: String, abis: List<String>): Int? {
        val n = name.lowercase()
        if (ABI_TOKENS.none { n.contains(it) }) return abis.size   // شامل
        for ((i, abi) in abis.withIndex()) {
            if (tokensFor(abi).any { n.contains(it) }) return i
        }
        return null
    }

    /** قراءة الإصدارات واختيار أصل الـAPK المناسب. */
    fun check(repoInput: String, current: String): Result {
        return try {
        val repo = repoOf(repoInput)
        val arr = JSONArray(http("https://api.github.com/repos/$repo/releases"))
        if (arr.length() == 0) return Result.None
        val cur = verParts(current) ?: listOf(0)
        val abis = Build.SUPPORTED_ABIS.toList()
        // شفنا ملفات APK في الإصدارات الأحدث بس مفيش ولا واحد بيشتغل على المعمارية دي
        var sawApk = false
        var bestVer: List<Int>? = null
        var bestTag = ""
        var bestAsset: JSONObject? = null
        for (i in 0 until arr.length()) {
            val rel = arr.getJSONObject(i)
            if (rel.optBoolean("draft", false)) continue
            if (rel.optBoolean("prerelease", false)) continue
            val tag = rel.optString("tag_name", "")
            val ver = verParts(tag) ?: continue
            if (verCmp(ver, cur) <= 0) continue          // never offer a downgrade or the same version
            val assets = rel.optJSONArray("assets") ?: continue
            var pick: JSONObject? = null
            var bestRank = Int.MAX_VALUE
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val n = a.optString("name", "")
                if (!n.lowercase().endsWith(".apk")) continue
                val rank = assetRank(n, abis) ?: continue   // ملف لمعمارية الجهاز مش بيدعمها
                if (rank < bestRank) { bestRank = rank; pick = a }
            }
            if (pick == null) { sawApk = true; continue }
            val a = pick
            if (bestVer == null || verCmp(ver, bestVer) > 0) {
                bestVer = ver
                bestTag = tag
                bestAsset = a
            }
        }
        val a = bestAsset ?: return if (sawApk) Result.Failed("no-apk-for-device") else Result.UpToDate
        Result.Found(bestTag, a.optString("browser_download_url"), a.optString("name"), a.optLong("size"))
    } catch (e: Exception) { Result.Failed(e.message ?: "فشل الاتصال") }
    }

    /** لو مفيش بايت وصل في المدة دي، التنزيل واقف مش بطيء. */
    private const val IDLE_STALL_MS = 30_000L

    /** سقف حجم ملف التحديث: أكبر من كده بيترفض قبل ما يتكتب على القرص. */
    const val MAX_BYTES = 250L * 1024 * 1024

    fun download(url: String, dest: File, onProgress: ((Long, Long) -> Unit)? = null): File {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "continuum-share-android")
        // التنزيل بيمشي على ملف مؤقت، والملف النهائي بيتكتب بس بعد ما التنزيل يخلص
        // ويطابق الطول المعلن. قبل كده كان بيكتب على الوجهة على طول: تنزيل مقطوع
        // كان بيسيب ملف ناقص في مكان الملف الجاهز.
        val tmp = File(dest.absoluteFile.parentFile, dest.name + ".part")
        try {
            if (c.responseCode !in 200..299) throw RuntimeException("HTTP " + c.responseCode)
            tmp.parentFile?.mkdirs()
            val total = c.contentLengthLong
            if (total > MAX_BYTES) throw java.io.IOException("too large: $total bytes")
            var done = 0L
            var lastPct = -2
            c.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var lastByte = android.os.SystemClock.elapsedRealtime()
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (n > 0) lastByte = android.os.SystemClock.elapsedRealtime()
                        if (android.os.SystemClock.elapsedRealtime() - lastByte > IDLE_STALL_MS) {
                            throw java.io.IOException("stalled")
                        }
                        out.write(buf, 0, n)
                        done += n
                        if (done > MAX_BYTES) throw java.io.IOException("too large: more than $MAX_BYTES bytes")
                        if (onProgress != null) {
                            // بنبلّغ بس لما النسبة تتغير، مش كل بلوك
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != lastPct) { lastPct = pct; onProgress(done, total) }
                        }
                    }
                }
            }
            // الطول المعلن لازم يطابق اللي وصل فعلًا. لو السيرفر ما بعتش Content-Length
            // (total <= 0) مفيش مطابقة ممكنة، وده بيبان من فحص التوقيع وقت التثبيت.
            if (total > 0 && done != total) {
                throw java.io.IOException("incomplete download: $done of $total bytes")
            }
            if (dest.exists() && !dest.delete()) {
                throw java.io.IOException("cannot replace existing " + dest.name)
            }
            if (!tmp.renameTo(dest)) throw java.io.IOException("cannot rename " + tmp.name)
        } catch (e: Throwable) {
            runCatching { tmp.delete() }
            throw e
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

    /** يفتح تثبيت الـAPK بعد التحقق من البصمة، وبيرجّع كود النتيجة. */
    /**
     * نتيجة التثبيت **كود** مش نص: الملف ده مابيعرفش لغة، والواجهة هي اللي بتترجم.
     * قبل كده كان بيرجّع رسالة عربية مكتوبة هنا، وواحدة منها كانت `e.message` خام.
     */
    enum class Install { OK, BAD_CERT, BAD_SIGNATURE, NO_INSTALLER }

    fun install(ctx: Context, apk: File): Install {
        val fp = certSha256(ctx, apk) ?: return Install.BAD_CERT
        if (!fp.equals(PINNED_SHA256, ignoreCase = true)) return Install.BAD_SIGNATURE
        return try {
            val uri = fileUri(ctx, apk)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
            Install.OK
        } catch (e: Exception) {
            android.util.Log.w("Infinity", "install", e)
            Install.NO_INSTALLER
        }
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
