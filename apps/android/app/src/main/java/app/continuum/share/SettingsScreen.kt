package app.continuum.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import app.infinity.quickshare.p0.QuickShareInboxService
import app.infinity.quickshare.p0.QuickSharePrefs
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.continuum_share_ffi.NodeHandle

/* الإعدادات: أقسام بعنوانها برّه الكارت، وجوه الكارت صفوف بسطر واحد.
   كل صف: الاسم يمين، والمفتاح أو القيمة شمال. مفيش جمل شرح.
   كل عنصر تحكّم واحد من تلاتة: toggle، chip قيمة، أو زر صغير. */

@Composable
fun Chip(g: Glass, text: String, onClick: (() -> Unit)? = null) {
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == LayoutDirection.Rtl
    Row(
        Modifier.clip(RoundedCornerShape(9.dp))
            .background(Color.White.copy(alpha = if (g.dark) 0.07f else 0.75f))
            .border(1.dp, Color.White.copy(alpha = if (g.dark) 0.12f else 0.9f), RoundedCornerShape(9.dp))
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text, color = g.ink.copy(alpha = 0.88f), fontSize = 13.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        // سهم صغير بس على الشيبس اللي بتتضغط فعلًا: اللي مش بيتضغط يبقى قيمة ساكنة
        if (onClick != null) {
            Spacer(Modifier.width(4.dp))
            Text(if (rtl) "‹" else "›", color = g.ink.copy(alpha = 0.5f), fontSize = 13.sp)
        }
    }
}

@Composable
fun ActionButton(g: Glass, text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = if (g.dark) 0.10f else 0.85f))
            .border(1.dp, Color.White.copy(alpha = if (g.dark) 0.20f else 1f), RoundedCornerShape(10.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text, color = g.ink.copy(alpha = if (enabled) 0.9f else 0.4f), fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

/**
 * زرار نسخ بأيقونة مرسومة بإيدينا: مربعين متراكبين، بنفس سُمك خطوط وسماكة
 * حدود باقي أزرار الإعدادات — مش رمز من مكتبة النظام ولا صورة.
 *
 * لما يتداس بينكمش شوية وبيتلون بالسماوي لحظة وبعدها بيرجع. مفيش نص جديد
 * بيتكتب على الشاشة: الإحساس إن الحاجة اتعملت هو الأنيميشن نفسه.
 */
@Composable
fun CopyIconButton(
    g: Glass,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val motion = LocalMotion.current
    var copied by remember { mutableStateOf(false) }
    val sc by animateFloatAsState(
        targetValue = if (copied && motion) 0.84f else 1f,
        animationSpec = spring(dampingRatio = 0.34f, stiffness = 900f),
        label = "copy-pop"
    )
    val ink = if (copied) g.cyan else g.ink.copy(alpha = if (enabled) 0.9f else 0.4f)
    LaunchedEffect(copied) {
        if (copied) {
            delay(850)
            copied = false
        }
    }
    Box(
        Modifier.size(30.dp)
            .graphicsLayer { scaleX = sc; scaleY = sc }
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = if (g.dark) 0.10f else 0.85f))
            .border(1.dp, Color.White.copy(alpha = if (g.dark) 0.20f else 1f), RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClickLabel = label) {
                onClick()
                copied = true
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(15.dp)) {
            val s = size.minDimension
            val stroke = s * 0.105f
            val b = s * 0.08f            // مكان المربع اللي ورا
            val r = s * 0.16f
            val back = s * 0.60f
            val fl = s * 0.32f           // مكان المربع اللي قدام
            val fs = s * 0.60f
            val gap = stroke * 1.2f      // فاصل صغير عند التقاطع بدل ما الطرفين يخبطوا
            val st = Stroke(
                width = stroke,
                cap = androidx.compose.ui.graphics.StrokeCap.Butt,
                join = androidx.compose.ui.graphics.StrokeJoin.Round
            )
            // المربع اللي ورا: مفتوح عند الركن اللي المربع اللي قدام بيدخل عليه
            val path = Path().apply {
                moveTo(b + back, fl - gap)
                lineTo(b + back, b + r)
                quadraticBezierTo(b + back, b, b + back - r, b)
                lineTo(b + r, b)
                quadraticBezierTo(b, b, b, b + r)
                lineTo(b, b + back - r)
                quadraticBezierTo(b, b + back, b + r, b + back)
                lineTo(fl - gap, b + back)
            }
            drawPath(path, color = ink, style = st)
            // المربع اللي قدام
            drawRoundRect(
                color = ink,
                topLeft = Offset(fl, fl),
                size = Size(fs, fs),
                cornerRadius = CornerRadius(r, r),
                style = st
            )
        }
    }
}

