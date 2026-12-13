package app.continuum.share

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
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
import org.json.JSONObject
import uniffi.continuum_share_ffi.NodeHandle
import uniffi.continuum_share_ffi.ProgressListener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
/* الخط: Compose بيرسم بخط النظام. خطوط آبل (SF Pro / SF Arabic) مش بتتوزع مع التطبيق
   لأسباب ترخيص، فمش بنحطها في الـAPK؛ على أجهزة أندرويد الخط هو خط النظام (Roboto /
   Noto Naskh Arabic للعربي)، وده أقرب حاجة متاحة على المنصة. */
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    private val shared = mutableStateListOf<SharedItem>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        TransferService.start(this)
        handleShare(intent)
        setContent { App(shared) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (uri != null) shared.add(SharedItem.UriItem(uri))
                else if (!text.isNullOrBlank()) shared.add(SharedItem.TextItem(text))
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                uris?.forEach { shared.add(SharedItem.UriItem(it)) }
            }
        }
    }
}

sealed class SharedItem {
    data class UriItem(val uri: Uri) : SharedItem()
    data class TextItem(val text: String) : SharedItem()
}

data class Job(
    val id: Long, val name: String, var status: String,
    var progress: Float? = null, var detail: String = ""
)

// ---- Amr's layered frosted-glass palette (dark + light) ----
class Glass(
    val dark: Boolean, val bg: List<Color>, val panel: Color, val panelStrong: Color,
    val ink: Color, val mute: Color, val line: Color,
    val teal: Color, val violet: Color, val cyan: Color, val rose: Color, val ok: Color
)

/* غرفة أحادية اللون: أسود فحمي في الليلي وفضي راقي في النهاري.
   الفخامة من الزجاج والتدرّج والضوء — الألوان بقت لمسات صغيرة بس. */
fun glass(dark: Boolean) = if (dark) Glass(
    true,
    listOf(Color(0xFF0C0E12), Color(0xFF08090C), Color(0xFF050608), Color(0xFF0B0D11)),
    Color.White.copy(alpha = 0.065f), Color.White.copy(alpha = 0.115f),
    Color(0xFFF2F5FA), Color.White.copy(alpha = 0.70f), Color.White.copy(alpha = 0.16f),
    Color(0xFF2DD4BF), Color(0xFFA78BFA), Color(0xFF38BDF8), Color(0xFFF9A8D4), Color(0xFF34D399)
) else Glass(
    false,
    listOf(Color(0xFFFAFBFC), Color(0xFFF1F3F7), Color(0xFFE7EBF1), Color(0xFFF7F9FC)),
    Color.White.copy(alpha = 0.62f), Color.White.copy(alpha = 0.86f),
    Color(0xFF08101D), Color(0xFF12202F).copy(alpha = 0.80f), Color(0xFF08101D).copy(alpha = 0.14f),
    Color(0xFF0D9488), Color(0xFF7C3AED), Color(0xFF0284C7), Color(0xFFDB2777), Color(0xFF059669)
)

/* ---------- الحركة: spring فيزيائي، دخول متتابع، رد فعل لمس، واحترام تقليل الحركة ---------- */
val LocalMotion = androidx.compose.runtime.staticCompositionLocalOf { true }

class CardSeq { private var n = 0; fun next(): Int { val i = n; n++; return i } }
val LocalSeq = androidx.compose.runtime.compositionLocalOf { CardSeq() }

@Composable
fun pressScale(): Pair<MutableInteractionSource, Modifier> {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val on = LocalMotion.current
    val sc by animateFloatAsState(
        targetValue = if (down && on) 0.972f else 1f,
        animationSpec = spring(dampingRatio = 0.42f, stiffness = 780f), label = "press"
    )
    return src to Modifier.graphicsLayer { scaleX = sc; scaleY = sc }
}

@Composable
fun enterModifier(index: Int): Modifier {
    val on = LocalMotion.current
    var shown by remember { mutableStateOf(!on) }
    LaunchedEffect(Unit) { if (on) { delay(30L + index * 46L); shown = true } }
    val a by animateFloatAsState(if (shown) 1f else 0f, spring(dampingRatio = 0.9f, stiffness = 460f), label = "enter-a")
    val ty by animateFloatAsState(if (shown) 0f else 20f, spring(dampingRatio = 0.82f, stiffness = 380f), label = "enter-y")
    return Modifier.graphicsLayer { alpha = a; translationY = ty }
}

@Composable
fun GlassCard(g: Glass, modifier: Modifier = Modifier, tint: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    val seq = LocalSeq.current
    val idx = remember { seq.next() }
    val motion = LocalMotion.current
    val enter = enterModifier(idx)
    val tr = rememberInfiniteTransition(label = "sheen")
    val sweep by tr.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(11000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "sheen-x"
    )
    Box(
        modifier.then(enter)
            .shadow(10.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.14f), spotColor = g.cyan.copy(alpha = 0.04f))
            .clip(shape)
            .background(
                Brush.linearGradient(
                    if (tint != null) listOf(
                        tint.copy(alpha = if (g.dark) 0.10f else 0.07f),
                        g.panel,
                        g.panelStrong.copy(alpha = 0.55f)
                    ) else listOf(g.panelStrong.copy(alpha = 0.72f), g.panel)
                )
            )
            .border(1.dp, Brush.linearGradient(listOf(
                Color.White.copy(alpha = if (g.dark) 0.22f else 0.45f),
                g.cyan.copy(alpha = if (g.dark) 0.16f else 0.10f),
                g.violet.copy(alpha = if (g.dark) 0.18f else 0.08f)
            )), shape)
    ) {
        if (motion) {
            val x = -420f + 1100f * sweep
            Box(
                Modifier.matchParentSize().background(
                    Brush.linearGradient(
                        listOf(Color.Transparent, Color.White.copy(alpha = if (g.dark) 0.055f else 0.34f), Color.Transparent),
                        start = Offset(x, -80f), end = Offset(x + 260f, 520f)
                    )
                )
            )
        }
        Column(Modifier.padding(16.dp), content = content)
    }
}

