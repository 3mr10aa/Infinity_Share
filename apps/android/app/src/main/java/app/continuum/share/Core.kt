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
    fun motion(ctx: Context) = p(ctx).getBoolean("motion", true)
    fun setMotion(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("motion", v).apply()
    fun hideDevice(ctx: Context) = p(ctx).getBoolean("hideDevice", false)
    fun setHideDevice(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("hideDevice", v).apply()
    /** منفذ الشبكة اللي المستخدم اختاره؛ 0 = الافتراضي (ما بنغيّرش السلوك الافتراضي). */
    fun port(ctx: Context) = p(ctx).getInt("tcpPort", 0).takeIf { it > 0 }
    fun setPort(ctx: Context, v: Int?) =
        p(ctx).edit().putInt("tcpPort", v ?: 0).apply()
    fun pinVerifier(ctx: Context) = PinVault.load(ctx)
    fun setPinVerifier(ctx: Context, v: String?) = PinVault.store(ctx, v)
    /** ترتيب كروت شاشة الإرسال — محفوظ كنص مفصول بفواصل. */
    fun cardOrder(ctx: Context) = p(ctx).getString("sendCardOrder", null)
    fun setCardOrder(ctx: Context, v: String) = p(ctx).edit().putString("sendCardOrder", v).apply()
    /**
     * استقبال LocalSend — **مفتوح افتراضيًا** (زي LocalSend نفسه): أي تطبيق LocalSend
     * على نفس الشبكة يقدر يبعتلنا. اللي بيحمي هو رمز الاستلام ([PinVault]) لو
     * المستخدم حطّه، والمفتاح في الإعدادات لو حب يقفله.
     */
    fun acceptLocalSend(ctx: Context) = p(ctx).getBoolean("acceptLocalSend", true)
    fun setAcceptLocalSend(ctx: Context, v: Boolean) =
        p(ctx).edit().putBoolean("acceptLocalSend", v).apply()
    /**
     * الاستقبال في الخلفية — **مفتوح افتراضيًا**: الاستقبال شغال في الخلفية من غير
     * ما المستخدم يفعّله، وبيقف لما يقفل التطبيق بنفسه أو بعد سكون طويل
     * ([IdleShutdown]). المفتاح ده للتقييد مش للتفعيل.
     */
    fun receiveBg(ctx: Context) = p(ctx).getBoolean("receiveBg", true)
    fun setReceiveBg(ctx: Context, v: Boolean) =
        p(ctx).edit().putBoolean("receiveBg", v).apply()
    /** التاب المفتوح، بمفتاحه النصي (`send`/`receive`/`camera`/`devices`/`settings`). */
    fun tab(ctx: Context) = p(ctx).getString("tab", null)
    fun setTab(ctx: Context, v: String) = p(ctx).edit().putString("tab", v).apply()
    /** النظام وقّف خدمة الاستقبال بنفسه (حد أندرويد 15) — بتظهر ملاحظة في الإعدادات. */
    fun receiveStoppedBySystem(ctx: Context) = p(ctx).getBoolean("recvStopped", false)
    fun setReceiveStoppedBySystem(ctx: Context, v: Boolean) =
        p(ctx).edit().putBoolean("recvStopped", v).apply()
    /** وقت انتهاء جلسة استقبال الويب (ثواني يونكس) — 0 = مفيش جلسة. */
    fun webdropExpiresAt(ctx: Context) = p(ctx).getLong("webdropExpiresAt", 0L)
    fun setWebdropExpiresAt(ctx: Context, v: Long) =
        p(ctx).edit().putLong("webdropExpiresAt", v).apply()
}

object NodeHolder {
    @Volatile var handle: NodeHandle? = null

    fun defaultInbox(ctx: Context): File {
        val ext = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        return File(ext ?: ctx.filesDir, "inbox").apply { mkdirs() }
    }

    @Synchronized
    fun init(ctx: Context): NodeHandle {
        handle?.let { return it }
        val dataDir = File(ctx.filesDir, "continuum-share").apply { mkdirs() }
        val alias = Prefs.alias(ctx) ?: "Infinity"
        val inbox = resolveInbox(ctx)
        val chosen = Prefs.port(ctx)
        val h = try {
            open(ctx, dataDir, alias, inbox, chosen)
        } catch (first: Throwable) {
            // النواة بتجرّب المنافذ اللي بعد الافتراضي بنفسها، فالوصول هنا معناه
            // فشل حقيقي (صلاحية، قرص، أو منفذ المستخدم مشغول). بنجرّب منفذ عابر
            // مرة واحدة بدل ما التطبيق يقف على شاشة البداية للأبد — إلا لو
            // المستخدم اختار منفذ بنفسه، فاختياره ما بيتغيّرش من غير علمه.
            android.util.Log.e("NodeHolder", "core init failed on port $chosen", first)
            if (chosen != null) {
                // منفذ المستخدم بقى مشغول (أو ما بقاش ينفع): بننساه، وإلا كل فتحة
                // للتطبيق هتفشل من غير ما حد يقدر يصلّحه من جوه التطبيق نفسه —
                // الكاتب الوحيد للقيمة دي كان الإعدادات، والإعدادات عايزة نود شغال.
                Prefs.setPort(ctx, null)
                retryDefault(ctx, dataDir, alias, inbox)
            } else {
                open(ctx, dataDir, alias, inbox, 0)
            }
        }
        handle = h
        return h
    }

    /**
     * مجلد استلام **قابل للكتابة فعلًا**.
     *
     * `mkdirs()` كان بيتنادى من غير فحص، فمجلد مش قابل للكتابة (صلاحية اتسحبت،
     * أو مسار على تخزين اتشال) كان التطبيق يقوم عادي وكل استقبال يفشل بعدين.
     * الترتيب: المسار اللي المستخدم اختاره، بعده مجلد التطبيق، وأخيرًا
     * `filesDir/inbox` — ولو وصلنا لآخر واحد بنقولها **مرة واحدة** في العملية.
     */
    private fun resolveInbox(ctx: Context): String {
        val preferred = Prefs.inbox(ctx)
        for (path in listOfNotNull(preferred, defaultInbox(ctx).absolutePath)) {
            val dir = File(path)
            if ((dir.isDirectory || dir.mkdirs()) && dir.canWrite()) return dir.absolutePath
        }
        val fallback = File(ctx.filesDir, "inbox").apply { mkdirs() }
        if (!inboxNoteShown) {
            inboxNoteShown = true
            val text = Strings.t(Prefs.lang(ctx), "inboxFallback")
            android.util.Log.w("NodeHolder", "inbox fallback to ${fallback.absolutePath} (preferred=$preferred)")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        return fallback.absolutePath
    }

    /** مرة واحدة في العملية: التحذير من مجلد الاستلام ما يتكررش كل فتحة. */
    @Volatile
    private var inboxNoteShown = false

    /**
     * بعد نسيان منفذ المستخدم: المسار الافتراضي (النواة بتدوّر على منفذ حر)،
     * وآخر حل منفذ عابر من النظام.
     */
    private fun retryDefault(
        ctx: Context,
        dataDir: File,
        alias: String,
        inbox: String,
    ): NodeHandle = try {
        open(ctx, dataDir, alias, inbox, null)
    } catch (second: Throwable) {
        android.util.Log.e("NodeHolder", "core init failed on the default port", second)
        open(ctx, dataDir, alias, inbox, 0)
    }

    /** فتح النواة على منفذ محدّد (`null` = الافتراضي مع بحث النواة عن منفذ حر). */
    private fun open(
        ctx: Context,
        dataDir: File,
        alias: String,
        inbox: String,
        port: Int?,
    ): NodeHandle =
        NodeHandle(
            dataDir.absolutePath, alias, inbox, Prefs.acceptLocalSend(ctx), port?.toUShort()
        ).also { it.setPinDigest(PinVault.load(ctx)) }

    /**
     * إعادة تشغيل النواة على منفذ جديد عبر [PortController]، واللي بيتختبر بمسار الإنتاج نفسه.
     * لو الربط فشل بنرجع للمنفذ القديم ونشغّله تاني، والهاندل الحيّ بيتبدّل معاه.
     */
    @Synchronized
    fun applyPort(ctx: Context, requested: Int?, activeTransfers: Boolean): PortApply {
        val controller = PortController(
            currentPort = Prefs.port(ctx),
            save = { p -> Prefs.setPort(ctx, p) },
            boot = { port ->
                runCatching {
                    handle?.shutdown()
                    handle = null
                    NodeHandle(
                        File(ctx.filesDir, "continuum-share").apply { mkdirs() }.absolutePath,
                        Prefs.alias(ctx) ?: "Infinity",
                        Prefs.inbox(ctx) ?: defaultInbox(ctx).absolutePath,
                        Prefs.acceptLocalSend(ctx),
                        port?.toUShort()
                    ).also { h ->
                        h.setPinDigest(PinVault.load(ctx))
                        handle = h
                    }
                }
            }
        )
        return controller.apply(requested, activeTransfers)
    }
}

data class Device(
    val deviceId: String, val alias: String, val presence: String,
    val paired: Boolean, val endpoints: List<String>, val lastSeen: Long?,
    val via: String?, val localsend: Boolean,
    /**
     * عنوان Wi-Fi Direct لو الجهاز ده اتشاف من مسح P2P ولسه مش جهاز نواة.
     * `null` في كل الأجهزة اللي بتيجي من النواة.
     */
    val p2pAddress: String? = null,
    /**
     * كل الطرق اللي الجهاز ده بيتوصل بيها. الصف الواحد ممكن يكون له أكتر من
     * بروتوكول (نواة + Quick Share مثلًا)، وده مش تكرار — ده جهاز واحد باختيارات.
     */
    val protocols: Set<Proto> = setOf(Proto.CORE),
    /** بيانات جهاز Quick Share لو الصف ده بيتوصل بيه كمان. */
    val qsEndpointId: String? = null,
    val qsHost: String? = null,
    val qsPort: Int? = null,
    val qsName: String? = null,
) {
    val endpoint: String? get() = endpoints.firstOrNull()

    /** هل الجهاز ده بيتبعت له بالبروتوكول ده دلوقتي؟ */
    fun canSend(proto: Proto): Boolean = when (proto) {
        Proto.CORE -> paired
        Proto.LOCAL_SEND -> localsend && endpoint != null
        Proto.QUICK_SHARE -> qsEndpointId != null && qsHost != null
        Proto.WIFI_DIRECT -> p2pAddress != null
    }

    /** هدف الإرسال لبروتوكول معيّن، أو null لو مش متاح. */
    fun target(proto: Proto): String? = when {
        !canSend(proto) -> null
        proto == Proto.CORE -> deviceId
        proto == Proto.LOCAL_SEND -> endpoint?.let { "ls:$it" }
        proto == Proto.QUICK_SHARE -> qsEndpointId?.let { "qs:$it" }
        proto == Proto.WIFI_DIRECT -> p2pAddress?.let { P2P_TARGET_PREFIX + it }
        else -> null
    }

    /**
     * هدف الإرسال:
     *  - جهاز P2P: بادئة [P2P_TARGET_PREFIX] + العنوان. مش هدف جاهز — لازم
     *    اتصال وتحقق الأول، واللي بيقرا القيمة دي بيفصلها بنفسه قبل الإرسال.
     *  - مربوط: معرّف الجهاز زي ما هو.
     *  - LocalSend: `ls:<endpoint>`.
     */
    /**
     * الصف ده جهاز نواة؟ معرّف جهاز النواة مشتق من المفتاح العام، وأجهزة
     * LocalSend الأجنبية معرّفها `localsend:<بصمة>` — فده الفرق اللي بيفصل
     * جهازنا عن جهاز تطبيق تاني على نفس الشبكة.
     */
    val coreCapable: Boolean
        get() = !deviceId.startsWith(LOCALSEND_ID_PREFIX) && (paired || endpoint != null)

    /**
     * هدف الإرسال — **مسارنا الأول** (قرار Amr): أي صف ليه هوية نواة بيتبعت
     * عليه، مربوط أو مش مربوط (الاقتران بيتعرض في مكانه). Quick Share و
     * LocalSend بقوا اختيارات صريحة، مش السقوط الصامت لجهاز مش مربوط.
     */
    val sendTarget: String? get() = when {
        coreCapable -> deviceId
        localsend && endpoint != null -> "ls:$endpoint"
        // Quick Share اتشال من التوجيه بقرار Amr (مؤقتًا). الكود فاضل في الشجرة
        // نايم ومش بيتنادى؛ الصف اللي مالوش عنوان نواة بيقول السبب بدل ما
        // يسقط على بروتوكول تاني.
        p2pAddress != null -> P2P_TARGET_PREFIX + p2pAddress
        else -> null
    }

    companion object {
        /** بادئة هدف الإرسال لجهاز اتشاف بـWi-Fi Direct. */
        const val P2P_TARGET_PREFIX = "p2p:"

        /** بادئة معرّف جهاز LocalSend أجنبي (مش نواة) — من `node.rs`. */
        const val LOCALSEND_ID_PREFIX = "localsend:"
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
    }.filter { d -> d.endpoints.isEmpty() || d.endpoints.any { usableEndpoint(it) } }
}

/**
 * عنوان صالح للإرسال: منفذ أكبر من صفر، ومش loopback ولا 0.0.0.0.
 * (النواة بقت ترفض الحالات دي، وده حزام تاني في الواجهة.)
 */
fun usableEndpoint(endpoint: String): Boolean {
    val port = endpoint.substringAfterLast(':', "").toIntOrNull() ?: 0
    val host = endpoint.substringBeforeLast(':', "")
    return port > 0 && host != "0.0.0.0" && !host.startsWith("127.")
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

/** عزل اتجاهي: الحجم والتاريخ بيتقروا شمال-يمين جوه سطر عربي، والأرقام ما بتتبدّلش. */
fun ltrRun(s: String): String = "\u2068" + s + "\u2069"

/**
 * سبب قصير مترجم بدل نص الاستثناء الخام: اللي على الشاشة حاجة المستخدم يفهمها،
 * والنص الخام بيمشي على اللوج بس — عشان أي بلاغ فشل يبقى قابل للتتبع من غير
 * ما نطلب من المستخدم يعيد المشكلة.
 */
fun whyOf(t: Throwable?, lang: String): String {
    if (t != null) android.util.Log.w("Infinity", "whyOf", t)
    // سبب النواة الحقيقي بيتحوّل لمفتاح مفهوم بدل ما يضيع: الرسائل دي هي اللي
    // بتقول للمستخدم يعمل إيه بالظبط (اقتران، تحديث، كود غلط، شبكة).
    whyOfText(t?.message, lang).takeIf { it.isNotEmpty() }?.let { return it }
    val key = when (t) {
        null -> "failed"
        is java.net.SocketTimeoutException -> "whyTimeout"
        is java.net.UnknownHostException -> "whyNetwork"
        is java.net.ConnectException -> "whyNetwork"
        is java.net.SocketException -> "whyNetwork"
        is java.io.FileNotFoundException -> "whyFile"
        is java.io.IOException -> "whyFile"
        is SecurityException -> "whyDenied"
        else -> "failed"
    }
    return Strings.t(lang, key)
}

/** نفس الفكرة لما اللي عندنا نص مش استثناء. بيرجّع فاضي لما ما نعرفش نصنّفه. */
fun whyOfText(raw: String?, lang: String): String {
    if (raw.isNullOrBlank()) return ""
    android.util.Log.w("Infinity", raw)
    val r = raw.lowercase()
    val key = when {
        r.contains("no-apk-for-device") -> "whyNoApk"
        r.contains("rejected:") || r.contains("refused") && r.contains("quick") -> "whyQsRejected"
        r.contains("quickshare peer is gone") -> "whyQsPeerGone"
        r.contains("quickshare text is not wired") -> "whyQsText"
        r.contains("cancelled") && r.contains("quick") -> "whyQsCancelled"
        r.contains("too large") -> "whyTooLarge"
        r.contains("incomplete download") -> "whyIncomplete"
        r.contains("pairing is not open") || r.contains("pairing-closed") -> "whyPairingClosed"
        r.contains("pairing code proof failed") || r.contains("wrong code") -> "whyBadCode"
        r.contains("is not a paired known device") || r.contains("matched 0 paired")
            || r.contains("unpaired device") || r.contains("not-paired") -> "whyNotPaired"
        r.contains("no known endpoint") -> "whyNoEndpoint"
        r.contains("fingerprint") || r.contains("identity differs") -> "whyIdentity"
        r.contains("no ipv4") || r.contains("no non-loopback") -> "whyNoNetwork"
        // فئات الفشل اللي كانت بتطلع برسالة عامة: لكل واحدة سبب باسمها.
        r.contains("tls") || r.contains("certificate") || r.contains("handshake") -> "whyTls"
        r.contains("auth") || r.contains("proof") || r.contains("signature invalid") -> "whyAuth"
        r.contains("hash") || r.contains("chunk") -> "whyChunk"
        r.contains("no space") || r.contains("enospc") || r.contains("disk full") -> "whySpace"
        r.contains("permission denied") || r.contains("read-only") || r.contains("write failed")
            || r.contains("io error") -> "whyDisk"
        r.contains("stale") || r.contains("endpoint is gone") || r.contains("unreachable endpoint") -> "whyStale"
        r.contains("timeout") || r.contains("timed out") -> "whyTimeout"
        r.contains("refused") || r.contains("unreachable") || r.contains("network") -> "whyNetwork"
        r.contains("unknown host") || r.contains("dns") || r.contains("connect") -> "whyNetwork"
        r.contains("permission") || r.contains("denied") -> "whyDenied"
        r.contains("signature") || r.contains("توقيع") -> "whySignature"
        else -> return ""
    }
    return Strings.t(lang, key)
}

/** «تعذّر كذا · السبب» — والسبب بيتشال خالص لو مش معروف. */
fun withWhy(base: String, why: String): String = if (why.isBlank()) base else "$base · $why"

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

/** بصمة SHA-256 للـPIN — بنحفظ البصمة بس، مش الرمز. */
fun pinDigestOf(pin: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(pin.trim().toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * خزنة بصمة الـPIN: مفتاح AES-GCM جوه Android Keystore (مش بيتعمله نسخ احتياطي)،
 * والبصمة نفسها متشفّرة في التخزين. مفيش بصمة ولا رمز بيتكتبوا في اللوج.
 */
object PinVault {
    private const val ALIAS = "infinity-pin-key"
    private const val PREF = "receivePinVerifier"
    private const val GCM = "AES/GCM/NoPadding"

    private fun keyStore() = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(): javax.crypto.SecretKey {
        val ks = keyStore()
        (ks.getEntry(ALIAS, null) as? java.security.KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore")
        gen.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun store(ctx: Context, verifier: String?) {
        val prefs = ctx.getSharedPreferences("infinity", Context.MODE_PRIVATE)
        if (verifier.isNullOrEmpty()) {
            prefs.edit().remove(PREF).apply()
            return
        }
        val cipher = javax.crypto.Cipher.getInstance(GCM)
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.iv + cipher.doFinal(verifier.toByteArray())
        prefs.edit().putString(PREF, android.util.Base64.encodeToString(sealed, android.util.Base64.NO_WRAP)).apply()
    }

    fun load(ctx: Context): String? {
        val stored = ctx.getSharedPreferences("infinity", Context.MODE_PRIVATE).getString(PREF, null) ?: return null
        return runCatching {
            val raw = android.util.Base64.decode(stored, android.util.Base64.NO_WRAP)
            val iv = raw.copyOfRange(0, 12)
            val body = raw.copyOfRange(12, raw.size)
            val cipher = javax.crypto.Cipher.getInstance(GCM)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(128, iv))
            String(cipher.doFinal(body))
        }.getOrNull()
    }
}

/**
 * ترتيب آمن للكروت: بيحترم المحفوظ، وبيتجاهل أي معرّف مش معروف أو مكرر،
 * وبيرجّع الافتراضي لو مفيش حاجة محفوظة. النتيجة دايمًا فيها كل الكروت مرة واحدة.
 */
fun sanitizeCardOrder(stored: List<String>?, valid: List<String>): List<String> {
    if (stored.isNullOrEmpty()) return valid
    val kept = stored.filter { it in valid }.distinct()
    val missing = valid.filter { it !in kept }
    return kept + missing
}

fun parseCardOrder(raw: String?): List<String>? =
    raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }

fun encodeCardOrder(order: List<String>): String = order.joinToString(",")

/**
 * مكان السقوط الحقيقي: بنمشي على حدود الكروت المجاورة المقاسة، مش على ارتفاع الكارت المسحوب.
 * الكارت بيتحرك خطوة لما يتعدى نص ارتفاع الجار اللي في طريقه، فالأحجام المختلفة بتتصرف صح.
 */
fun resolveDropIndex(order: List<String>, heights: Map<String, Int>, id: String, dy: Float): Int {
    val from = order.indexOf(id)
    if (from < 0 || dy == 0f) return from
    var index = from
    var remaining = dy
    if (dy > 0f) {
        while (index + 1 < order.size) {
            val h = (heights[order[index + 1]] ?: 0).toFloat()
            if (h <= 0f) break
            if (remaining < h / 2f) break
            remaining -= h
            index++
        }
    } else {
        while (index - 1 >= 0) {
            val h = (heights[order[index - 1]] ?: 0).toFloat()
            if (h <= 0f) break
            if (-remaining < h / 2f) break
            remaining += h
            index--
        }
    }
    return index
}

/**
 * التحقق من منفذ الشبكة اللي المستخدم بيكتبه: أرقام بس، ومدى آمن (1024..65535)،
 * ومش نفس المنفذ الحالي. الافتراضي ما بيتغيّرش من نفسه أبدًا.
 */
fun validatePort(input: String, current: Int): PortCheck {
    val text = input.trim()
    if (text.isEmpty()) return PortCheck.Empty
    if (text.any { !it.isDigit() }) return PortCheck.NotANumber
    val value = text.toIntOrNull() ?: return PortCheck.OutOfRange
    if (value < 1024 || value > 65535) return PortCheck.OutOfRange
    if (value == current) return PortCheck.Unchanged
    return PortCheck.Ok(value)
}

sealed class PortCheck {
    object Empty : PortCheck()
    object NotANumber : PortCheck()
    object OutOfRange : PortCheck()
    object Unchanged : PortCheck()
    data class Ok(val port: Int) : PortCheck()
}

/** نتيجة تطبيق تغيير المنفذ. */
sealed class PortApply {
    data class Applied(val port: Int?) : PortApply()
    data class Reverted(val previous: Int?, val error: String) : PortApply()
    data class Blocked(val reason: String) : PortApply()

    /**
     * المنفذ الجديد فشل **والرجوع للقديم فشل كمان**: مفيش نود شغال دلوقتي.
     * ده مش «المنفذ فشل» — ده المحرّك واقف، والواجهة لازم تقول كده.
     */
    data class Failed(val previous: Int?, val error: String) : PortApply()
}

/**
 * مسار تغيير المنفذ الفعلي، قابل للاختبار بمساره الحقيقي:
 * 1) لو فيه نقل شغّال → مرفوض من غير أي تغيير.
 * 2) بنحاول نشغّل المنفذ الجديد. نجح → اتحفظ وخلصنا.
 * 3) فشل → بنرجّع المنفذ المحفوظ القديم ونشغّله. لو رجع → Reverted،
 *    ولو حتى القديم فشل → Reverted مع الخطأ، والحالة المحفوظة بترجع للقديم في الحالتين.
 */
class PortController(
    private val currentPort: Int?,
    private val save: (Int?) -> Unit,
    private val boot: (Int?) -> Result<Unit>
) {
    fun apply(requested: Int?, activeTransfers: Boolean): PortApply {
        if (activeTransfers) return PortApply.Blocked("transfer-running")
        val attempt = boot(requested)
        if (attempt.isSuccess) {
            save(requested)
            return PortApply.Applied(requested)
        }
        val reason = attempt.exceptionOrNull()?.message ?: "bind-failed"
        val rolled = boot(currentPort)
        save(currentPort)
        if (rolled.isSuccess) return PortApply.Reverted(currentPort, reason)
        return PortApply.Failed(currentPort, rolled.exceptionOrNull()?.message ?: reason)
    }
}