@Composable
fun SettingRow(
    g: Glass, label: String, subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    control: (@Composable () -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label, color = g.ink, fontSize = 15.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) Text(
                subtitle, color = g.mute, fontSize = 11.5.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (control != null) {
            Spacer(Modifier.width(10.dp))
            control()
        }
    }
}

/**
 * قايمة أجهزة Wi-Fi Direct: كل الأجهزة المتاحة بأسمائها الحقيقية، واللي اسمه مطابق
 * لاسم تطبيقنا بيتعرض الأول بشيبس «مرشّح» — عرض بس، مفيش حجب ومفيش اتصال تلقائي.
 */
@Composable
fun WifiDirectPeers(
    g: Glass, lang: String, peers: List<P2pPeer>, busy: String?, onPick: (String) -> Unit
) {
    fun t(k: String) = Strings.t(lang, k)
    if (peers.isEmpty()) {
        Text(
            t("wdNone"), color = g.mute, fontSize = 11.5.sp,
            modifier = Modifier.padding(vertical = 8.dp)
        )
        return
    }
    Column(Modifier.fillMaxWidth()) {
        peers.forEach { p ->
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = busy == null) { onPick(p.address) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        p.name.ifBlank { p.address }, color = g.ink, fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        p.address, color = g.mute, fontSize = 11.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (busy == p.address) Text(t("wdConnecting"), color = g.mute, fontSize = 11.5.sp)
                else if (p.candidate) Chip(g, t("wdCandidate"))
            }
        }
    }
}

/** فتح شاشة صلاحيات التطبيق، أو خدمات الموقع لو المشكلة فيها. */
fun openWifiDirectSettings(ctx: Context, location: Boolean) {
    runCatching {
        val intent = if (location) {
            Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        } else {
            Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", ctx.packageName, null)
            )
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }
}

@Composable
fun SettingDivider(g: Glass) {
    Box(
        Modifier.fillMaxWidth().height(1.dp)
            .background(Color.White.copy(alpha = if (g.dark) 0.06f else 0.4f))
    )
}

@Composable
fun SettingSection(g: Glass, title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            title, color = g.mute, fontSize = 12.sp,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp)
        )
        GlassCard(g, Modifier.fillMaxWidth(), strong = true, enter = false) { content() }
    }
}