@Composable
fun LiquidBackdrop(g: Glass, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val motionEnabled = remember {
        android.provider.Settings.Global.getFloat(
            ctx.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) > 0f
    }
    val motion = rememberInfiniteTransition(label = "liquid-backdrop")
    val animatedPhase by motion.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(22000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ), label = "liquid-phase"
    )
    val phase = if (motionEnabled) animatedPhase else 0.4f
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        drawRect(Brush.linearGradient(colors = g.bg, start = Offset(0f, 0f), end = Offset(w * 0.28f, h)))
        // هالة علوية خفيفة جداً
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color.White.copy(alpha = if (g.dark) 0.05f else 0.75f), Color.Transparent),
                center = Offset(w * 0.78f, -h * 0.12f), radius = w * 0.95f
            ),
            radius = w * 0.95f, center = Offset(w * 0.78f, -h * 0.12f)
        )
        // شعاع ضوء واحد هادي، بيتحرك بالكاد عشان الزجاج يلقط انعكاس
        val beamY = h * (0.16f + 0.03f * phase)
        drawLine(
            brush = Brush.linearGradient(
                listOf(Color.Transparent, Color.White.copy(alpha = if (g.dark) 0.09f else 0.5f), Color.Transparent),
                start = Offset(0f, beamY), end = Offset(w, beamY + h * 0.2f)
            ),
            start = Offset(-w * 0.25f, beamY), end = Offset(w * 1.25f, beamY + h * 0.2f),
            strokeWidth = 2.4f
        )
    }
}