/** صفحة إشعارات التطبيق في إعدادات النظام — الحاجة الوحيدة اللي بتفتح الإذن. */
/** استثناء توفير البطارية: النظام هو مصدر الحقيقة، مش تفضيل محفوظ عندنا. */
fun batteryExemptNow(ctx: Context): Boolean = runCatching {
    (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
        .isIgnoringBatteryOptimizations(ctx.packageName)
}.getOrDefault(false)

/**
 * فتح شاشة «غير مقيّد» للتطبيق. بنجرّب النافذة المباشرة الأول (بتفتح على
 * التطبيق نفسه)، ولو الجهاز رفضها بنفتح قايمة استثناءات البطارية. مفيش أي
 * طلب إذن في الحالتين: ده إعداد بيشغّله المستخدم بإيده.
 */
fun openBatterySettings(ctx: Context) {
    runCatching {
        ctx.startActivity(
            Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure {
        runCatching {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

fun openNotificationSettings(ctx: Context) {
    runCatching {
        ctx.startActivity(
            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure {
        runCatching {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + ctx.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

@Composable
fun SettingsTab(
    g: Glass, lang: String, setLang: (String) -> Unit,
    themePref: String, setTheme: (String) -> Unit,
    node: NodeHandle, alias: String, setAliasUi: (String) -> Unit,
    activeTransfers: Boolean = false,
    onNodeChanged: () -> Unit = {}
) {
    fun t(k: String) = Strings.t(lang, k)
    fun n(v: String) = locNum(v, lang)
    val ctx = LocalContext.current
    // نسخة الاختبار الجانبية مالهاش دعوة بمحدث الإنتاج
    val sideBuild = ctx.packageName.endsWith(".dev")
    val scope = rememberCoroutineScope()

    /** رسالة التثبيت من الكود — مفيش نص استثناء بيوصل للشاشة. */
    fun installMsg(r: Updater.Install): String = when (r) {
        Updater.Install.OK -> t("updateReady")
        Updater.Install.BAD_CERT -> withWhy(t("updFailed"), t("whyFile"))
        Updater.Install.BAD_SIGNATURE -> withWhy(t("updFailed"), t("whySignature"))
        Updater.Install.NO_INSTALLER -> withWhy(t("updFailed"), t("whyInstall"))
    }

    var langMenu by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var diag by remember { mutableStateOf("") }
    var quickShare by remember { mutableStateOf(false) }
    var showSupport by remember { mutableStateOf(false) }
    var pinDigest by remember { mutableStateOf(PinVault.load(ctx)) }
    var pinDraft by remember { mutableStateOf("") }
    var pinDialog by remember { mutableStateOf(false) }
    var port by remember {
        mutableStateOf(
            Regex("\"tcpPort\"\\s*:\\s*(\\d+)").find(node.identityJson())?.groupValues?.get(1) ?: "53317"
        )
    }
    var portDialog by remember { mutableStateOf(false) }
    var portDraft by remember { mutableStateOf(port) }
    var portMsg by remember { mutableStateOf("") }

    val identity = remember { runCatching { prettyJson(node.identityJson()) }.getOrDefault("") }
    val ips = remember {
        Regex("\"ips\"\\s*:\\s*\\[([^\\]]*)\\]").find(identity)?.groupValues?.get(1)
            ?.replace("\"", "")?.trim() ?: ""
    }

    var motion by remember { mutableStateOf(Prefs.motion(ctx)) }
    // إخفاء الجهاز: بيقرا الحالة من النواة نفسها، والتغيير بيمر على النواة مش على التفضيلات
    var hideDevice by remember { mutableStateOf(Prefs.hideDevice(ctx)) }
    // فشل تبديل «إخفاء الجهاز» بيتكتب في سطر الصف بدل ما يضيع
    var hideNote by remember { mutableStateOf("") }
    var receiveBg by remember { mutableStateOf(Prefs.receiveBg(ctx)) }
    // استقبال LocalSend — مفتوح افتراضيًا. الحالة من التفضيلات، والنواة الحيّة
    // بتتغيّر مع كل تبديل (setAcceptLocalsend) مش التفضيلات بس.
    var lsRecv by remember { mutableStateOf(Prefs.acceptLocalSend(ctx)) }
    // Quick Share — مفتاح واحد بيشغّل تلاتة مع بعض: إعلان BLE، سجل mDNS،
    // ومستقبل Quick Share نفسه. مقفول افتراضيًا، وبيفضل شغال لحد ما المستخدم يقفله.
    var bleQs by remember { mutableStateOf(QuickShareBle.enabled(ctx)) }
    // Wi-Fi Direct — مقفول افتراضيًا، ومفيش أي اتصال تلقائي
    var wifiDirect by remember { mutableStateOf(WifiDirectLink.enabled(ctx)) }

    // التطبيق **مش بيطلب** إذن الإشعارات أبدًا (قرار Amr). الإذن بيتفتح من إعدادات
    // النظام بس، والسطر تحت بيفسّر ده وبيوصل للمكان اللي بيتفتح منه.
    // بنقرا الحالة كل مرة الشاشة ترجع للمقدمة، عشان ترجع من الإعدادات تبقى محدّثة.
    var notifTick by remember { mutableStateOf(0) }
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) notifTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val notifAllowed = remember(notifTick) {
        androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    }
    // استثناء البطارية: من النظام، وبيتقرا تاني كل مرة الشاشة ترجع للمقدمة.
    var batteryExempt by remember(notifTick) { mutableStateOf(batteryExemptNow(ctx)) }

    // ---- التحديثات ----
    var cur by remember { mutableStateOf("") }
    var updMsg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(UpdPrefs.auto(ctx)) }
    var repo by remember { mutableStateOf(UpdPrefs.repo(ctx)) }
    var repoDraft by remember { mutableStateOf(repo) }
    var repoDialog by remember { mutableStateOf(false) }
    var updPct by remember { mutableStateOf<Int?>(null) }
    var locMsg by remember { mutableStateOf("") }
    var aliasDraft by remember { mutableStateOf(alias) }
    var aliasDialog by remember { mutableStateOf(false) }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == LayoutDirection.Rtl

    fun oneUpdateFlow() {
        if (busy || UpdateState.running) return
        // خلص تنزيل قبل كده؟ الزرار بيفتح المثبّت بدل ما يعيد التنزيل.
        if (UpdateState.phase == UpdateState.Phase.READY) {
            val f = UpdateState.file
            if (f != null && f.isFile) {
                UpdateState.installPending = false
                updMsg = installMsg(
                    runCatching { Updater.install(ctx, f) }.getOrDefault(Updater.Install.NO_INSTALLER)
                )
                return
            }
        }
        busy = true
        updMsg = t("checking")
        updPct = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { Updater.check(repo, cur) }
            when (r) {
                is Updater.Result.Found -> {
                    // التنزيل مابقاش هنا: الخدمة بتكمّل لو الشاشة اتقفلت أو المستخدم خرج،
                    // والحالة في UpdateState — مش في composition دي.
                    updMsg = t("downloading")
                    UpdateService.start(ctx, r.url)
                }
                Updater.Result.None -> updMsg = t("updNone")
                Updater.Result.UpToDate -> updMsg = t("updCurrent")
                is Updater.Result.Failed -> updMsg = withWhy(t("updFailed"), whyOfText(r.why, lang))
            }
            busy = false
        }
    }

    // حالة التنزيل بتتقرا من UpdateState: عايشة برّه الشاشة، فلو رجع بعد ما خرج
    // بيلاقي التنزيل ماشي أو خلص — مش بيبدأ من الأول.
    LaunchedEffect(Unit) {
        snapshotFlow { Triple(UpdateState.phase, UpdateState.pct, UpdateState.message) }
            .collect { (phase, pct, msg) ->
                when (phase) {
                    UpdateState.Phase.DOWNLOADING -> {
                        updPct = pct
                        updMsg = t("downloading") + (if (pct != null) " $pct%" else "")
                    }
                    UpdateState.Phase.READY -> {
                        updPct = 100
                        updMsg = t("updateReady")
                    }
                    UpdateState.Phase.FAILED -> {
                        updPct = null
                        updMsg = msg.ifEmpty { t("updFailed") }
                    }
                    UpdateState.Phase.IDLE -> {}
                }
            }
    }

    // خلص ووصل هنا: المثبّت بيتفتح من الواجهة مرة واحدة (الخدمة ممنوع عليها تفتح شاشة).
    LaunchedEffect(UpdateState.phase) {
        if (UpdateState.phase == UpdateState.Phase.READY && UpdateState.installPending) {
            UpdateState.installPending = false
            val f = UpdateState.file
            if (f != null && f.isFile) {
                val r = runCatching { Updater.install(ctx, f) }
                    .getOrDefault(Updater.Install.NO_INSTALLER)
                if (r != Updater.Install.OK) updMsg = installMsg(r)
            }
        }
    }

    LaunchedEffect(Unit) {
        cur = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }.getOrDefault("")
        // فحص حضور Quick Share — قبل كده كان intent واحد بـMATCH_DEFAULT_ONLY
        // وبيرجع فاضي على أندرويد 14 رغم إن Quick Share موجود (شوف [quickSharePresent]).
        runCatching { node.setHidden(Prefs.hideDevice(ctx)) }
        hideDevice = runCatching { node.hidden() }.getOrDefault(Prefs.hideDevice(ctx))
        quickShare = runCatching { quickSharePresent(ctx) }.getOrDefault(false)
        if (UpdPrefs.auto(ctx) && !sideBuild) {
            val r = withContext(Dispatchers.IO) { Updater.check(repo, cur) }
            if (r is Updater.Result.Found) updMsg = t("updFound") + " · " + r.tag
        }
    }

    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val path = treeUriToPath(uri)
            // قبل كده: لو المسار مش اتحوّل أو المجلد مش قابل للكتابة، مفيش أي حاجة بتحصل
            // والزرار بيبان كأنه مابيعملش حاجة. دلوقتي النتيجة بتظهر تحت الصف.
            if (path != null && writableDir(path)) scope.launch {
                val ok = runCatching { withContext(Dispatchers.IO) { node.setInbox(path) } }.isSuccess
                locMsg = if (ok) t("locChanged") else t("locFailed")
            } else locMsg = t("locFailed")
        }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {

        // ===== عام =====
        item {
            SettingSection(g, t("general")) {
                SettingRow(
                    g, t("theme"),
                    control = {
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            listOf("system" to "themeSystem", "light" to "themeLight", "dark" to "themeDark")
                                .forEach { (v, key) ->
                                    if (themePref == v) Chip(g, t(key))
                                    else Chip(g, t(key), onClick = { setTheme(v) })
                                }
                        }
                    }
                )
                SettingDivider(g)
                SettingRow(g, t("font"), control = { Chip(g, "Inter · Noto") })
                SettingDivider(g)
                Box {
                    SettingRow(
                        g, t("language"),
                        control = { Chip(g, Strings.names[lang] ?: lang, onClick = { langMenu = true }) }
                    )
                    DropdownMenu(expanded = langMenu, onDismissRequest = { langMenu = false }) {
                        Strings.langs.forEach { l ->
                            DropdownMenuItem(
                                text = { Text(Strings.names[l] ?: l) },
                                onClick = { setLang(l); langMenu = false }
                            )
                        }
                    }
                }
                SettingDivider(g)
                SettingRow(
                    g, t("motion"),
                    control = {
                        Switch(checked = motion, onCheckedChange = { v -> motion = v; Prefs.setMotion(ctx, v) })
                    }
                )
            }
        }

        // ===== استلام =====
        item {
            SettingSection(g, t("receive")) {
                SettingRow(g, t("downloadLoc"), control = { Chip(g, t("downloadFolderFriendly")) })
                SettingDivider(g)
                SettingRow(g, t("setInbox"), control = { ActionButton(g, t("browse")) { picker.launch(null) } })
                if (locMsg.isNotEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(locMsg, color = g.mute, fontSize = 12.sp)
                    }
                }
                SettingDivider(g)
                SettingRow(
                    g, t("lsRecv"), subtitle = t("lsRecvHint"),
                    control = {
                        Switch(
                            checked = lsRecv,
                            onCheckedChange = { v ->
                                lsRecv = v
                                Prefs.setAcceptLocalSend(ctx, v)
                                // النواة اللي شغالة دلوقتي، مش التفضيلات بس: التبديل
                                // بيسري على طول من غير إعادة تشغيل التطبيق.
                                runCatching { NodeHolder.handle?.setAcceptLocalsend(v) }
                            }
                        )
                    }
                )
                SettingDivider(g)
                Box {
                    SettingRow(
                        g, t("pin"),
                        onClick = { pinDialog = true },
                        control = {
                            Chip(
                                g,
                                if (pinDigest.isNullOrEmpty()) t("off") else "••••"
                            )
                        }
                    )
                    if (pinDialog) {
                        AlertDialog(
                            onDismissRequest = { pinDialog = false },
                            title = { Text(t("pin")) },
                            text = {
                                Column {
                                    androidx.compose.material3.OutlinedTextField(
                                        value = pinDraft,
                                        onValueChange = { v -> pinDraft = v.filter { it.isDigit() }.take(6) },
                                        singleLine = true,
                                        label = { Text("PIN") },
                                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                            keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
                                        )
                                    )
                                    if (!pinDigest.isNullOrEmpty()) {
                                        Spacer(Modifier.height(10.dp))
                                        ActionButton(g, t("remove")) {
                                            Prefs.setPinVerifier(ctx, null); pinDigest = null
                                            NodeHolder.handle?.setPinDigest(null); pinDialog = false
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                ActionButton(g, t("save"), pinDraft.length >= 4) {
                                    val d = pinDigestOf(pinDraft)
                                    Prefs.setPinVerifier(ctx, d)
                                    NodeHolder.handle?.setPinDigest(d)
                                    pinDigest = d
                                    pinDialog = false
                                }
                            },
                            dismissButton = {
                                ActionButton(g, t("cancel")) { pinDialog = false }
                            }
                        )
                    }
                }
                SettingDivider(g)
                SettingDivider(g)
                SettingRow(
                    g, t("quickShare"),
                    onClick = if (quickShare) ({
                        runCatching {
                            ctx.startActivity(
                                Intent("com.google.android.gms.RECEIVE_NEARBY")
                                    .setType("*/*")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                        Unit
                    }) else null,
                    control = { Chip(g, if (quickShare) t("available") else t("unavailable")) }
                )
                SettingDivider(g)
                SettingRow(
                    g, t("recvBgTitle"), subtitle = t("recvBgHint"),
                    control = {
                        Switch(
                            checked = receiveBg,
                            onCheckedChange = { v ->
                                receiveBg = v
                                Prefs.setReceiveBg(ctx, v)
                                // المستخدم شاف الحالة بنفسه: نمسح ملاحظة وقف النظام
                                Prefs.setReceiveStoppedBySystem(ctx, false)
                                // مفيش طلب إذن هنا ولا في أي مكان تاني: الإذن
                                // بيتفتح من إعدادات النظام بس.
                                Unit
                            }
                        )
                    }
                )
                if (Prefs.receiveStoppedBySystem(ctx)) {
                    Text(
                        t("recvStoppedBySystem"),
                        color = g.rose,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                }
                SettingDivider(g)
                // اختياري بالكامل: بيوسّع عمر الاستقبال في الخلفية، ومفيش إذن بيتطلب.
                SettingRow(
                    g, t("batteryTitle"), subtitle = t("batteryHint"),
                    control = {
                        if (batteryExempt) Chip(g, t("batteryAllowed"))
                        else ActionButton(g, t("batteryOpen")) { openBatterySettings(ctx) }
                    }
                )
                // سطر دايم: الطلبات والتطبيق مقفول محتاجة إشعارات مفتوحة من النظام،
                // والتطبيق مش بيطلبها بنفسه. الزرار بيوصل لصفحة إشعارات التطبيق.
                Text(
                    t("qsNotifyOff"),
                    color = if (notifAllowed) g.mute else g.rose,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 4.dp)
                )
                TextButton(
                    onClick = { openNotificationSettings(ctx) },
                    modifier = Modifier.padding(horizontal = 2.dp)
                ) { Text(t("openNotifSettings"), fontSize = 12.5.sp) }
                // Quick Share اتشال من الواجهة كلها بقرار Amr (مؤقتًا): مفيش
                // مفتاح ولا صف ولا إشارة ليه. الكود فاضل في الشجرة نايم
                // (QuickShareBle / QuickShareMdns / QuickShareBrowser / p0)
                // ومش بيتنادى من أي مكان في الواجهة.
                SettingDivider(g)
                WifiDirectPeers(g, lang, WifiDirectLink.peers, WifiDirectLink.busyAddress) { addr ->
                    WifiDirectLink.connect(addr)
                }
            }
        }

        // ===== أرسل =====
        item {
            SettingSection(g, t("sendSection")) {
                // «المشاركة عبر رابط أولًا» اتشالت: سلوك المشاركة الحالي مقبول زي ما هو،
                // ومفيش مفتاح بيدّعي وظيفة مش موجودة

                SettingRow(
                    g, t("hideDevice"), subtitle = hideNote,
                    control = {
                        Switch(
                            checked = hideDevice,
                            onCheckedChange = { v ->
                                hideDevice = v
                                Prefs.setHideDevice(ctx, v)
                                scope.launch {
                                    // النواة ممكن تكون ماتت: أي استثناء بيتحوّل لسطر،
                                    // وعمره ما بيطلع من الكوروتين ويقفل التركيب
                                    val r = runCatching {
                                        withContext(Dispatchers.IO) { node.setHidden(v) }
                                    }
                                    hideNote = if (r.isSuccess) "" else t("failed")
                                }
                            }
                        )
                    }
                )
            }
        }

        // ===== شبكة الاتصال =====
        item {
            SettingSection(g, t("network")) {
                SettingRow(g, t("connectionType"), control = { Chip(g, "Wi-Fi") })
                SettingDivider(g)
                Box {
                    SettingRow(
                        g, t("userName"),
                        onClick = { aliasDraft = alias; aliasDialog = true },
                        control = { Chip(g, alias) }
                    )
                    if (aliasDialog) {
                        AlertDialog(
                            onDismissRequest = { aliasDialog = false },
                            title = { Text(t("deviceName")) },
                            text = {
                                androidx.compose.material3.OutlinedTextField(
                                    value = aliasDraft,
                                    onValueChange = { aliasDraft = it.take(32) },
                                    singleLine = true,
                                    label = { Text(t("deviceName")) }
                                )
                            },
                            confirmButton = {
                                ActionButton(g, t("save"), aliasDraft.isNotBlank()) {
                                    val v = aliasDraft.trim()
                                    Prefs.setAlias(ctx, v)
                                    scope.launch {
                                        withContext(Dispatchers.IO) { runCatching { node.setAlias(v) } }
                                    }
                                    setAliasUi(v)
                                    aliasDialog = false
                                }
                            },
                            dismissButton = {
                                ActionButton(g, t("cancel")) { aliasDialog = false }
                            }
                        )
                    }
                }
                SettingDivider(g)
                SettingRow(g, t("deviceType"), control = { Chip(g, t("phone")) })
                SettingDivider(g)
                Box {
                    SettingRow(
                        g, t("port"),
                        onClick = { portDraft = port; portMsg = ""; portDialog = true },
                        control = { Chip(g, port) }
                    )
                    if (portDialog) {
                        AlertDialog(
                            onDismissRequest = { portDialog = false },
                            title = { Text(t("port")) },
                            text = {
                                Column {
                                    androidx.compose.material3.OutlinedTextField(
                                        value = portDraft,
                                        onValueChange = { v -> portDraft = v.filter { it.isDigit() }.take(5) },
                                        singleLine = true,
                                        label = { Text(t("port")) },
                                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                                        )
                                    )
                                    if (activeTransfers) {
                                        Spacer(Modifier.height(8.dp))
                                        Text(t("portBusyTransfer"), color = g.mute, fontSize = 12.sp)
                                    }
                                    if (portMsg.isNotEmpty()) {
                                        Spacer(Modifier.height(8.dp))
                                        Text(portMsg, color = g.mute, fontSize = 12.sp)
                                    }
                                }
                            },
                            confirmButton = {
                                ActionButton(g, t("save"), !activeTransfers) {
                                    when (val check = validatePort(portDraft, port.toIntOrNull() ?: 53317)) {
                                        is PortCheck.Ok -> {
                                            val r = NodeHolder.applyPort(ctx, check.port, activeTransfers)
                                            // الهاندل الحيّ اتغيّر في الحالتين: النجاح بيفتح
                                            // نود جديد، والفشل بيسيب القديم مقفول. من غير
                                            // النداء ده الواجهة بتفضل ماسكة نود ميّت.
                                            onNodeChanged()
                                            when (r) {
                                                is PortApply.Applied -> {
                                                    port = check.port.toString(); portDialog = false
                                                }
                                                // الرجوع للقديم فشل كمان: المحرّك واقف،
                                                // ورسالة «المنفذ مشغول» هتكون كدبة هنا.
                                                is PortApply.Failed -> portMsg = t("portNodeStopped")
                                                // السبب الحقيقي بيوصل للمستخدم، مش «فشل» وبس
                                                is PortApply.Blocked ->
                                                    portMsg = if (r.reason == "transfer-running") t("portBusyTransfer")
                                                    else t("portFailed") + " · " + r.reason
                                                is PortApply.Reverted -> portMsg = t("portFailed") + " · " + r.error
                                                else -> portMsg = t("portFailed")
                                            }
                                        }
                                        PortCheck.Unchanged -> portDialog = false
                                        else -> portMsg = t("portInvalid")
                                    }
                                }
                            },
                            dismissButton = {
                                ActionButton(g, t("cancel")) { portDialog = false }
                            }
                        )
                    }
                }
                SettingDivider(g)
                SettingRow(g, t("status"), control = { Chip(g, t("running")) })
                SettingDivider(g)
                SettingRow(g, t("discoveryTimeout"), control = { Chip(g, n("500") + " " + t("ms")) })
                SettingDivider(g)
                SettingRow(g, t("address"), control = { Chip(g, ips.ifBlank { "—" }) })
            }
        }

        // ===== أخرى =====
        item {
            SettingSection(g, t("other")) {
                SettingRow(
                    g, t("diagnostics"),
                    control = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // النسخ بياخد نفس النص المعروض بالحرف — واحد لواحد.
                            if (showDiag && diag.isNotEmpty()) {
                                CopyIconButton(g, t("copy")) { setClipboard(ctx, diag) }
                            }
                            ActionButton(g, if (showDiag) t("hide") else t("show")) {
                                showDiag = !showDiag
                                if (showDiag) scope.launch {
                                    diag = withContext(Dispatchers.IO) { prettyJson(node.diagnosticsJson()) }
                                }
                            }
                        }
                    }
                )
                if (showDiag) {
                    Spacer(Modifier.height(4.dp))
                    Text(diag, color = g.mute, fontSize = 11.sp)
                }
                SettingDivider(g)
                SettingRow(
                    g, t("supportDev"),
                    control = { ActionButton(g, t("support")) { showSupport = true } }
                )
                SettingDivider(g)
                SettingRow(
                    g, t("family").substringBefore("·").trim(),
                    control = {
                        Image(
                            painter = painterResource(R.drawable.ic_brand),
                            contentDescription = null,
                            modifier = Modifier.size(26.dp).clip(RoundedCornerShape(8.dp))
                        )
                    }
                )
            }
        }

        // ===== التحديثات =====
        item {
            SettingSection(g, t("updates")) {
                SettingRow(g, t("currentVersion"), control = { Chip(g, cur) })
                SettingDivider(g)
                SettingRow(
                    g, t("update"),
                    subtitle = if (updMsg.isNotEmpty()) updMsg else null,
                    control = {
                        ActionButton(
                            g,
                            when {
                                busy -> t("checking")
                                UpdateState.running -> t("downloading")
                                UpdateState.phase == UpdateState.Phase.READY -> t("install")
                                else -> t("update")
                            },
                            !busy && !UpdateState.running && !sideBuild
                        ) { oneUpdateFlow() }
                    }
                )
                SettingDivider(g)
                SettingRow(
                    g, t("autoCheck"),
                    control = {
                        Switch(
                            checked = auto,
                            onCheckedChange = { v -> auto = v; UpdPrefs.setAuto(ctx, v) }
                        )
                    }
                )
                if (UpdateState.running && updPct != null) {
                    SettingDivider(g)
                    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        LinearProgressIndicator(
                            progress = { (updPct ?: 0) / 100f },
                            modifier = Modifier.fillMaxWidth(),
                            color = g.cyan,
                            trackColor = g.line
                        )
                    }
                }
                SettingDivider(g)
                Box {
                    SettingRow(
                        g, t("updSource"),
                        onClick = { repoDraft = repo; repoDialog = true },
                        control = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    Updater.repoOf(repo), color = g.ink.copy(alpha = 0.86f),
                                    fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 132.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                // السهم الحقيقي (‹ في العربي، › في الإنجليزي) — مش نص escape بيترندر حرفيًا
                                Text(if (rtl) "‹" else "›", color = g.mute, fontSize = 16.sp)
                            }
                        }
                    )
                    if (repoDialog) {
                        AlertDialog(
                            onDismissRequest = { repoDialog = false },
                            title = { Text(t("updSource")) },
                            text = {
                                Column {
                                    androidx.compose.material3.OutlinedTextField(
                                        value = repoDraft,
                                        onValueChange = { repoDraft = it.trim() },
                                        singleLine = true,
                                        label = { Text("GitHub") }
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(t("updSourceNote"), color = g.mute, fontSize = 12.sp)
                                }
                            },
                            confirmButton = {
                                ActionButton(g, t("save"), repoDraft.isNotBlank()) {
                                    val v = if (repoDraft.contains("github.com")) repoDraft
                                    else "https://github.com/" + repoDraft.trim('/')
                                    UpdPrefs.setRepo(ctx, v)
                                    repo = v
                                    repoDialog = false
                                    updMsg = ""
                                    updPct = null
                                }
                            },
                            dismissButton = {
                                ActionButton(g, t("cancel")) { repoDialog = false }
                            }
                        )
                    }
                }
                SettingDivider(g)
                SettingRow(
                    g, t("developer"),
                    control = {
                        ActionButton(g, "GitHub") {
                            runCatching {
                                ctx.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(repo)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    }
                )
            }
        }

        item { Spacer(Modifier.height(6.dp)) }
    }

    if (showSupport) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { showSupport = false }) {
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.White.copy(alpha = if (g.dark) 0.145f else 0.90f),
                                Color.White.copy(alpha = if (g.dark) 0.055f else 0.66f),
                                Color.White.copy(alpha = if (g.dark) 0.095f else 0.78f)
                            )
                        )
                    )
                    .border(
                        1.dp,
                        Brush.linearGradient(
                            listOf(
                                Color.White.copy(alpha = if (g.dark) 0.34f else 0.95f),
                                Color.White.copy(alpha = if (g.dark) 0.08f else 0.35f),
                                Color.White.copy(alpha = if (g.dark) 0.22f else 0.70f)
                            )
                        ),
                        RoundedCornerShape(28.dp)
                    )
                    .padding(12.dp)
            ) {
                // البطاقة أصل داخل المشروع، وبتتقري من assets عشان تفضل بنفس بكسلاتها بالظبط
                val bmp = remember {
                    runCatching {
                        ctx.assets.open("support_card.png").use { android.graphics.BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                }
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    )
                }
            }
        }
    }
}

/**
 * هل Quick Share موجود على الجهاز؟
 *
 * الفحص القديم كان بيسأل عن `com.google.android.gms.SHARE_NEARBY` بـ
 * MATCH_DEFAULT_ONLY، وده بيرجّع فاضي على أندرويد 14 (Galaxy A52s) رغم إن
 * Quick Share موجود وشغال على الجهاز. MATCH_DEFAULT_ONLY بيستبعد أي نشاط من
 * غير CATEGORY_DEFAULT، وجوجل بقت بتعرض Quick Share من غير الفئة دي.
 *
 * ثلاث إشارات، كلها من سلوك النظام مش من اسم مخترع:
 *  ١) نفس الـintent القديم بفلاجات ٠ (من غير شرط CATEGORY_DEFAULT).
 *  ٢) نفس الـintent بـMATCH_DEFAULT_ONLY، للأجهزة القديمة اللي كان الفحص شغال عليها.
 *  ٣) هدف مشاركة من حزمة خدمات جوجل نفسها: لو GMS بتسجّل نشاط مشاركة، يبقى
 *     Nearby/Quick Share جزء منها على الجهاز ده.
 *
 * النتيجة الخام بتتسجل في اللوج (tag `InfinityQS`) عشان لو التلاتة رجعوا فاضي
 * نبقى عارفين بالظبط إيه اللي شفناه على الجهاز ده، بدل التخمين.
 */
fun quickSharePresent(ctx: Context): Boolean {
    val pm = ctx.packageManager
    val action = Intent("com.google.android.gms.SHARE_NEARBY")
    val relaxed = runCatching { pm.queryIntentActivities(action, 0) }.getOrDefault(emptyList())
    val defaultOnly = runCatching {
        pm.queryIntentActivities(action, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
    }.getOrDefault(emptyList())
    val gmsShareTarget = runCatching {
        pm.queryIntentActivities(Intent(Intent.ACTION_SEND).apply { type = "image/*" }, 0)
            .any { it.activityInfo?.packageName == "com.google.android.gms" }
    }.getOrDefault(false)
    val present = relaxed.isNotEmpty() || defaultOnly.isNotEmpty() || gmsShareTarget
    android.util.Log.i(
        "InfinityQS",
        "quickShare present=$present relaxed=${relaxed.size} defaultOnly=${defaultOnly.size} " +
            "gmsShareTarget=$gmsShareTarget",
    )
    return present
}