@Composable
fun App(shared: MutableList<SharedItem>) {
    val ctx = LocalContext.current
    var themePref by remember { mutableStateOf(Prefs.theme(ctx)) }
    var lang by remember { mutableStateOf(Prefs.lang(ctx)) }
    val dark = when (themePref) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val g = glass(dark)
    fun t(key: String) = Strings.t(lang, key)

    var node by remember { mutableStateOf<NodeHandle?>(null) }
    var nodeError by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try { node = withContext(Dispatchers.IO) { NodeHolder.init(ctx) } }
        catch (e: Exception) { nodeError = e.message ?: "core failed" }
    }

    CompositionLocalProvider(LocalLayoutDirection provides if (lang == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
        MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(g.bg))) {
                LiquidBackdrop(g)
                val n = node
                if (n == null) {
                    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                        Image(painterResource(R.drawable.app_icon), null, Modifier.size(96.dp))
                        Spacer(Modifier.height(16.dp))
                        if (nodeError.isEmpty()) CircularProgressIndicator(color = g.cyan)
                        else Text(nodeError, color = g.rose)
                    }
                } else {
                            val anim = android.provider.Settings.Global.getFloat(
                        ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
                    ) > 0f
                    androidx.compose.runtime.CompositionLocalProvider(LocalMotion provides anim) {
                        Main(
                            g, n, shared, lang, { lang = it; Prefs.setLang(ctx, it) },
                            themePref, { themePref = it; Prefs.setTheme(ctx, it) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun Main(
    g: Glass, node: NodeHandle, shared: MutableList<SharedItem>,
    lang: String, setLang: (String) -> Unit,
    themePref: String, setTheme: (String) -> Unit
) {
    val ctx = LocalContext.current
    fun t(key: String) = Strings.t(lang, key)
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(0) }
    var devices by remember { mutableStateOf<List<Device>>(emptyList()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var jobs by remember { mutableStateOf<List<Job>>(emptyList()) }
    var sas by remember { mutableStateOf<JSONObject?>(null) }
    var alias by remember { mutableStateOf(runCatching { node.alias() }.getOrDefault("")) }

    val selected = devices.firstOrNull { it.deviceId == selectedId }
        ?: devices.firstOrNull { it.paired && it.presence == "online-nearby" }
        ?: devices.firstOrNull { it.sendTarget != null }

    fun addJob(name: String): Job {
        val job = Job(System.nanoTime(), name, "running")
        jobs = listOf(job) + jobs
        return job
    }
    fun updateJob(job: Job) { jobs = jobs.map { if (it.id == job.id) job.copy() else it } }

    // Poll devices + SAS so presence and pairing stay live.
    LaunchedEffect(Unit) {
        while (true) {
            runCatching {
                val list = withContext(Dispatchers.IO) { parseDevices(node.devicesJson()) }
                devices = list
                val s = withContext(Dispatchers.IO) { node.pairingSasJson() }
                sas = if (s.isBlank() || s == "null") null else JSONObject(s)
            }
            delay(3000)
        }
    }

    fun refresh() {
        scope.launch {
            status = t("searching")
            runCatching {
                val r = withContext(Dispatchers.IO) { JSONObject(node.refreshJson(2500uL)) }
                r.optJSONArray("devices")?.let { devices = parseDevices(it.toString()) }
                status = ""
            }.onFailure { status = it.message ?: "" }
        }
    }

    /** Send staged files/text to the selected device via the real core. */
    fun sendItems(items: List<SendItem>) {
        val dev = selected
        if (dev == null || dev.sendTarget == null) { status = t("chooseDevice"); return }
        val target = dev.sendTarget!!
        items.forEach { item ->
            val job = addJob(item.name)
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        when {
                            target.startsWith("ls:") -> {
                                val ep = target.removePrefix("ls:")
                                if (item is SendItem.Text) node.localsendSendText(ep, item.text)
                                else node.localsendSendFile(ep, (item as SendItem.FileItem).file.absolutePath)
                            }
                            item is SendItem.Text ->
                                if (item.clipboard) node.sendClipboard(target, item.text)
                                else node.sendText(target, item.text)
                            item is SendItem.FileItem && item.folder -> {
                                node.sendFolderProgress(target, item.file.absolutePath,
                                    object : ProgressListener {
                                        override fun onProgress(json: String) {
                                            val o = JSONObject(json)
                                            val total = o.optLong("totalBytes")
                                            job.progress = if (total > 0)
                                                o.optLong("sentBytes").toFloat() / total else null
                                            job.detail = o.optString("relativePath")
                                            scope.launch { updateJob(job) }
                                        }
                                    })
                            }
                            item is SendItem.FileItem && item.clipboardImage ->
                                node.sendClipboardFile(target, item.file.absolutePath, item.mime)
                            item is SendItem.FileItem ->
                                node.sendFile(target, item.file.absolutePath, if (item.image) "image" else "file")
                        }
                    }
                    job.status = "done"; job.progress = 1f
                } catch (e: Exception) {
                    job.status = "error"; job.detail = e.message ?: ""
                }
                updateJob(job)
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        // Floating identity header: a layered glass surface shared across all tabs.
        GlassCard(g, Modifier.fillMaxWidth(), g.teal) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(54.dp).clip(RoundedCornerShape(18.dp))
                        .background(Brush.linearGradient(listOf(g.cyan.copy(alpha = .22f), g.violet.copy(alpha = .20f))))
                        .border(1.dp, Color.White.copy(alpha = .20f), RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Image(painterResource(R.drawable.app_icon), null, Modifier.size(43.dp))
                }
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f)) {
                    Text(alias.ifEmpty { t("thisDevice") }, color = g.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t("receivingOn"), color = g.mute, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(5.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(g.ok))
                        Spacer(Modifier.width(6.dp))
                        Text(if (devices.any { it.presence == "online-nearby" }) t("nearbyOnline") else t("thisDevice"),
                            color = g.mute, fontSize = 10.sp)
                    }
                }
                IconButton(onClick = { refresh() }) {
                    Box(Modifier.size(38.dp).clip(CircleShape).background(g.panelStrong)
                        .border(1.dp, Color.White.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
                        Text("↻", color = g.cyan, fontSize = 22.sp)
                    }
                }
            }
        }
        if (status.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(status, color = g.mute, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
        }

        Box(Modifier.weight(1f).padding(top = 10.dp)) {
            val seq = remember(tab) { CardSeq() }
            AnimatedContent(targetState = tab, label = "workspace-tab", transitionSpec = {
                (androidx.compose.animation.slideInVertically(
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 360f), initialOffsetY = { it / 14 }
                ) + androidx.compose.animation.fadeIn(tween(190))) togetherWith
                    (androidx.compose.animation.slideOutVertically(tween(170)) { -it / 20 } + androidx.compose.animation.fadeOut(tween(130)))
            }) { activeTab ->
                androidx.compose.runtime.CompositionLocalProvider(LocalSeq provides seq) {
                when (activeTab) {
                    0 -> SendTab(g, lang, devices, selected, { selectedId = it }, shared, ::sendItems, jobs)
                    1 -> ReceiveTab(g, lang, node)
                    2 -> DevicesTab(g, lang, node, devices, selected, { selectedId = it }, sas, ::refresh) { status = it }
                    else -> SettingsTab(g, lang, setLang, themePref, setTheme, node, alias) { alias = it }
                }
                }
            }
        }

        // Floating glass bottom nav
        Row(
            Modifier.fillMaxWidth().padding(bottom = 18.dp, top = 8.dp)
                .shadow(12.dp, RoundedCornerShape(28.dp), clip = false, ambientColor = Color.Black.copy(alpha = 0.14f))
                .clip(RoundedCornerShape(28.dp))
                .background(Brush.linearGradient(listOf(g.panelStrong, g.panel, g.panelStrong)))
                .border(1.dp, Brush.linearGradient(listOf(Color.White.copy(alpha = 0.22f), g.cyan.copy(alpha = 0.10f), g.violet.copy(alpha = 0.16f))), RoundedCornerShape(28.dp))
                .padding(6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            listOf("send" to "⇪", "receive" to "⇩", "devices" to "◉", "settings" to "⚙")
                .forEachIndexed { i, (key, icon) ->
                    val on = tab == i
                    val navTint by animateColorAsState(
                        targetValue = if (on) g.cyan.copy(alpha = if (g.dark) 0.22f else 0.16f) else Color.Transparent,
                        animationSpec = spring(dampingRatio = 0.62f, stiffness = 520f), label = "nav-glass-$i"
                    )
                    val (navSrc, navPress) = pressScale()
                    Column(
                        Modifier.weight(1f).then(navPress).clip(RoundedCornerShape(22.dp))
                            .background(navTint)
                            .clickable(interactionSource = navSrc, indication = null) { tab = i }.padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(icon, color = if (on) g.cyan else g.mute, fontSize = 18.sp)
                        Text(t(key), color = if (on) g.ink else g.mute, fontSize = 12.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
                    }
                }
        }
    }
}

sealed class SendItem(val name: String) {
    class FileItem(
        val file: File, val image: Boolean = false, val folder: Boolean = false,
        val clipboardImage: Boolean = false, val mime: String = "application/octet-stream"
    ) : SendItem(file.name)
    class Text(val text: String, val clipboard: Boolean = false) :
        SendItem(text.take(40))
}

fun presenceText(lang: String, d: Device): String {
    fun t(k: String) = Strings.t(lang, k)
    val base = when (d.presence) {
        "online-nearby" -> t("nearbyOnline")
        "online-remote" -> t("remoteOnline")
        "nearby-unpaired" -> t("nearbyUnpaired")
        else -> t("offline")
    }
    val seen = d.lastSeen
    if (d.presence == "offline-last-seen" && seen != null) {
        val diff = (System.currentTimeMillis() / 1000 - seen).coerceAtLeast(0)
        val rel = when {
            diff < 90 -> t("now")
            diff < 3600 -> String.format(t("minutesAgo"), diff / 60)
            diff < 86400 -> String.format(t("hoursAgo"), diff / 3600)
            else -> String.format(t("daysAgo"), diff / 86400)
        }
        return "$base · ${t("lastSeen")} $rel"
    }
    return base
}

@Composable
fun DeviceRow(g: Glass, lang: String, d: Device, selected: Boolean, onClick: () -> Unit, trailing: @Composable () -> Unit = {}) {
    val dot = when (d.presence) {
        "online-nearby" -> g.ok; "online-remote" -> g.cyan
        "nearby-unpaired" -> g.rose; else -> g.mute
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(if (selected) g.cyan.copy(alpha = 0.16f) else g.panel)
            .clickable { onClick() }.padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(11.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(d.alias, color = g.ink, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(presenceText(lang, d) + (d.endpoint?.let { " · $it" } ?: ""),
                color = g.mute, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (d.paired) Text(Strings.t(lang, "paired"), color = g.teal, fontSize = 12.sp)
        else if (d.localsend) Text("LocalSend", color = g.violet, fontSize = 12.sp)
        trailing()
    }
}

@Composable
fun SendTab(
    g: Glass, lang: String, devices: List<Device>, selected: Device?,
    onSelect: (String) -> Unit, shared: MutableList<SharedItem>,
    sendItems: (List<SendItem>) -> Unit, jobs: List<Job>
) {
    fun t(k: String) = Strings.t(lang, k)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var slot by remember { mutableStateOf(0) }
    var text by remember { mutableStateOf("") }
    var clipText by remember { mutableStateOf<String?>(null) }
    var clipImage by remember { mutableStateOf<Uri?>(null) }
    var pickedImages by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var note by remember { mutableStateOf("") }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris -> pickedImages = uris }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.map { SendItem.FileItem(stageUri(ctx, it), image = mimeOf(ctx, it).startsWith("image/")) }
            }
            sendItems(items)
        }
    }
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) scope.launch {
            val staged = withContext(Dispatchers.IO) { stageTree(ctx, uri) }
            sendItems(listOf(SendItem.FileItem(staged, folder = true)))
        }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                Text(t("sendTo"), color = g.mute, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                if (devices.isEmpty()) {
                    Text(t("noDevices"), color = g.mute, fontSize = 13.sp)
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        items(devices) { d ->
                            val active = selected?.deviceId == d.deviceId
                            Column(
                                Modifier.widthIn(min = 112.dp, max = 150.dp)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(if (active) g.cyan.copy(alpha = 0.17f) else g.panel)
                                    .border(
                                        1.dp,
                                        if (active) g.cyan.copy(alpha = 0.65f) else g.line,
                                        RoundedCornerShape(20.dp)
                                    )
                                    .clickable { onSelect(d.deviceId) }
                                    .padding(horizontal = 13.dp, vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    d.alias.ifBlank { d.deviceId.take(8) },
                                    color = g.ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(5.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(6.dp).clip(CircleShape).background(
                                        if (d.presence == "online-nearby" || d.presence == "online-remote") g.ok else g.mute
                                    ))
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        if (d.presence == "online-nearby" || d.presence == "online-remote") t("nearbyOnline") else t("offline"),
                                        color = g.mute, fontSize = 10.sp, maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (shared.isNotEmpty()) item {
            GlassCard(g, Modifier.fillMaxWidth(), g.rose) {
                Text(t("sharedPending") + " (${shared.size})", color = g.ink, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                shared.forEach { s ->
                    Text(
                        when (s) {
                            is SharedItem.TextItem -> s.text.take(80)
                            is SharedItem.UriItem -> displayName(ctx, s.uri)
                        }, color = g.mute, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = {
                        val items = shared.toList(); shared.clear()
                        scope.launch {
                            val send = withContext(Dispatchers.IO) {
                                items.map { s ->
                                    when (s) {
                                        is SharedItem.TextItem -> SendItem.Text(s.text)
                                        is SharedItem.UriItem -> SendItem.FileItem(
                                            stageUri(ctx, s.uri),
                                            image = mimeOf(ctx, s.uri).startsWith("image/")
                                        )
                                    }
                                }
                            }
                            sendItems(send)
                        }
                    }) { Text(t("sendSelected")) }
                    OutlinedButton(onClick = { shared.clear() }) { Text(t("clear")) }
                }
            }
        }
        item {
            // Four slots, each with its own tint
            val slots = listOf(
                Triple("images", "🖼", g.teal), Triple("files", "🗂", g.violet),
                Triple("clipboard", "📋", g.cyan), Triple("text", "✎", g.rose)
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                slots.forEachIndexed { i, (key, icon, tint) ->
                    val (sSrc, sPress) = pressScale()
                    Column(
                        Modifier.weight(1f).then(sPress).clip(RoundedCornerShape(22.dp))
                            .background(tint.copy(alpha = if (slot == i) 0.26f else 0.11f))
                            .clickable(interactionSource = sSrc, indication = null) { slot = i }.padding(vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(icon, fontSize = 20.sp)
                        Text(t(key), color = g.ink, fontSize = 13.sp,
                            fontWeight = if (slot == i) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
        }
        item {
            when (slot) {
                0 -> GlassCard(g, Modifier.fillMaxWidth(), g.teal) {
                    Button(onClick = { imagePicker.launch("image/*") }, Modifier.fillMaxWidth()) {
                        Text(t("pickImages"))
                    }
                    if (pickedImages.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(pickedImages) { uri ->
                                val bmp = remember(uri) { thumb(ctx, uri) }
                                if (bmp != null) Image(
                                    bmp.asImageBitmap(), null,
                                    Modifier.size(84.dp).clip(RoundedCornerShape(16.dp)),
                                    contentScale = ContentScale.Crop
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {
                            val uris = pickedImages; pickedImages = emptyList()
                            scope.launch {
                                val items = withContext(Dispatchers.IO) {
                                    uris.map { SendItem.FileItem(stageUri(ctx, it), image = true) }
                                }
                                sendItems(items)
                            }
                        }, Modifier.fillMaxWidth()) {
                            Text("${t("sendSelected")} (${pickedImages.size})")
                        }
                    }
                }
                1 -> GlassCard(g, Modifier.fillMaxWidth(), g.violet) {
                    Button(onClick = { filePicker.launch("*/*") }, Modifier.fillMaxWidth()) {
                        Text(t("pickFiles"))
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = { folderPicker.launch(null) }, Modifier.fillMaxWidth()) {
                        Text(t("pickFolder"))
                    }
                }
                2 -> GlassCard(g, Modifier.fillMaxWidth(), g.cyan) {
                    Button(onClick = {
                        clipImage = clipboardImageUri(ctx)
                        clipText = if (clipImage == null) clipboardText(ctx) else null
                        if (clipImage == null && clipText == null) note = t("clipEmpty") else note = ""
                    }, Modifier.fillMaxWidth()) { Text(t("paste")) }
                    clipImage?.let { uri ->
                        Spacer(Modifier.height(12.dp))
                        val bmp = remember(uri) { thumb(ctx, uri, 640) }
                        if (bmp != null) Image(
                            bmp.asImageBitmap(), null,
                            Modifier.fillMaxWidth().height(200.dp).clip(RoundedCornerShape(18.dp)),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = {
                            scope.launch {
                                val staged = withContext(Dispatchers.IO) { stageUri(ctx, uri) }
                                sendItems(listOf(SendItem.FileItem(
                                    staged, image = true, clipboardImage = true, mime = mimeOf(ctx, uri)
                                )))
                            }
                        }, Modifier.fillMaxWidth()) { Text(t("send")) }
                    }
                    clipText?.let { txt ->
                        Spacer(Modifier.height(12.dp))
                        Text(txt, color = g.ink, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { sendItems(listOf(SendItem.Text(txt, clipboard = true))) }) {
                                Text(t("send"))
                            }
                            OutlinedButton(onClick = { setClipboard(ctx, txt); note = t("copied") }) {
                                Text(t("copy"))
                            }
                        }
                    }
                }
                else -> GlassCard(g, Modifier.fillMaxWidth(), g.rose) {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        placeholder = { Text(t("writeText")) },
                        modifier = Modifier.fillMaxWidth().height(110.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = {
                            if (text.isNotBlank()) { sendItems(listOf(SendItem.Text(text))); text = "" }
                        }) { Text(t("send")) }
                        OutlinedButton(onClick = {
                            if (text.isNotBlank()) { setClipboard(ctx, text); note = t("copied") }
                        }) { Text(t("copy")) }
                    }
                }
            }
            if (note.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(note, color = g.mute, fontSize = 13.sp)
            }
        }
        if (jobs.isNotEmpty()) item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                Text(t("jobs"), color = g.ink, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                jobs.take(12).forEach { job ->
                    Column(Modifier.padding(vertical = 5.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(job.name, color = g.ink, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(
                                when (job.status) {
                                    "done" -> "✓ " + t("done")
                                    "error" -> "✗ " + t("failed")
                                    else -> t("sending")
                                },
                                color = when (job.status) {
                                    "done" -> g.ok; "error" -> g.rose; else -> g.cyan
                                }, fontSize = 13.sp
                            )
                        }
                        if (job.status == "running") {
                            Spacer(Modifier.height(4.dp))
                            val p = job.progress
                            if (p != null) LinearProgressIndicator(
                                progress = { p }, modifier = Modifier.fillMaxWidth(),
                                color = g.cyan, trackColor = g.line
                            ) else LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(), color = g.cyan, trackColor = g.line
                            )
                        }
                        if (job.detail.isNotEmpty())
                            Text(job.detail, color = g.mute, fontSize = 12.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(4.dp)) }
    }
}

@Composable
fun ReceiveTab(g: Glass, lang: String, node: NodeHandle) {
    fun t(k: String) = Strings.t(lang, k)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    var inboxPath by remember { mutableStateOf("") }
    var webdrop by remember { mutableStateOf<JSONObject?>(null) }
    var note by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        while (true) {
            runCatching {
                inboxPath = withContext(Dispatchers.IO) { node.inboxPath() }
                files = withContext(Dispatchers.IO) {
                    File(inboxPath).walkTopDown().filter { it.isFile }
                        .sortedByDescending { it.lastModified() }.take(100).toList()
                }
                val st = withContext(Dispatchers.IO) { node.webdropStatusJson() }
                webdrop = if (st.isBlank() || st == "null") null else JSONObject(st)
            }
            delay(3000)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.cyan) {
                Text(t("webdrop"), color = g.ink, fontWeight = FontWeight.Bold)
                Text(t("webdropDesc"), color = g.mute, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                val wd = webdrop
                if (wd == null) {
                    Button(onClick = {
                        scope.launch {
                            runCatching {
                                val info = withContext(Dispatchers.IO) { node.webdropStart(900uL) }
                                webdrop = JSONObject(info)
                            }.onFailure { note = it.message ?: "" }
                        }
                    }, Modifier.fillMaxWidth()) { Text(t("start")) }
                } else {
                    val bmp = remember(wd.toString()) { qrBitmap(wd.optString("qr_svg").ifEmpty { wd.optString("qrSvg") }) }
                    if (bmp != null) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Image(bmp.asImageBitmap(), null,
                            Modifier.size(220.dp).clip(RoundedCornerShape(18.dp)))
                    }
                    val urls = wd.optJSONArray("urls")
                    if (urls != null) for (i in 0 until urls.length()) {
                        val url = urls.optString(i)
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(url, color = g.cyan, fontSize = 12.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            TextButton(onClick = { setClipboard(ctx, url); note = t("copied") }) {
                                Text(t("copy"))
                            }
                        }
                    }
                    val exp = wd.optLong("expires_at_unix").takeIf { it > 0 }
                        ?: wd.optLong("expiresAtUnix")
                    if (exp > 0) Text(
                        t("expires") + ": " + fmtStamp(exp * 1000, lang, "HH:mm"),
                        color = g.mute, fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { node.webdropStop() }
                            webdrop = null
                        }
                    }, Modifier.fillMaxWidth()) { Text(t("stop")) }
                }
                if (note.isNotEmpty()) Text(note, color = g.mute, fontSize = 13.sp)
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                Text(t("inbox"), color = g.ink, fontWeight = FontWeight.Bold)
                Text(inboxPath, color = g.mute, fontSize = 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                if (files.isEmpty()) Text(t("inboxEmpty"), color = g.mute)
                files.forEach { file ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        val bmp = if (isImageName(file.name)) remember(file.path) { thumbFile(file, 160) } else null
                        if (bmp != null) Image(
                            bmp.asImageBitmap(), null,
                            Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.Crop
                        ) else Box(
                            Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(g.panelStrong),
                            contentAlignment = Alignment.Center
                        ) { Text("🗂") }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(file.name, color = g.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(fmtSize(file.length(), lang) + " · " + fmtStamp(file.lastModified(), lang, "dd/MM HH:mm"),
                                color = g.mute, fontSize = 12.sp)
                        }
                        TextButton(onClick = { runCatching { openFile(ctx, file) }
                            .onFailure { note = it.message ?: "" } }) { Text(t("open")) }
                        TextButton(onClick = { runCatching { shareFile(ctx, file) } }) { Text(t("share")) }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(4.dp)) }
    }
}

@Composable
fun DevicesTab(
    g: Glass, lang: String, node: NodeHandle, devices: List<Device>,
    selected: Device?, onSelect: (String) -> Unit, sas: JSONObject?,
    refresh: () -> Unit, setStatus: (String) -> Unit
) {
    fun t(k: String) = Strings.t(lang, k)
    val scope = rememberCoroutineScope()
    var pairTarget by remember { mutableStateOf<Device?>(null) }
    var pairCodeInput by remember { mutableStateOf("") }
    var myCode by remember { mutableStateOf<String?>(null) }
    var ip by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(t("devices"), color = g.ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Button(onClick = refresh) { Text("↻ " + t("refresh")) }
                }
                Spacer(Modifier.height(10.dp))
                if (devices.isEmpty()) Text(t("noDevices"), color = g.mute)
                devices.forEach { d ->
                    DeviceRow(g, lang, d, selected?.deviceId == d.deviceId, { onSelect(d.deviceId) }) {
                        if (!d.paired && d.endpoint != null && !d.localsend) {
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = { pairTarget = d; pairCodeInput = "" }) { Text(t("pair")) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.teal) {
                Text(t("myPairCode"), color = g.ink, fontWeight = FontWeight.Bold)
                val code = myCode
                if (code != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(code, color = g.teal, fontSize = 40.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = 8.sp, modifier = Modifier.fillMaxWidth(),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
                sas?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(t("sas") + ": " + it.optString("sasCode") +
                        " (" + it.optString("peerAlias") + ")", color = g.cyan)
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = {
                        val c = String.format("%06d", Random.nextInt(0, 1000000))
                        myCode = c
                        scope.launch { withContext(Dispatchers.IO) { node.setPairCode(c) } }
                    }) { Text(t("genCode")) }
                    if (code != null) OutlinedButton(onClick = {
                        myCode = null
                        scope.launch { withContext(Dispatchers.IO) { node.setPairCode(null) } }
                    }) { Text(t("stopCode")) }
                }
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.violet) {
                Text(t("addByIp"), color = g.ink, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = ip, onValueChange = { ip = it },
                        placeholder = { Text("192.168.1.20") },
                        modifier = Modifier.weight(1f), singleLine = true
                    )
                    Button(onClick = {
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) { node.addPeer(ip.trim(), null) }
                                refresh()
                            }.onFailure { note = it.message ?: "" }
                        }
                    }) { Text(t("add")) }
                }
                if (note.isNotEmpty()) Text(note, color = g.rose, fontSize = 13.sp)
            }
        }
        item { Spacer(Modifier.height(4.dp)) }
    }

    pairTarget?.let { d ->
        AlertDialog(
            onDismissRequest = { pairTarget = null },
            title = { Text(t("pair") + " · " + d.alias) },
            text = {
                Column {
                    Text(t("enterCode"))
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = pairCodeInput, onValueChange = { pairCodeInput = it },
                        label = { Text(t("pairCode")) }, singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val ep = d.endpoint ?: return@Button
                    val code = pairCodeInput.trim()
                    pairTarget = null
                    scope.launch {
                        runCatching {
                            val r = withContext(Dispatchers.IO) { JSONObject(node.pair(ep, code)) }
                            setStatus(t("pairedOk") + " · " + t("sas") + ": " + r.optString("sasCode"))
                            refresh()
                        }.onFailure { setStatus(it.message ?: t("failed")) }
                    }
                }) { Text(t("pair")) }
            },
            dismissButton = {
                TextButton(onClick = { pairTarget = null }) { Text(t("clear")) }
            }
        )
    }
}

@Composable
fun SettingsTab(
    g: Glass, lang: String, setLang: (String) -> Unit,
    themePref: String, setTheme: (String) -> Unit,
    node: NodeHandle, alias: String, setAliasUi: (String) -> Unit
) {
    fun t(k: String) = Strings.t(lang, k)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var nameInput by remember(alias) { mutableStateOf(alias) }
    var inbox by remember { mutableStateOf(runCatching { node.inboxPath() }.getOrDefault("")) }
    var acceptLs by remember { mutableStateOf(runCatching { node.acceptLocalsend() }.getOrDefault(true)) }
    var diag by remember { mutableStateOf("") }
    var showDiag by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var langMenu by remember { mutableStateOf(false) }
    // ---- قسم التحديثات (محلي على الجهاز) ----
    var updCur by remember { mutableStateOf("") }
    var updMsg by remember { mutableStateOf("") }
    var updOk by remember { mutableStateOf(false) }
    var updAsset by remember { mutableStateOf("") }
    var updUrl by remember { mutableStateOf("") }
    var updRepo by remember { mutableStateOf(UpdPrefs.repo(ctx)) }
    var updAuto by remember { mutableStateOf(UpdPrefs.auto(ctx)) }
    var updBusy by remember { mutableStateOf(false) }
    fun doCheck(silent: Boolean) {
        if (updBusy) return
        updBusy = true
        if (!silent) updMsg = t("checking")
        scope.launch {
            val r = withContext(Dispatchers.IO) { Updater.check(updRepo, updCur) }
            when (r) {
                is Updater.Result.Found -> { updMsg = t("updFound") + ": " + r.tag; updAsset = r.name; updUrl = r.url; updOk = true }
                Updater.Result.None -> { updMsg = t("updNone"); updOk = false }
                Updater.Result.UpToDate -> { updMsg = t("updCurrent"); updOk = true }
                is Updater.Result.Failed -> { updMsg = if (silent) "" else t("updFailed"); updOk = false }
            }
            updBusy = false
        }
    }
    LaunchedEffect(Unit) {
        updCur = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }.getOrDefault("")
        if (UpdPrefs.auto(ctx)) doCheck(true)
    }

    val locPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val path = treeUriToPath(uri)
            if (path == null || !writableDir(path)) {
                note = t("locFailed")
            } else scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) { node.setInbox(path) }
                    Prefs.setInbox(ctx, path); inbox = path; note = t("locChanged")
                }.onFailure { note = it.message ?: t("locFailed") }
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                Text(t("theme"), color = g.ink, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("system" to "themeSystem", "light" to "themeLight", "dark" to "themeDark")
                        .forEach { (v, key) ->
                            FilterChip(
                                selected = themePref == v, onClick = { setTheme(v) },
                                label = { Text(t(key)) }
                            )
                        }
                }
                Spacer(Modifier.height(16.dp))
                Text(t("language"), color = g.ink, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Box {
                    OutlinedButton(onClick = { langMenu = true }) {
                        Text(Strings.names[lang] ?: lang)
                    }
                    DropdownMenu(expanded = langMenu, onDismissRequest = { langMenu = false }) {
                        Strings.langs.forEach { l ->
                            DropdownMenuItem(
                                text = { Text(Strings.names[l] ?: l) },
                                onClick = { setLang(l); langMenu = false }
                            )
                        }
                    }
                }
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.teal) {
                Text(t("deviceName"), color = g.ink, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = nameInput, onValueChange = { nameInput = it },
                        modifier = Modifier.weight(1f), singleLine = true
                    )
                    Button(onClick = {
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) { node.setAlias(nameInput.trim()) }
                                Prefs.setAlias(ctx, nameInput.trim())
                                setAliasUi(nameInput.trim()); note = t("nameSaved")
                            }.onFailure { note = it.message ?: "" }
                        }
                    }) { Text(t("save")) }
                }
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.violet) {
                Text(t("downloadLoc"), color = g.ink, fontWeight = FontWeight.Bold)
                Text(inbox, color = g.mute, fontSize = 12.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { locPicker.launch(null) }) { Text(t("pickLoc")) }
                    OutlinedButton(onClick = {
                        val def = NodeHolder.defaultInbox(ctx).absolutePath
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) { node.setInbox(def) }
                                Prefs.setInbox(ctx, null); inbox = def; note = t("locChanged")
                            }.onFailure { note = it.message ?: "" }
                        }
                    }) { Text(t("resetLoc")) }
                }
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.cyan) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t("localsend"), color = g.ink, fontWeight = FontWeight.Bold)
                        Text(t("localsendDesc"), color = g.mute, fontSize = 12.sp)
                    }
                    Switch(checked = acceptLs, onCheckedChange = { v ->
                        acceptLs = v
                        Prefs.setAcceptLocalSend(ctx, v)
                        scope.launch { withContext(Dispatchers.IO) { node.setAcceptLocalsend(v) } }
                    })
                }
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(t("diagnostics"), color = g.ink, fontWeight = FontWeight.Bold)
                    TextButton(onClick = {
                        showDiag = !showDiag
                        if (showDiag) scope.launch {
                            diag = withContext(Dispatchers.IO) {
                                prettyJson(node.diagnosticsJson()) + "\n\n" +
                                    prettyJson(node.identityJson())
                            }
                        }
                    }) { Text(if (showDiag) "−" else "+") }
                }
                if (showDiag) Text(diag, color = g.mute, fontSize = 11.sp)
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.rose) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.app_icon), null,
                        Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)))
                    Spacer(Modifier.width(12.dp))
                    Text(t("family"), color = g.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text(t("familyText"), color = g.mute)
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth(), g.cyan) {
                Text(t("updates"), color = g.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(t("updatesDesc"), color = g.mute, fontSize = 12.5.sp)
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(t("currentVersion"), color = g.mute, fontSize = 13.sp)
                    Text(updCur, color = g.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                if (updMsg.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(updMsg, color = if (updOk) g.ok else g.mute, fontSize = 13.sp)
                }
                if (updAsset.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(updAsset, color = g.mute, fontSize = 12.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = {
                            scope.launch {
                                updMsg = t("downloading")
                                val res = runCatching {
                                    withContext(Dispatchers.IO) {
                                        val f = File(ctx.cacheDir, "update.apk")
                                        Updater.download(updUrl, f)
                                        Updater.install(ctx, f)
                                    }
                                }
                                val err = res.getOrNull()
                                if (err != null) { updMsg = err; updOk = false }
                            }
                        }) { Text(t("installUpdate")) }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Button(onClick = { doCheck(false) }, enabled = !updBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (updBusy) t("checking") else t("checkUpdate"))
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t("autoCheck"), color = g.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(t("autoCheckDesc"), color = g.mute, fontSize = 11.5.sp)
                    }
                    Switch(checked = updAuto, onCheckedChange = { v ->
                        updAuto = v; UpdPrefs.setAuto(ctx, v)
                        if (v) doCheck(true)
                    })
                }
                Spacer(Modifier.height(12.dp))
                Text(t("updSource"), color = g.mute, fontSize = 12.5.sp)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = updRepo, onValueChange = { updRepo = it; UpdPrefs.setRepo(ctx, it) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true
                )
                Spacer(Modifier.height(4.dp))
                Text(t("updSourceNote"), color = g.mute, fontSize = 11.5.sp)
            }
        }
        if (note.isNotEmpty()) item { Text(note, color = g.cyan) }
        item { Spacer(Modifier.height(4.dp)) }
    }
}
