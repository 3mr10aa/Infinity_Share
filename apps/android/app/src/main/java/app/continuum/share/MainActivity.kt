@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package app.continuum.share

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.toArgb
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
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

/** تمويه حقيقي لما وراء نافذة التطبيق، لو النظام بيدعمه ومفعّل. لو لأ، بنرجع لزجاجنا الداخلي. */
object RealWindowBlur {
    // حالة Compose عشان الواجهة تتفاعل لو النظام شغّل/قفل التمويه والنافذة مفتوحة
    var on by mutableStateOf(false)
}

/** نصف قطر تمويه النافذة (أندرويد ١٢+). ثابت — مش بيتغيّر مع دورة حياة الشاشة. */
private const val WINDOW_BLUR_RADIUS = 64

class MainActivity : ComponentActivity() {
    private val shared = mutableStateListOf<SharedItem>()
    // بيتغيّر كل مرة نرجع للمقدمة، فالخلفية بتقرا ورق الحائط من جديد
    private val wallpaperTick = androidx.compose.runtime.mutableIntStateOf(0)

    /** آخر نصف قطر تمويه اتظبط على النافذة — بنكتب بس لما يتغيّر فعلًا. */
    private var appliedBlurRadius = -1

    /** تمويه النظام ورا النافذة: بيشتغل بس لو الـcompositor مفعّله، ومفيش أي التقاط شاشة. */
    private fun applyWindowBlur(enabled: Boolean) {
        runCatching {
            // الفرق الوحيد بين الحالتين هو نصف القطر. خلفية النافذة بتتظبط مرة واحدة في
            // onCreate ومش بتتلمس هنا: إعادة كتابة الـbackground هنا كانت بتخلي النظام
            // يعيد رسم خلفية النافذة في نفس اللحظة اللي النظام بيلغي/يرجّع فيها التمويه
            // (يعني عند الخروج والدخول)، فبتبان لمحة معتمة بدل الزجاج.
            val radius = if (enabled) WINDOW_BLUR_RADIUS else 0
            if (radius != appliedBlurRadius) {
                appliedBlurRadius = radius
                window.setBackgroundBlurRadius(radius)
            }
            RealWindowBlur.on = enabled
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // الشرطين شفافين وفوقهم المحتوى (زي واتساب). مفيش hide هنا: الإخفاء الكامل
        // هو اللي كان بيسيب فراغ فوق على سامسونج. لون الأيقونات بيتظبط من Compose
        // حسب ثيم التطبيق (فاتح/غامق).
    }

    override fun onResume() {
        super.onResume()
        runCatching {
            window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
        }
        // لو النود مات (إغلاق ذاتي أو الخدمة اتقتلت) نرجّعه: الاستقبال يبقى شغال
        if (NodeHolder.handle == null) TransferService.start(this)
        // بحث تلقائي عن الأجهزة طول ما إحنا في المقدمة (مفيش حاجة بتشتغل في الخلفية)
        DiscoveryLoop.start()
        // كل ميزة ورا toggle: أي استثناء هنا بيتحوّل لصمت — عمره ما بيقفل التطبيق
        // (ميزة بتقفل التطبيق أسوأ من ميزة مش موجودة)
        // المحرك الواحد بيشغّل كل لهجات Quick Share: السجل، البلوتوث، المستقبل، والبحث
        runCatching { ShareEngine.start(this) }
        runCatching { WifiDirectLink.start(this, NodeHolder.handle) }
        // المفضلة: بتتقري من التفضيلات مرة كل دخول عشان النجمة تبان صح
        Favorites.load(this)
        // سجل التحويلات: بيتحمّل من التخزين عشان يفضل بعد قفل التطبيق
        TransferLog.load(this)
        // ورق الحائط بيتغيّر من بره التطبيق — بنقراه تاني كل مرة نرجع للمقدمة
        wallpaperTick.intValue++
    }

    /**
     * خلفية النافذة وقت الخروج: النافذة شفافة عشان ورق الحائط، فلقطة «التطبيقات
     * الأخيرة» كانت بتطلع من غير خلفية والكروت طايرة. بنرسم القاعدة الصلبة (نفس
     * تدرّج الثيم) لحظة الخروج بس، وبنرجّعها شفافة في onResume — الشكل جوه
     * التطبيق مابيتغيّرش.
     */
    private fun snapshotBase() {
        runCatching {
            val pref = Prefs.theme(this)
            val night = (resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            val dark = when (pref) { "dark" -> true; "light" -> false; else -> night }
            val cols = glass(dark).bg.map { it.toArgb() }.toIntArray()
            window.setBackgroundDrawable(
                android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, cols
                )
            )
        }
    }

    override fun onPause() {
        super.onPause()
        snapshotBase()
        DiscoveryLoop.stop()
        // الخلفية بتخفّض وضع البلوتوث بس. الإعلان والمستقبل بيفضلوا شغالين طول ما
        // المفتاح مفتوح — الاختفاء في الخلفية هو نفسه العَرَض اللي بنصلحه.
        runCatching { ShareEngine.setForeground(false) }
        runCatching { WifiDirectLink.stop() }
    }

    /**
     * بعد ما المستخدم يوافق على الصلاحية، التفعيل بيبدأ على طول — مش محتاج يدوس
     * على المفتاح تاني. (٩ = البلوتوث، ١٠ = Wi-Fi Direct)
     *
     * التوقيع `Array<String>` مش `Array<out String>`: `ComponentActivity` هنا
     * بيورّث الدالة من `android.app.Activity` بتوقيع `Array<String>`، فـ`out`
     * بتخلّي الـoverride «overrides nothing» وبتكسر النداء لـsuper.
     */
    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 9 || requestCode == 10) {
            // بعد الموافقة بنكزّ المحرك فورًا بدل ما نستنى التكة الجاية
            runCatching { ShareEngine.refresh() }
            runCatching { WifiDirectLink.start(this, NodeHolder.handle) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // edge-to-edge: الخلفية بترسم لحد حواف الشاشة الفيزيائية، والمحتوى بس هو اللي بياخد الـinsets
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // نفس نتيجة enableEdgeToEdge بالـAPIs القديمة: الشرطين شفافين والمحتوى بيمتد تحتهما
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        // النافذة نفسها من غير أي خلفية: مفيش لون ولا صورة من عندنا ورا المحتوى
        window.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
        )
        // تمويه محتوى النظام اللي ورا النافذة (أندرويد 12+ وبس لو النظام بيدعمه).
        // مفيش أي التقاط شاشة ولا صلاحية زيادة: ده compositor بتاع النظام.
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching {
                val wm = getSystemService(android.view.WindowManager::class.java)
                if (wm != null) {
                    applyWindowBlur(wm.isCrossWindowBlurEnabled)
                    // النظام ممكن يغيّر الحالة والنافذة مفتوحة (توفير بطاقة، إعدادات المطوّر)
                    wm.addCrossWindowBlurEnabledListener { enabled -> applyWindowBlur(enabled) }
                }
            }
        }
        // الشريطين شفافين وبيترسموا فوق الخلفية المموّهة، والمحتوى بياخد مساحته من الـinsets
        WindowCompat.getInsetsController(window, window.decorView).apply {
            show(WindowInsetsCompat.Type.systemBars())
        }
        // النوتش/الكَت أوت: المحتوى يمتد لحواف الشاشة في كل الاتجاهات، والحشو بيتحسب في Compose
        window.attributes = window.attributes.apply {
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        TransferService.start(this)
        // إغلاق ذاتي بعد دقيقة سكون (مفيش نقل + التطبيق مش في المقدمة)
        IdleShutdown.install(application)
        handleShare(intent)
        setContent { App(shared, wallpaperTick.intValue) }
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
    var progress: Float? = null, var detail: String = "",
    val startedAt: Long = System.currentTimeMillis(), var endedAt: Long = 0L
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

val SEND_CARD_IDS = listOf("target", "shared", "compose", "options", "jobs")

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


/** سحب لأي سطح مش زجاجي (زي صف الخانات): بيتبع الإيد وبيرجع مكانه، والترتيب بيتحسب عند السيب. */
@Composable
fun Modifier.dragToSlot(onEnd: (Float) -> Unit): Modifier {
    val motion = LocalMotion.current
    val off = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val sc = rememberCoroutineScope()
    return this
        .graphicsLayer { translationX = off.value.x; translationY = off.value.y }
        .pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDrag = { change, delta ->
                    change.consume()
                    sc.launch {
                        off.snapTo(
                            Offset(
                                (off.value.x + delta.x) * 0.8f,
                                (off.value.y + delta.y).coerceIn(-1200f, 1200f)
                            )
                        )
                    }
                },
                onDragEnd = {
                    val dy = off.value.y
                    sc.launch { if (motion) off.animateTo(Offset.Zero, spring(dampingRatio = 0.42f, stiffness = 260f)) else off.snapTo(Offset.Zero) }
                    onEnd(dy)
                },
                onDragCancel = { sc.launch { off.snapTo(Offset.Zero) } }
            )
        }
}

@Composable
fun enterModifier(index: Int): Modifier {
    val on = LocalMotion.current
    var shown by remember { mutableStateOf(!on) }
    LaunchedEffect(Unit) { if (on) { delay(18L + minOf(index, 4) * 22L); shown = true } }
    val a by animateFloatAsState(if (shown) 1f else 0f, spring(dampingRatio = 0.9f, stiffness = 460f), label = "enter-a")
    val ty by animateFloatAsState(if (shown) 0f else 20f, spring(dampingRatio = 0.82f, stiffness = 380f), label = "enter-y")
    return Modifier.graphicsLayer { alpha = a; translationY = ty }
}

/* ---------- سطح زجاج حيّ: ضوء بيتحرك ببطء، والألواح بتنكسر عليه ---------- */
val LocalLightPhase = androidx.compose.runtime.compositionLocalOf { 0f }

fun androidx.compose.ui.graphics.drawscope.DrawScope.lightField(
    phase: Float, ox: Float, oy: Float, dark: Boolean
) {
    val w = size.width
    val h = size.height
    val span = maxOf(w, h)
    // هالتان ناعمتان بتتحرك ببطء في مساحة الشاشة
    val c1 = Offset(w * (0.12f + 0.52f * phase) - ox, h * (0.06f + 0.30f * phase) - oy)
    val r1 = span * 0.95f
    drawCircle(
        brush = Brush.radialGradient(
            listOf(Color.White.copy(alpha = if (dark) 0.085f else 0.85f), Color.Transparent),
            center = c1, radius = r1
        ),
        radius = r1, center = c1
    )
    val c2 = Offset(w * (0.88f - 0.42f * phase) - ox, h * (0.78f - 0.26f * phase) - oy)
    val r2 = span * 0.7f
    drawCircle(
        brush = Brush.radialGradient(
            listOf(Color.White.copy(alpha = if (dark) 0.045f else 0.55f), Color.Transparent),
            center = c2, radius = r2
        ),
        radius = r2, center = c2
    )
}

@Composable
fun SlotGlyph(kind: String, tint: Color, size: Dp = 20.dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.085f
        val cap = androidx.compose.ui.graphics.StrokeCap.Round
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(
            width = sw, cap = cap, join = androidx.compose.ui.graphics.StrokeJoin.Round
        )
        when (kind) {
            "text" -> {
                drawLine(tint, Offset(w * 0.26f, h * 0.74f), Offset(w * 0.72f, h * 0.26f), sw, cap)
                drawLine(tint, Offset(w * 0.22f, h * 0.80f), Offset(w * 0.40f, h * 0.74f), sw * 0.9f, cap)
            }
            "clipboard" -> {
                drawRoundRect(tint, topLeft = Offset(w * 0.22f, h * 0.18f),
                    size = androidx.compose.ui.geometry.Size(w * 0.56f, h * 0.68f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.10f), style = stroke)
                drawRoundRect(tint, topLeft = Offset(w * 0.36f, h * 0.08f),
                    size = androidx.compose.ui.geometry.Size(w * 0.28f, h * 0.14f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.05f), style = stroke)
            }
            "files" -> {
                val path = androidx.compose.ui.graphics.Path().apply {
                    moveTo(w * 0.16f, h * 0.30f)
                    lineTo(w * 0.44f, h * 0.30f)
                    lineTo(w * 0.53f, h * 0.41f)
                    lineTo(w * 0.84f, h * 0.41f)
                    lineTo(w * 0.84f, h * 0.82f)
                    lineTo(w * 0.16f, h * 0.82f)
                    close()
                }
                drawPath(path, tint, style = stroke)
            }
            else -> {
                drawRoundRect(tint, topLeft = Offset(w * 0.14f, h * 0.22f),
                    size = androidx.compose.ui.geometry.Size(w * 0.72f, h * 0.56f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.10f), style = stroke)
                drawCircle(tint, radius = w * 0.055f, center = Offset(w * 0.34f, h * 0.40f))
                drawLine(tint, Offset(w * 0.20f, h * 0.70f), Offset(w * 0.44f, h * 0.48f), sw, cap)
                drawLine(tint, Offset(w * 0.44f, h * 0.48f), Offset(w * 0.66f, h * 0.68f), sw, cap)
            }
        }
    }
}

/* أيقونة المسح: أربع زوايا + خط في النص، بنفس وزن باقي أيقونات التطبيق. */
@Composable
fun ScanGlyph(color: Color, dim: Dp = 20.dp) {
    Canvas(Modifier.size(dim)) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val arm = w * 0.36f
        val r = w * 0.10f
        val cap = androidx.compose.ui.graphics.StrokeCap.Round
        drawLine(color, Offset(r, r), Offset(r + arm, r), sw, cap)
        drawLine(color, Offset(r, r), Offset(r, r + arm), sw, cap)
        drawLine(color, Offset(w - r, r), Offset(w - r - arm, r), sw, cap)
        drawLine(color, Offset(w - r, r), Offset(w - r, r + arm), sw, cap)
        drawLine(color, Offset(r, h - r), Offset(r + arm, h - r), sw, cap)
        drawLine(color, Offset(r, h - r), Offset(r, h - r - arm), sw, cap)
        drawLine(color, Offset(w - r, h - r), Offset(w - r - arm, h - r), sw, cap)
        drawLine(color, Offset(w - r, h - r), Offset(w - r, h - r - arm), sw, cap)
        drawLine(color, Offset(w * 0.24f, h * 0.5f), Offset(w * 0.76f, h * 0.5f), sw, cap)
    }
}

/* زر المسح: بيقعد في طرف خانة الكتابة (trailingIcon) فبيبقى متماثل مع الخانة
   في المكانين اللي بنستخدمه فيهم، ومش زرار عايم ولا تبويب جديد. */
@Composable
fun ScanButton(g: Glass, onClick: () -> Unit) {
    val (src, press) = pressScale()
    Box(
        Modifier.then(press).clip(CircleShape)
            .clickable(interactionSource = src, indication = null) { onClick() }
            .padding(6.dp),
        contentAlignment = Alignment.Center
    ) { ScanGlyph(g.ink.copy(alpha = 0.85f)) }
}

/* سطر رسالة تحت خانة الكتابة: نص + زرار «افتح الإعدادات» لما الصلاحية مرفوضة. */
@Composable
fun ScanNote(
    g: Glass, text: String, bad: Boolean,
    settingsLabel: String = "", onSettings: (() -> Unit)? = null
) {
    if (text.isEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text, color = if (bad) g.rose else g.mute, fontSize = 12.sp,
            modifier = Modifier.weight(1f)
        )
        if (onSettings != null && settingsLabel.isNotEmpty()) {
            TextButton(onClick = onSettings) { Text(settingsLabel, fontSize = 12.sp) }
        }
    }
}

@Composable
fun GlassCard(g: Glass, modifier: Modifier = Modifier, tint: Color? = null, strong: Boolean = false, enter: Boolean = true, onDragEnd: ((Float) -> Unit)? = null, onMeasured: ((androidx.compose.ui.unit.IntSize) -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(28.dp)
    val seq = LocalSeq.current
    val idx = remember { seq.next() }
    val motion = LocalMotion.current
    // الصفوف اللي بتظهر مع السحب لازم تبان فورًا: مفيش أنيميشن دخول لبطاقات الإعدادات
    val enterMod = if (enter) enterModifier(idx) else Modifier
    val tr = rememberInfiniteTransition(label = "sheen")
    val sweep by tr.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(13000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "sheen-x"
    )
    val lightPhase = LocalLightPhase.current
    var pos by remember { mutableStateOf(Offset.Zero) }
    // سطح حيّ: البطاقة بتستجيب للمسة (ضغط خفيف + لمعة) من غير ما تاخد الضغطة من العناصر اللي جواها
    var touched by remember { mutableStateOf(false) }
    val pressK by animateFloatAsState(
        if (touched && motion) 0.995f else 1f,
        spring(dampingRatio = 0.55f, stiffness = 720f), label = "card-press"
    )
    val pressGlow by animateFloatAsState(
        if (touched && motion) 1f else 0f, tween(130), label = "card-glow"
    )
    // البطاقة بتتسحب بالإيد وبترجع تقف مكانها على اللوح لما تسيبها (سحب مرن + سناب)
    val dragOff = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val dragScope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    val lift by animateFloatAsState(
        if (dragging) 1.012f else 1f,
        spring(dampingRatio = 0.6f, stiffness = 420f), label = "card-lift"
    )
    Box(
        modifier.then(enterMod)
            .graphicsLayer {
                scaleX = pressK * lift; scaleY = pressK * lift
                translationX = dragOff.value.x
                translationY = dragOff.value.y
            }
            .pointerInput(Unit) {
                // السحب شغال حتى لو الحركة مقفولة؛ اللي بيتقلل هو الأنيميشن مش القدرة
                detectDragGesturesAfterLongPress(
                    onDragStart = { dragging = true },
                    onDrag = { change, delta ->
                        change.consume()
                        // مقاومة خفيفة عند الحدود: البطاقة بتمط قبل ما ترجع
                        val next = dragOff.value + delta
                        val limited = Offset(
                            (next.x * 0.8f).coerceIn(-120f, 120f),
                            next.y.coerceIn(-1200f, 1200f)
                        )
                        dragScope.launch { dragOff.snapTo(limited) }
                    },
                    onDragEnd = {
                        dragging = false
                        onDragEnd?.invoke(dragOff.value.y)
                        dragScope.launch {
                            if (motion) {
                                dragOff.animateTo(Offset.Zero, spring(dampingRatio = 0.42f, stiffness = 260f))
                            } else {
                                dragOff.snapTo(Offset.Zero)
                            }
                        }
                    },
                    onDragCancel = {
                        dragging = false
                        dragScope.launch {
                            if (motion) {
                                dragOff.animateTo(Offset.Zero, spring(dampingRatio = 0.6f, stiffness = 300f))
                            } else {
                                dragOff.snapTo(Offset.Zero)
                            }
                        }
                    }
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    touched = true
                    try {
                        waitForUpOrCancellation(pass = PointerEventPass.Initial)
                    } finally {
                        touched = false
                    }
                }
            }
            .onGloballyPositioned { co -> pos = co.positionInWindow(); onMeasured?.invoke(co.size) }
            .shadow(22.dp, shape, clip = false,
                ambientColor = Color.Black.copy(alpha = if (g.dark) 0.45f else 0.10f),
                spotColor = Color.Black.copy(alpha = if (g.dark) 0.30f else 0.06f))
            .clip(shape)
            // زجاج حقيقي: شفافية متدرجة رقيقة، مفيش تعبئة معتمة ومفيش لون
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = if (g.dark) 0.085f else 0.72f),
                        Color.White.copy(alpha = if (g.dark) 0.035f else 0.45f),
                        Color.White.copy(alpha = if (g.dark) 0.055f else 0.55f)
                    )
                )
            )
            // الحافة: انكسار ضوء رفيع مش خط
            .border(
                1.dp,
                Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = if (g.dark) 0.34f else 0.95f),
                        Color.White.copy(alpha = if (g.dark) 0.05f else 0.30f),
                        Color.White.copy(alpha = if (g.dark) 0.20f else 0.70f)
                    )
                ),
                shape
            )
    ) {
        // انكسار حقيقي: نسخة من الضوء اللي ورا اللوح، مموّهة ومزاحة شوية، مقصوصة على شكل اللوح
        Box(
            Modifier.matchParentSize().clip(shape)
                .blur(if (strong) 46.dp else 30.dp, androidx.compose.ui.draw.BlurredEdgeTreatment.Unbounded)
        ) {
            Canvas(Modifier.matchParentSize()) {
                val f = if (strong) 1.14f else 0.92f
                lightField(lightPhase, pos.x * f, pos.y * f, g.dark)
                if (strong) {
                    // لمعة إضافية على اللوح المميز عشان مايبقاش مسطّح
                    val w = size.width
                    val h = size.height
                    drawCircle(
                        brush = Brush.radialGradient(
                            listOf(Color.White.copy(alpha = if (g.dark) 0.07f else 0.5f), Color.Transparent),
                            center = Offset(w * 0.25f, h * 0.15f), radius = maxOf(w, h) * 0.7f
                        ),
                        radius = maxOf(w, h) * 0.7f, center = Offset(w * 0.25f, h * 0.15f)
                    )
                }
            }
        }
        if (motion) {
            // لمعة دائرية ناعمة بتتحرك — مش شريط بيعمل خط
            val cx = -260f + 1200f * sweep
            Box(
                Modifier.matchParentSize().background(
                    Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = if (g.dark) 0.055f else 0.45f),
                            Color.Transparent
                        ),
                        center = Offset(cx, -120f),
                        radius = 520f
                    )
                )
            )
        }
        if (pressGlow > 0.01f) {
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = 0.05f * pressGlow),
                            Color.Transparent
                        )
                    )
                )
            )
        }
        Column(Modifier.padding(18.dp), content = content)
    }
}

@Composable
fun LiquidBackdrop(g: Glass, wp: Wallpaper? = null, modifier: Modifier = Modifier) {
    // القاعدة بقت بلور ورق الحائط بدل الأسود المصمت
    WallpaperBackdrop(g, wp, modifier)
}

@Composable
fun App(shared: MutableList<SharedItem>, wallpaperTick: Int = 0) {
    val ctx = LocalContext.current
    var themePref by remember { mutableStateOf(Prefs.theme(ctx)) }
    var lang by remember { mutableStateOf(Prefs.lang(ctx)) }
    val dark = when (themePref) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val g = glass(dark)
    fun t(key: String) = Strings.t(lang, key)

    var node by remember { mutableStateOf<NodeHandle?>(null) }
    var nodeError by remember { mutableStateOf("") }
    // رقم المحاولة: تغييره بيعيد تشغيل الـLaunchedEffect تحت، فالزرار في شاشة
    // الانتظار بيحاول تاني من غير ما المستخدم يقفل التطبيق ويفتحه.
    var initAttempt by remember { mutableStateOf(0) }
    // ورق الحائط: بيتقرا أول مرة وكل مرة التطبيق يرجع للمقدمة
    val wp = rememberWallpaper(wallpaperTick)
    val view = androidx.compose.ui.platform.LocalView.current
    // لون أيقونات الشرطين يتبع ثيم التطبيق نفسه، مش ثيم النظام
    SideEffect {
        val w = (view.context as? android.app.Activity)?.window
        if (w != null) {
            WindowCompat.getInsetsController(w, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
    LaunchedEffect(initAttempt) {
        if (node != null) return@LaunchedEffect
        nodeError = ""
        try { node = withContext(Dispatchers.IO) { NodeHolder.init(ctx) } }
        catch (e: Exception) {
            // النص الخام (`v1=Address already in use (os error 98)`) عمره ما بيوصل
            // للشاشة: بيتكتب في اللوج كامل، والمستخدم بيقرا جملة واحدة مفهومة.
            android.util.Log.e("Infinity", "core init failed", e)
            nodeError = Strings.t(lang, "coreError")
        }
    }
    // استقبال الويب: بولينج واحد على مستوى التطبيق (مش جوه تبويب)، والجلسة بتكمّل
    // لوحدها بعد موت العملية لو المؤقّت ما خلصش.
    LaunchedEffect(node) {
        val n = node ?: return@LaunchedEffect
        WebDropState.resumeIfNeeded(ctx, n)
        while (true) {
            runCatching { WebDropState.refresh(ctx, n) }
            delay(3000)
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides if (lang == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
        // لوحة محايدة: فضي/فحمي بدل ألوان Material الافتراضية (البنفسجي والأزرق)
        val silver = if (dark) Color(0xFFE8EBF1) else Color(0xFF16202E)
        val onSilver = if (dark) Color(0xFF0B0D11) else Color(0xFFFFFFFF)
        val scheme = if (dark) darkColorScheme(
            primary = silver, onPrimary = onSilver, secondary = silver, onSecondary = onSilver,
            surface = Color(0xFF12141A), onSurface = g.ink,
            background = Color(0xFF08090C), onBackground = g.ink,
            surfaceVariant = Color(0xFF1A1D24), onSurfaceVariant = g.mute,
            outline = Color(0xFF3A3F49), primaryContainer = Color(0xFF23262D), onPrimaryContainer = g.ink
        ) else lightColorScheme(
            primary = silver, onPrimary = onSilver, secondary = silver, onSecondary = onSilver,
            surface = Color(0xFFF7F8FA), onSurface = g.ink,
            background = Color(0xFFF1F3F7), onBackground = g.ink,
            surfaceVariant = Color(0xFFEDEFF3), onSurfaceVariant = g.mute,
            outline = Color(0xFFC8CEDA), primaryContainer = Color(0xFFE9ECF1), onPrimaryContainer = g.ink
        )
        MaterialTheme(colorScheme = scheme) {
            val lightT = rememberInfiniteTransition(label = "living-light")
            val lightPhase by lightT.animateFloat(
                initialValue = 0f, targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(28000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                label = "living-light-phase"
            )
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.material3.LocalTextStyle provides
                    androidx.compose.material3.LocalTextStyle.current.copy(
                        fontFamily = appFont(lang),
                        // ظل خفيف تحت النص بدل طبقة تعتيم: النص يفضل مقروء على ورق فاتح
                        // والزجاج يفضل زجاج. الليلي: ظل أسود، النهاري: هالة بيضا تحت الحبر الغامق.
                        shadow = if (dark) androidx.compose.ui.graphics.Shadow(
                            color = Color.Black.copy(alpha = 0.45f),
                            offset = Offset(0f, 1.5f), blurRadius = 7f
                        ) else androidx.compose.ui.graphics.Shadow(
                            color = Color.White.copy(alpha = 0.85f),
                            offset = Offset(0f, 1.5f), blurRadius = 7f
                        )
                    ),
                LocalLightPhase provides lightPhase
            ) {
            // مفيش خلفية خاصة بالتطبيق: لو النظام بيعمل التمويه ورا النافذة، اللي بيبان
            // هو ورق الحائط الحقيقي والتطبيق طبقة شفافة فوقه. الجذر نفسه شفاف.
            Box(Modifier.fillMaxSize()) {
                // الطبقة الأساسية: سطح زجاج واحد (أسود ٤٠٪) تحت كل حاجة — أول عنصر في الجذر
                AppGlassLayer(g, wp)
                val n = node
                if (n == null) {
                    // شاشة الانتظار دي هي اللي كانت بتتحسب «أنيميشن الدخول»: كانت بترسم
                    // R.drawable.app_icon — الأيقونة القديمة (قرص أسود) — فوق الزجاج،
                    // فاللون الغالب على أول ثانية كان أسود مش زجاج.
                    // دلوقتي بترسم ic_brand: نفس العلامة على بلاطة زجاج فاتحة، زي أيقونة
                    // التطبيق الحالية بالظبط، ونفس اللي في الإعدادات.
                    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                        // البلاطة في ic_brand مستديرة بـ٧٨px من ٣٨٤ (= ٢٠dp عند ٩٦dp)،
                        // وأركان الملف سودا مصمتة — القص ده اللي بيمنع مربع أسود حوالين العلامة.
                        Image(
                            painterResource(R.drawable.ic_brand), null,
                            Modifier.size(96.dp).clip(RoundedCornerShape(20.dp))
                        )
                        Spacer(Modifier.height(16.dp))
                        if (nodeError.isEmpty()) {
                            CircularProgressIndicator(color = g.cyan)
                        } else {
                            // مخرج من الشاشة دي: من غير الزرار ده كانت شاشة مسدودة
                            // لو النواة ما قامتش، والمستخدم مش عنده غير إعادة تشغيل.
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(nodeError, color = g.rose)
                                Spacer(Modifier.height(12.dp))
                                ActionButton(g, t("retry"), true) { initAttempt++ }
                            }
                        }
                    }
                } else {
                            val anim = android.provider.Settings.Global.getFloat(
                        ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
                    ) > 0f
                    androidx.compose.runtime.CompositionLocalProvider(LocalMotion provides anim) {
                        Main(
                            g, n, shared, lang, { lang = it; Prefs.setLang(ctx, it) },
                            themePref, { themePref = it; Prefs.setTheme(ctx, it) },
                            onNodeChanged = { node = NodeHolder.handle }
                        )
                    }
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
    themePref: String, setTheme: (String) -> Unit,
    onNodeChanged: () -> Unit = {}
) {
    val ctx = LocalContext.current
    fun t(key: String) = Strings.t(lang, key)
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(0) }
    var devices by remember { mutableStateOf<List<Device>>(emptyList()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    // الحالة دي خطأ ولا «بندوّر»؟ اللون بيفرق، مش النص بس
    var statusBad by remember { mutableStateOf(false) }
    var jobs by remember { mutableStateOf<List<Job>>(emptyList()) }
    var sas by remember { mutableStateOf<JSONObject?>(null) }
    var alias by remember { mutableStateOf(runCatching { node.alias() }.getOrDefault("")) }
    // خطأ البحث/قراءة الأجهزة — بيتعرض تحت القائمة بدل ما يضيع في صمت
    var devError by remember { mutableStateOf("") }
    // اسم فريد للجهاز (`Infinity 4K7`) — بيتولّد مرة واحدة ويتحفظ
    LaunchedEffect(node) { DeviceName.ensure(ctx, node) }

    val selected = devices.firstOrNull { it.deviceId == selectedId }
        ?: devices.firstOrNull { it.paired && it.presence == "online-nearby" }
        ?: devices.firstOrNull { it.sendTarget != null }

    fun addJob(name: String): Job {
        val job = Job(System.nanoTime(), name, "running")
        jobs = listOf(job) + jobs
        return job
    }
    fun updateJob(job: Job) { jobs = jobs.map { if (it.id == job.id) job.copy() else it } }
    // مستمع تقدّم واحد للمجلد والملف: بيحدّث النسبة المئوية والاسم الجاري في نفس الجوب
    fun progressFor(job: Job) = object : ProgressListener {
        override fun onProgress(json: String) {
            val o = JSONObject(json)
            val total = o.optLong("totalBytes")
            job.progress = if (total > 0) o.optLong("sentBytes").toFloat() / total else null
            job.detail = o.optString("relativePath")
            scope.launch { updateJob(job) }
        }
    }

    // Poll devices + SAS so presence and pairing stay live.
    LaunchedEffect(Unit) {
        while (true) {
            runCatching {
                val list = withContext(Dispatchers.IO) { parseDevices(node.devicesJson()) }
                devices = withP2pPeers(list)
                val s = withContext(Dispatchers.IO) { node.pairingSasJson() }
                sas = if (s.isBlank() || s == "null") null else JSONObject(s)
                if (devError.isNotEmpty()) devError = ""
            }.onFailure { devError = whyOf(it, lang) }
            delay(3000)
        }
    }

    fun refresh() {
        scope.launch {
            status = t("searching")
            statusBad = false
            runCatching {
                val r = withContext(Dispatchers.IO) { JSONObject(node.refreshJson(2500uL)) }
                r.optJSONArray("devices")?.let { devices = withP2pPeers(parseDevices(it.toString())) }
                status = ""
            }.onFailure { status = whyOf(it, lang); statusBad = true }
        }
    }

    // المتجهّز للإرسال (مرفوع من تاب الإرسال عشان المسح يستخدمه برضه)
    val staged = remember { mutableStateListOf<SendItem>() }
    val textDraft = remember { mutableStateOf("") }
    var scanOpen by remember { mutableStateOf(false) }

    /** Send staged files/text to the selected device via the real core. */
    fun sendItems(items: List<SendItem>, dev: Device) {
        if (dev.sendTarget == null) { status = t("chooseDevice"); return }
        // جهاز اتشاف بالواي فاي مباشر: مفيش هدف جاهز. بنوصل الأول، ونتحقق إنه
        // جهاز من تطبيقنا، وبعدين نبعت لجهاز النواة اللي ظهر على نفس العنوان.
        val p2p = dev.p2pAddress
        if (p2p != null) {
            status = t("wdConnecting")
            WifiDirectLink.connectAndAwait(p2p) { go ->
                if (go == null) {
                    status = t("wdFailed")
                } else {
                    scope.launch {
                        status = t("wdChecking")
                        val linked = withContext(Dispatchers.IO) {
                            runCatching {
                                parseDevices(node.devicesJson()).firstOrNull { d ->
                                    d.endpoints.any { it.substringBeforeLast(':') == go }
                                }
                            }.getOrNull()
                        }
                        if (linked == null) {
                            status = t("wdNotInfinity")
                        } else {
                            status = ""
                            sendItems(items, linked)
                        }
                    }
                }
            }
            return
        }
        val target = dev.sendTarget!!
        items.forEach { item ->
            val job = addJob(TransferLog.prettyName(item.name))
            IdleShutdown.transferStarted()
            scope.launch {
                // finally: حتى لو الكوروتين اتلغى (الشاشة قفلت)، العدّاد يرجع صفر
                try {
                    // NonCancellable: لو الشاشة اتقفلت في نص النقل، النقل بيكمل والجوب
                    // بيتقفل — مش يفضل «جارٍ» للأبد.
                    withContext(NonCancellable) {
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
                                item is SendItem.FileItem && item.clipboardImage ->
                                    node.sendClipboardFile(target, item.file.absolutePath, item.mime)
                                // ملف أو مجلد: نفس المدخل، وفيه نسبة مئوية حقيقية بالبايت
                                item is SendItem.FileItem ->
                                    node.sendFolderProgress(target, item.file.absolutePath, progressFor(job))
                            }
                        }
                        job.status = "done"; job.progress = 1f
                        status = t("done") + ": " + item.name
                    } catch (e: Exception) {
                        job.status = "error"; job.detail = whyOf(e, lang)
                    }
                    // مفيش جوب يفضل «جارٍ» للأبد: أي خروج — نجاح أو فشل أو إلغاء — بيقفل الحالة
                    if (job.status == "running") job.status = "error"
                    job.endedAt = System.currentTimeMillis()
                    updateJob(job)
                    // السجل: الاسم اللي المستخدم شافه، والحجم، والاتجاه، والحالة
                    TransferLog.add(
                        ctx,
                        item.name,
                        (item as? SendItem.FileItem)?.file?.length() ?: 0L,
                        sent = true,
                        ok = job.status == "done",
                    )
                    }
                } finally {
                    IdleShutdown.transferFinished()
                }
            }
        }
    }

    /** الضغط على جهاز = إرسال المتجهّز له على طول. مفيش جهاز افتراضي ولا رجوع لجهاز تاني. */
    fun sendStaged(d: Device) {
        val items = staged.toList(); staged.clear()
        val txt = textDraft.value; textDraft.value = ""
        val sh = shared.toList(); shared.clear()
        if (items.isEmpty() && txt.isBlank() && sh.isEmpty()) { status = t("writeText"); statusBad = false; return }
        scope.launch {
            val fromShare = withContext(Dispatchers.IO) {
                sh.map { s ->
                    when (s) {
                        is SharedItem.TextItem -> SendItem.Text(s.text)
                        is SharedItem.UriItem -> SendItem.FileItem(
                            stageUri(ctx, s.uri),
                            image = mimeOf(ctx, s.uri).startsWith("image/")
                        )
                    }
                }
            }
            val all = items + fromShare + (if (txt.isNotBlank()) listOf(SendItem.Text(txt)) else emptyList())
            sendItems(all, d)
        }
    }

    /** بعد مسح كود الاستقبال: اقتران، وبعدين إرسال المتجهّز لو فيه. بيشتغل من أي تاب. */
    fun onScanned(b: ScanBundle) {
        scope.launch {
            status = t("searching"); statusBad = false
            when (val r = connectFromScan(node, b)) {
                is ScanOutcome.Paired -> {
                    refresh()
                    if (staged.isNotEmpty() || textDraft.value.isNotBlank() || shared.isNotEmpty()) {
                        status = ""
                        sendStaged(r.device)
                    } else {
                        status = t("pairedOk") + " · " + t("writeText")
                    }
                }
                else -> { status = t("failed"); statusBad = true }
            }
        }
    }

    Column(
        Modifier.fillMaxSize()
            // الحشو من النظام: شريط الحالة + شريط التنقل + النوتش، والمحتوى مش بيتغطّى
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .windowInsetsPadding(WindowInsets.displayCutout)
            .padding(top = 6.dp, bottom = 2.dp, start = 14.dp, end = 14.dp)
    ) {
        // Floating identity header: a layered glass surface shared across all tabs.
        
        if (status.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                status, color = if (statusBad) g.rose else g.mute,
                fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp)
            )
        }

        var refreshing by remember { mutableStateOf(false) }
        Box(Modifier.weight(1f).padding(top = 10.dp)) {
            val seq = remember(tab) { CardSeq() }
            androidx.compose.material3.pulltorefresh.PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    refresh()
                    scope.launch { kotlinx.coroutines.delay(900); refreshing = false }
                },
                modifier = Modifier.fillMaxSize()
            ) {
            AnimatedContent(targetState = tab, label = "workspace-tab", transitionSpec = {
                (androidx.compose.animation.slideInVertically(
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 360f), initialOffsetY = { it / 14 }
                ) + androidx.compose.animation.fadeIn(tween(190))) togetherWith
                    (androidx.compose.animation.slideOutVertically(tween(170)) { -it / 20 } + androidx.compose.animation.fadeOut(tween(130)))
            }) { activeTab ->
                androidx.compose.runtime.CompositionLocalProvider(LocalSeq provides seq) {
                when (activeTab) {
                    0 -> SendTab(
                        g, lang, devices, shared, staged, textDraft,
                        ::sendStaged, jobs, devError
                    )
                    1 -> ReceiveTab(g, lang, node) { fix ->
                        // الشاشة ما بتطلبش صلاحية بنفسها: بتقول السبب والمضيف بيقرر،
                        // لأن المفاتيح المانعة محتاجة تلات إجراءات مختلفة.
                        val act = ctx as? android.app.Activity
                        when {
                            fix.startsWith("wdPermission") -> act?.let {
                                androidx.core.app.ActivityCompat.requestPermissions(
                                    it, WifiDirectLink.neededPermissions(), 41
                                )
                            }
                            fix == "wdWifiOff" -> runCatching {
                                ctx.startActivity(
                                    android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                            fix == "wdLocationOff" -> openWifiDirectSettings(ctx, true)
                            else -> tab = 3
                        }
                    }
                    2 -> DevicesTab(g, lang, node, devices, selected, { selectedId = it }, sas, devError, ::refresh) { status = it }
                    else -> SettingsTab(
                        g, lang, setLang, themePref, setTheme, node, alias,
                        setAliasUi = { alias = it },
                        activeTransfers = jobs.any { it.status == "running" },
                        onNodeChanged = onNodeChanged
                    )
                }
                }
            }
            }
        }

        if (scanOpen) {
            QrScannerDialog(
                g = g,
                title = t("scanPairTitle"),
                hint = t("scanHint"),
                flashLabel = t("scanFlash"),
                closeLabel = t("scanClose"),
                onClose = { scanOpen = false },
                onResult = { raw ->
                    val b = parseBundle(raw)
                    if (b == null) false else { scanOpen = false; onScanned(b); true }
                }
            )
        }

        // شريط سفلي زجاجي: عدسة شفافة بتنزلق بين التابات بدل تعبئة ثابتة
        var navPos by remember { mutableStateOf(Offset.Zero) }
        Box(
            Modifier.fillMaxWidth()
                .padding(bottom = 10.dp, top = 8.dp)
                .onGloballyPositioned { navPos = it.positionInWindow() }
                .shadow(18.dp, RoundedCornerShape(30.dp), clip = false,
                    ambientColor = Color.Black.copy(alpha = 0.35f), spotColor = Color.Black.copy(alpha = 0.25f))
                .clip(RoundedCornerShape(30.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = if (g.dark) 0.075f else 0.85f),
                            Color.White.copy(alpha = if (g.dark) 0.03f else 0.55f)
                        )
                    )
                )
                .border(
                    1.dp,
                    Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = if (g.dark) 0.30f else 0.95f),
                            Color.White.copy(alpha = if (g.dark) 0.06f else 0.35f),
                            Color.White.copy(alpha = if (g.dark) 0.20f else 0.7f)
                        )
                    ),
                    RoundedCornerShape(30.dp)
                )
                .padding(6.dp)
        ) {
            // نفس انكسار الضوء الحيّ على الشريط السفلي
            Box(
                Modifier.matchParentSize().clip(RoundedCornerShape(30.dp))
                    .blur(26.dp, androidx.compose.ui.draw.BlurredEdgeTreatment.Unbounded)
            ) {
                val navPhase = LocalLightPhase.current
                Canvas(Modifier.matchParentSize()) {
                    lightField(navPhase, navPos.x * 0.92f, navPos.y * 0.92f, g.dark)
                }
            }
            val navItems = listOf("send" to "\u21E7", "receive" to "\u21E9", "devices" to "\u25C9", "settings" to "\u2699")
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // الكاميرا زرار فعل في نص الشريط، مش تاب: العدسة بتفضل على الأربع تابات الحقيقية
                val camW = 52.dp
                val itemW = (maxWidth - camW) / navItems.size
                val target = itemW * tab + (if (tab >= 2) camW else 0.dp)
                val lensX by animateDpAsState(
                    targetValue = target,
                    animationSpec = spring(dampingRatio = 0.62f, stiffness = 300f),
                    label = "nav-lens-x"
                )
                // العدسة لزجة: تتسحب بالإيد على الشريط، ولما تسيبها تلزق على أقرب تاب
                val density = androidx.compose.ui.platform.LocalDensity.current
                val motionOn = LocalMotion.current
                val itemPx = with(density) { itemW.toPx() }
                val camPx = with(density) { camW.toPx() }
                // موضع العدسة بالبكسل ← رقم التاب (بيتخطى مساحة الكاميرا)
                fun tabAt(x: Float): Int {
                    val logical = if (x >= itemPx * 2 + camPx / 2) x - camPx else x
                    return (logical / itemPx).roundToInt().coerceIn(0, navItems.size - 1)
                }
                var lensDragPx by remember { mutableStateOf<Float?>(null) }
                val restPx = with(density) { lensX.toPx() }
                // قطرة ماء: تتمدد أثناء الحركة وتلمّ نفسها حوالين الأيقونة والاسم
                val lensW by animateDpAsState(
                    targetValue = itemW * 0.96f,
                    animationSpec = spring(dampingRatio = 0.55f, stiffness = 260f),
                    label = "nav-lens-w"
                )
                // العدسة: قطرة صافية — مفيش دايرة منوّرة، شفافية + حافة مضيئة + قوس caustic
                Box(
                    Modifier
                        .offset {
                            val base = lensDragPx ?: restPx
                            androidx.compose.ui.unit.IntOffset(base.roundToInt(), 0)
                        }
                        .width(lensW).height(46.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.White.copy(alpha = if (g.dark) 0.055f else 0.55f),
                                    Color.White.copy(alpha = if (g.dark) 0.012f else 0.30f),
                                    Color.White.copy(alpha = if (g.dark) 0.040f else 0.45f)
                                )
                            )
                        )
                        .border(
                            1.dp,
                            Brush.linearGradient(
                                listOf(
                                    Color.White.copy(alpha = if (g.dark) 0.62f else 1f),
                                    Color.White.copy(alpha = if (g.dark) 0.06f else 0.35f),
                                    Color.White.copy(alpha = if (g.dark) 0.30f else 0.75f)
                                )
                            ),
                            RoundedCornerShape(percent = 50)
                        )
                ) {
                    // انكسار الضوء تحت القطرة: خط رفيع متلاشي الطرفين
                    Box(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.62f).height(1.5.dp)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(
                                        Color.Transparent,
                                        Color.White.copy(alpha = if (g.dark) 0.42f else 0.9f),
                                        Color.Transparent
                                    )
                                )
                            )
                    )
                }
                Row(
                    Modifier.fillMaxWidth().height(46.dp)
                        .pointerInput(itemPx, navItems.size) {
                            detectDragGestures(
                                onDragStart = {
                                    lensDragPx = (restPx)
                                },
                                onDrag = { change, delta ->
                                    change.consume()
                                    val maxX = itemPx * (navItems.size - 1) + camPx
                                    lensDragPx = ((lensDragPx ?: restPx) + delta.x).coerceIn(0f, maxX)
                                },
                                onDragEnd = {
                                    val idx = tabAt(lensDragPx ?: restPx)
                                    lensDragPx = null
                                    tab = idx
                                },
                                onDragCancel = { lensDragPx = null }
                            )
                        },
                    horizontalArrangement = Arrangement.Start
                ) {
                    navItems.forEachIndexed { i, (key, icon) ->
                        if (i == 2) {
                            Box(
                                Modifier.width(camW).fillMaxHeight()
                                    .clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                        onClickLabel = t("scanPairTitle")) { scanOpen = true },
                                contentAlignment = Alignment.Center
                            ) { CameraGlyph(g.mute) }
                        }
                        val on = tab == i
                        val (nSrc, nPress) = pressScale()
                        val label = t(key)
                        // اسم التاب مش مكتوب تحت الأيقونة: الشريط بقى أيقونات بس.
                        // الاسم لسه موجود لقارئ الشاشة عن طريق onClickLabel.
                        Column(
                            Modifier.width(itemW).then(nPress).fillMaxHeight()
                                .padding(horizontal = 2.dp, vertical = 4.dp)
                                // التاب النشط: حبر أفتح + وزن خط أعلى بس. المستطيل الصغير
                                // اللي كان جوه الكبسولة اتشال — الكبسولة نفسها زي ما هي
                                .clickable(
                                    interactionSource = nSrc,
                                    indication = null,
                                    onClickLabel = label
                                ) { tab = i },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(icon, color = if (on) g.ink else g.mute, fontSize = 17.sp)
                        }
                    }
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

/**
 * يضيف أجهزة Wi-Fi Direct المتاحة على قايمة أجهزة النواة.
 *
 * ده كان الخلل بالظبط: النظام بيشوف الأجهزة (شاشة الواي فاي مباشر بتاعة أندرويد
 * فيها الجهاز التاني)، و[WifiDirectLink.peers] فيها الأجهزة فعلًا، بس القايمة دي
 * مكانتش بتوصل لشيت الإرسال خالص — كانت بتتعرض في الإعدادات وبس، والشيت بيقرا
 * من `node.devicesJson()` لوحده.
 *
 * القاعدة: أجهزة النواة زي ما هي، وأي جهاز P2P متاح ولسه مالوش جهاز نواة
 * بيتضاف كصف. الجهاز اللي اتربطنا بيه بيتشال من صفوف P2P بعد نجاح التحقق، عشان
 * ما يبقاش لنفس الجهاز صفّين. وطالما فيه جهاز نواة على عنوان الطرف التاني في
 * المجموعة، صفوف P2P بتتشال كلها — نفس الجهاز مش يتكرر.
 */
fun withP2pPeers(core: List<Device>): List<Device> {
    val peers = runCatching { WifiDirectLink.peers }.getOrDefault(emptyList())
    if (peers.isEmpty()) return core
    val linked = WifiDirectLink.linkedPeerAddress
    // مش بنقارن MAC (عنوان peer) بـIP (عنوان جهاز النواة) — مفيش تحويل بينهم في
    // أندرويد من غير اتصال. بنسأل النواة على عنوان الـowner بدل كده: إحنا كـclient
    // الطرف التاني في المجموعة هو الـowner، فلو فيه جهاز نواة على العنوان ده
    // يبقى هو نفسه والصفوف دي زيادة. ولما نكون إحنا الـowner مبنبتديش إحنا
    // أصلًا، فالصفوف دي مش بتوصل لحاجة طالما المجموعة قايمة.
    val ownerAddress = WifiDirectLink.groupOwnerAddress
    val ownerInCore =
        ownerAddress != null &&
            core.any { device -> device.endpoints.any { it.substringBeforeLast(':', it) == ownerAddress } }
    val ownerWaiting = WifiDirectLink.groupFormed && WifiDirectLink.isGroupOwner
    val peersToShow =
        if (ownerWaiting || (ownerInCore && !WifiDirectLink.isGroupOwner)) emptyList() else peers
    val rows =
        peersToShow
            .filter { it.available && it.address.isNotBlank() && it.address != linked }
            .map { peer ->
                Device(
                    deviceId = Device.P2P_TARGET_PREFIX + peer.address,
                    alias = peer.name.ifBlank { peer.address },
                    presence = "nearby-unpaired",
                    paired = false,
                    endpoints = emptyList(),
                    lastSeen = null,
                    via = "wifidirect",
                    localsend = false,
                    p2pAddress = peer.address,
                )
            }
    return if (rows.isEmpty()) core else core + rows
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
    g: Glass, lang: String, devices: List<Device>,
    shared: MutableList<SharedItem>,
    staged: MutableList<SendItem>, textDraft: androidx.compose.runtime.MutableState<String>,
    sendStaged: (Device) -> Unit, jobs: List<Job>,
    devError: String
) {
    fun t(k: String) = Strings.t(lang, k)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // -1 = مفيش كارت مفتوح. الصور والملفات والحافظة بتشتغل على طول، فالكارت للنص بس.
    var slot by remember { mutableStateOf(-1) }
    var note by remember { mutableStateOf("") }
    var peerMenu by remember { mutableStateOf(false) }
    var historyOpen by remember { mutableStateOf(false) }
    var text by textDraft

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.map { SendItem.FileItem(stageUri(ctx, it), image = true) }
            }
            staged.addAll(items)
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.map { SendItem.FileItem(stageUri(ctx, it), image = mimeOf(ctx, it).startsWith("image/")) }
            }
            staged.addAll(items)
        }
    }
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) scope.launch {
            val folder = withContext(Dispatchers.IO) { stageTree(ctx, uri) }
            staged.add(SendItem.FileItem(folder, folder = true))
        }
    }
    // لصق فوري من الحافظة: صورة أو نص، من غير شريط لصق
    fun pasteNow() {
        val img = clipboardImageUri(ctx)
        val txt = if (img == null) clipboardText(ctx) else null
        when {
            img != null -> scope.launch {
                val f = withContext(Dispatchers.IO) { stageUri(ctx, img) }
                staged.add(SendItem.FileItem(f, image = true, clipboardImage = true, mime = mimeOf(ctx, img)))
                note = ""
            }
            txt != null -> { staged.add(SendItem.Text(txt, clipboard = true)); note = "" }
            else -> note = t("clipEmpty")
        }
    }

    // ترتيب كروت الشاشة: بيتحفظ، وبيتظبط لو الملف المحفوظ ناقص أو فيه حاجة غريبة
    val ctxOrder = remember {
        mutableStateListOf<String>().also {
            it.addAll(sanitizeCardOrder(parseCardOrder(Prefs.cardOrder(ctx)), SEND_CARD_IDS))
        }
    }
    // تجهيز اللي وصل بالمشاركة من برا (زي ما كان)
    fun stagedItems(onReady: (List<SendItem>) -> Unit) {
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
            onReady(send)
        }
    }
    val cardHeights = remember { mutableStateMapOf<String, Int>() }
    fun moveCardTo(id: String, dy: Float) {
        val from = ctxOrder.indexOf(id)
        if (from < 0) return
        val to = resolveDropIndex(ctxOrder.toList(), cardHeights.toMap(), id, dy)
        if (to == from) return
        ctxOrder.removeAt(from)
        ctxOrder.add(to, id)
        Prefs.setCardOrder(ctx, encodeCardOrder(ctxOrder.toList()))
    }
    // الأقرب الأول: متصل قريب، متصل بعيد، قريب غير مقترن، وبعدين الباقي
    fun rank(d: Device) = when (d.presence) {
        "online-nearby" -> 0; "online-remote" -> 1; "nearby-unpaired" -> 2; else -> 3
    }
    val sorted = devices.sortedBy { rank(it) }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ctxOrder.forEach { cardId ->
            when (cardId) {
                "target" -> item(key = "target") {
            GlassCard(g, Modifier.fillMaxWidth(), strong = true, onDragEnd = { dy -> moveCardTo("target", dy) }, onMeasured = { sz -> cardHeights["target"] = sz.height }) {
                var boxW by remember { mutableStateOf(0) }
                var boxH by remember { mutableStateOf(0) }
                Box(Modifier.fillMaxWidth().onGloballyPositioned { boxW = it.size.width; boxH = it.size.height }) {
                    Row(
                        Modifier.fillMaxWidth().clickable { if (devices.isNotEmpty()) peerMenu = true },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(t("sendTo"), color = g.mute, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                        if (devices.isNotEmpty()) Text("\u25BE", color = g.mute, fontSize = 15.sp)
                    }
                    val menuW = if (boxW > 0) with(androidx.compose.ui.platform.LocalDensity.current) { boxW.toDp().value.toInt() } else 280
                    DevicePickerMenu(
                        g, lang, sorted, null, peerMenu, menuW, boxH,
                        onDismiss = { peerMenu = false },
                        onPick = { d -> peerMenu = false; sendStaged(d) },
                        onToggleFav = { d -> Favorites.toggle(ctx, d.deviceId) },
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (devices.isEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(9.dp).clip(CircleShape).background(g.mute.copy(alpha = 0.4f)))
                        Spacer(Modifier.width(11.dp))
                        Text(t("devices"), color = g.mute, fontSize = 14.sp)
                    }
                    // السبب الحقيقي مكانه هنا كمان، مش في تاب الأجهزة بس
                    if (devError.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            devError, color = g.rose, fontSize = 12.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    // القايمة كلها هنا: الضغط على جهاز بيبعت المتجهّز له على طول
                    sorted.forEach { d ->
                        Spacer(Modifier.height(6.dp))
                        DeviceRow(g, lang, d, false, { sendStaged(d) })
                    }
                }
            }
            FavoritesCard(
                g, lang, devices,
                onSend = { d -> sendStaged(d) },
                onToggleFav = { d -> Favorites.toggle(ctx, d.deviceId) },
            )
                }
                "shared" -> if (shared.isNotEmpty()) item(key = "shared") {
            GlassCard(g, Modifier.fillMaxWidth(), onDragEnd = { dy -> moveCardTo("shared", dy) }, onMeasured = { sz -> cardHeights["shared"] = sz.height }) {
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
                OutlinedButton(onClick = { shared.clear() }) { Text(t("clear")) }
            }
                }
                "compose" -> item(key = "compose") {
            // أربع خانات محايدة: زجاج + حافة رقيقة. كل خانة بتشتغل بمجرد الضغط
            val slots = listOf("images", "files", "clipboard", "text")
            Row(
                Modifier.fillMaxWidth()
                    .onGloballyPositioned { cardHeights["compose"] = it.size.height }
                    .dragToSlot { dy -> moveCardTo("compose", dy) },
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                slots.forEachIndexed { i, key ->
                    val on = slot == i
                    val (sSrc, sPress) = pressScale()
                    Column(
                        Modifier.weight(1f).then(sPress).clip(RoundedCornerShape(22.dp))
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color.White.copy(alpha = if (g.dark) (if (on) 0.11f else 0.06f) else (if (on) 0.85f else 0.55f)),
                                        Color.White.copy(alpha = if (g.dark) 0.025f else 0.25f)
                                    )
                                )
                            )
                            .border(
                                1.dp,
                                Brush.linearGradient(
                                    listOf(
                                        Color.White.copy(alpha = if (g.dark) (if (on) 0.30f else 0.16f) else 0.95f),
                                        Color.White.copy(alpha = if (g.dark) 0.05f else 0.4f)
                                    )
                                ),
                                RoundedCornerShape(22.dp)
                            )
                            .clickable(interactionSource = sSrc, indication = null) {
                                when (i) {
                                    0 -> { slot = -1; imagePicker.launch("image/*") }
                                    1 -> { slot = -1; filePicker.launch("*/*") }
                                    2 -> { slot = -1; pasteNow() }
                                    else -> { slot = if (slot == 3) -1 else 3 }
                                }
                            }
                            .padding(vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        SlotGlyph(key, if (on) g.ink else g.mute.copy(alpha = 0.85f), 21.dp)
                        Spacer(Modifier.height(7.dp))
                        Text(t(key), color = if (on) g.ink else g.mute, fontSize = 13.sp,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
                }
                "options" -> if (slot == 3 || staged.isNotEmpty() || note.isNotEmpty()) item(key = "options") {
            GlassCard(g, Modifier.fillMaxWidth(), onDragEnd = { dy -> moveCardTo("options", dy) }, onMeasured = { sz -> cardHeights["options"] = sz.height }) {
                if (slot == 3) {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        placeholder = { Text(t("writeText")) },
                        modifier = Modifier.fillMaxWidth().height(110.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = {
                            clipboardText(ctx)?.let { text = text + it } ?: run { note = t("clipEmpty") }
                        }) { Text(t("pasteShort")) }
                        OutlinedButton(onClick = {
                            if (text.isNotBlank()) { setClipboard(ctx, text); note = t("copied") }
                        }) { Text(t("copy")) }
                    }
                }
                if (staged.isNotEmpty()) {
                    if (slot == 3) Spacer(Modifier.height(10.dp))
                    staged.toList().forEach { it0 ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                TransferLog.prettyName(it0.name), color = g.ink, fontSize = 14.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                            )
                            Text(
                                "\u2715", color = g.mute, fontSize = 15.sp,
                                modifier = Modifier.clickable { staged.remove(it0) }.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = { folderPicker.launch(null) }) { Text(t("pickFolder")) }
                }
                if (note.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(note, color = g.mute, fontSize = 13.sp)
                }
            }
                }
                "jobs" -> if (jobs.isNotEmpty() || TransferLog.entries.isNotEmpty()) item(key = "jobs") {
            // الشاشة بتعرض جلسة النهاردة بس: أي تحويل بيخفت ويختفي بعد حوالي ٥ دقايق.
            // السجل الكامل المحفوظ في الشيت اللي بيفتح من «سجل».
            var now by remember { mutableStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) { while (true) { delay(15_000); now = System.currentTimeMillis() } }
            val fadeMs = 300_000L
            fun alphaOf(ageMs: Long) = if (ageMs < fadeMs - 60_000L) 1f else ((fadeMs - ageMs) / 60_000f).coerceIn(0f, 1f)
            val liveJobs = jobs.filter { it.status == "running" || (it.endedAt > 0 && now - it.endedAt < fadeMs) }
            val recentRecv = TransferLog.entries.filter { !it.sent && it.at >= TransferLog.sessionStart && now - it.at < fadeMs }
            GlassCard(g, Modifier.fillMaxWidth(), onDragEnd = { dy -> moveCardTo("jobs", dy) }, onMeasured = { sz -> cardHeights["jobs"] = sz.height }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(t("jobs"), color = g.ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    if (TransferLog.entries.isNotEmpty()) Text(
                        t("historyShort"), color = g.cyan, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { historyOpen = true }.padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                }
                Spacer(Modifier.height(8.dp))
                liveJobs.take(12).forEach { job ->
                    Column(Modifier.padding(vertical = 5.dp).alpha(if (job.endedAt > 0) alphaOf(now - job.endedAt) else 1f)) {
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
                recentRecv.forEach { e ->
                    Box(Modifier.alpha(alphaOf(now - e.at))) {
                        TransferLogRow(g, lang, e) { TransferLog.remove(ctx, e.id) }
                    }
                }
            }
                }
            }
        }
        item { Spacer(Modifier.height(4.dp)) }
    }

    if (historyOpen) {
        androidx.compose.material3.ModalBottomSheet(onDismissRequest = { historyOpen = false }) {
            androidx.compose.foundation.lazy.LazyColumn(Modifier.padding(horizontal = 18.dp)) {
                item {
                    Text(t("history"), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Spacer(Modifier.height(6.dp))
                }
                items(TransferLog.entries, key = { it.id }) { e ->
                    TransferLogRow(g, lang, e) { TransferLog.remove(ctx, e.id) }
                }
                item { Spacer(Modifier.height(28.dp)) }
            }
        }
    }
}

@Composable
fun ReceiveTab(
    g: Glass, lang: String, node: NodeHandle,
    onFixGateway: (String) -> Unit,
) {
    fun t(k: String) = Strings.t(lang, k)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<List<InboxSaver.Saved>>(emptyList()) }
    var inboxPath by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var code by remember { mutableStateOf<String?>(null) }
    var lan by remember { mutableStateOf<List<String>>(emptyList()) }
    // صف بوابة المتصفح بيفتح على الـQR بتاعها — الطية دي هي البوابة للآيفون
    var portalOpen by remember { mutableStateOf(false) }
    // الحالة بقت على مستوى التطبيق: مش بتضيع لما تبدّل تبويب
    val webdrop = WebDropState.info
    // بوابة واي فاي مباشر: الحالة الحيّة — عنواننا، اسم الخدمة، والسبب لو مش جاهزة
    val gate = P2pGate.state(ctx)

    // كود واحد لكل دخول للشاشة: بيتعرض في البطاقة وبيتحط في الـQR، فاللي بيبعت
    // بيقراه بالسكانر بدل ما حد يكتبه. بيتقفل أول ما الشاشة تخرج.
    LaunchedEffect(Unit) {
        val c = String.format("%06d", Random.nextInt(0, 1000000))
        code = c
        runCatching { withContext(Dispatchers.IO) { node.setPairCode(c) } }
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { node.setPairCode(null) }
            P2pGate.stopAdvertising()
        }
    }

    // الإعلان باسم الخدمة: بيتطلب مرة، والطلب بيتحفظ لو الرابط لسه بادئ
    LaunchedEffect(gate.ready, gate.instanceName) {
        if (gate.ready && gate.instanceName.isNotEmpty()) {
            P2pGate.advertise(ctx, Prefs.alias(ctx) ?: "")
        }
    }

    // عناوين الشبكة المحلية بتتغيّر مع أي تبديل شبكة، فبتتقرا كل شوية
    LaunchedEffect(Unit) {
        while (true) {
            lan = withContext(Dispatchers.IO) { LanEndpoints.list(node) }
            delay(4000)
        }
    }

    // الحمولة بتتحسب من الحالة كل مرة، والـQR بيتعاد رسمه لما أي جزء منها يتغيّر
    // الـP2P بيتضاف للحمولة لما يكون جاهز بس؛ الشبكة المحلية لوحدها كفاية للـQR
    val payload = Handshake.payload(
        code, lan,
        if (gate.ready) gate.selfAddress else null,
        if (gate.ready) gate.instanceName else "",
    )
    val qr = remember(payload) {
        if (payload.isEmpty() || (lan.isEmpty() && !gate.ready)) null else handshakeQr(node, payload)
    }

    LaunchedEffect(Unit) {
        while (true) {
            runCatching {
                inboxPath = withContext(Dispatchers.IO) { node.inboxPath() }
                files = withContext(Dispatchers.IO) {
                    val inbox = File(inboxPath)
                    // السجل قبل النسخ، بعدين نسخة في Downloads/Infinity (الأصل بيفضل)
                    TransferLog.syncInbox(ctx, inbox)
                    InboxSaver.sync(ctx, inbox)
                    val saved = InboxSaver.received(ctx)
                    if (saved.isNotEmpty()) saved.take(100)
                    else inbox.listFiles()?.filter { it.isFile }
                        ?.sortedByDescending { it.lastModified() }?.take(100)
                        ?.map { InboxSaver.Saved(it.name, it.length(), it.lastModified(), file = it) }
                        ?: emptyList()
                }
            }
            delay(3000)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            HandshakeTile(g, lang, code, gate, qr, onFixGateway)
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                // ١) بوابة المتصفح
                GatewayRow(
                    g, t("webdrop"),
                    if (webdrop != null)
                        t("expires") + ": " + fmtStamp(
                            ((webdrop.optLong("expires_at_unix").takeIf { it > 0 }
                                ?: webdrop.optLong("expiresAtUnix"))) * 1000, lang, "HH:mm"
                        )
                    else t("off"),
                    if (webdrop != null) g.ok else g.mute.copy(alpha = 0.45f),
                    onClick = { portalOpen = !portalOpen },
                    trailing = {
                        TextButton(onClick = {
                            scope.launch {
                                if (webdrop == null) {
                                    runCatching { WebDropState.start(ctx, node, 900uL) }
                                        .onFailure { note = it.message ?: "" }
                                } else WebDropState.stop(ctx, node)
                            }
                        }) { Text(t(if (webdrop == null) "start" else "stop")) }
                        Text(
                            if (portalOpen) "\u25B4" else "\u25BE",
                            color = g.mute, fontSize = 14.sp
                        )
                    },
                )
                if (portalOpen && webdrop != null) {
                    // الـQR بتاع البوابة نفسها: للآيفون أو المتصفح اللي مش هيعرف حمولتنا
                    val portalQr = remember(webdrop.toString()) {
                        qrBitmap(webdrop.optString("qr_svg").ifEmpty { webdrop.optString("qrSvg") })
                    }
                    if (portalQr != null) {
                        Box(
                            Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                portalQr.asImageBitmap(), null,
                                Modifier.size(180.dp).clip(RoundedCornerShape(18.dp))
                            )
                        }
                    }
                    val urls = webdrop.optJSONArray("urls")
                    if (urls != null) for (i in 0 until urls.length()) {
                        val url = urls.optString(i)
                        Row(
                            Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                url, color = g.cyan, fontSize = 12.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { setClipboard(ctx, url); note = t("copied") }) {
                                Text(t("copy"))
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(g.line))
                // ٢) كويك شير
                GatewayRow(
                    g, t("gwQuickShare"),
                    t(ShareEngine.note.ifBlank { "qsOff" }),
                    when (ShareEngine.note) {
                        "qsOn" -> g.teal
                        "qsWaiting" -> g.cyan
                        "" -> g.mute.copy(alpha = 0.45f)
                        else -> g.rose
                    },
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(g.line))
                // ٣) واي فاي مباشر
                GatewayRow(
                    g, t("gwWifiDirect"),
                    t(gate.noteKey.ifBlank { if (gate.ready) "wdSearching" else "off" }),
                    when {
                        !gate.ready -> g.mute.copy(alpha = 0.45f)
                        gate.selfAddress != null -> g.ok
                        else -> g.cyan
                    },
                )
                if (note.isNotEmpty()) Text(note, color = g.mute, fontSize = 13.sp)
            }
        }
        item {
            GlassCard(g, Modifier.fillMaxWidth()) {
                Text(t("inbox"), color = g.ink, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                if (files.isEmpty()) Text(t("inboxEmpty"), color = g.mute)
                files.forEach { f ->
                    // الصورة في عمودها، والنص بياخد مساحته — مفيش مسار ومفيش تداخل
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        val thumb = if (InboxSaver.isImage(f.name)) remember(f.uri, f.file) {
                            f.uri?.let { InboxSaver.thumb(ctx, it, 160) }
                        } else null
                        if (thumb != null) Image(
                            thumb.asImageBitmap(), null,
                            Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.Crop
                        ) else Box(
                            Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(g.panelStrong),
                            contentAlignment = Alignment.Center
                        ) { Text("🗂", fontSize = 16.sp) }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.name, color = g.ink, fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                ltrRun(InboxSaver.fmtBytes(f.size, lang) + " · " +
                                    fmtStamp(f.at, lang, "dd/MM HH:mm")),
                                color = g.mute, fontSize = 11.5.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    // فتح (نص) · عرض في المجلد (أيقونة) · مشاركة (أيقونة)
                    InboxActionsRow(
                        g, lang,
                        onOpen = { InboxSaver.open(ctx, f) },
                        onFolder = { InboxSaver.showInFolder(ctx) },
                        onShare = { InboxSaver.share(ctx, f) },
                    )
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
    devError: String, refresh: () -> Unit, setStatus: (String) -> Unit
) {
    fun t(k: String) = Strings.t(lang, k)
    val scope = rememberCoroutineScope()
    var pairTarget by remember { mutableStateOf<Device?>(null) }
    var pairCodeInput by remember { mutableStateOf("") }
    var myCode by remember { mutableStateOf<String?>(null) }
    var ip by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var noteBad by remember { mutableStateOf(false) }
    var pairNote by remember { mutableStateOf("") }
    var pairNoteBad by remember { mutableStateOf(false) }
    var permNote by remember { mutableStateOf("") }
    // -1 مفيش ماسح مفتوح · 0 كود الاقتران · 1 عنوان IP
    var scanMode by remember { mutableStateOf(-1) }
    var pendingMode by remember { mutableStateOf(-1) }
    val ctx = LocalContext.current
    val camPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) { permNote = ""; scanMode = pendingMode } else permNote = t("scanPermDenied")
        pendingMode = -1
    }
    // بنطلب الكاميرا وقت فتح الماسح بس — ومفيش كراش ولا شاشة سودة لو اترفضت
    fun askScan(mode: Int) {
        val ok = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (ok) { permNote = ""; scanMode = mode } else {
            pendingMode = mode
            camPerm.launch(Manifest.permission.CAMERA)
        }
    }
    fun openAppSettings() {
        runCatching {
            ctx.startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", ctx.packageName, null)
                )
            )
        }
    }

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
                val issue = devError.ifBlank { DiscoveryLoop.lastError }
                if (issue.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(t("discoveryIssue") + ": " + issue, color = g.mute, fontSize = 12.sp)
                }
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
            GlassCard(g, Modifier.fillMaxWidth()) {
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
                        // نود ميّت (فشل ربط، أو اتقفل) ما يوقّعش العملية: النداء
                        // بيمر على FFI، وأي استثناء منه كان بيطلع للـmain thread.
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { node.setPairCode(c) } }
                        }
                    }) { Text(t("genCode")) }
                    if (code != null) OutlinedButton(onClick = {
                        myCode = null
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { node.setPairCode(null) } }
                        }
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
                        modifier = Modifier.weight(1f), singleLine = true,
                        // كاميرا التطبيق: بتقرا كود فيه ip أو ip:port (أو ip:port:code)
                        trailingIcon = { ScanButton(g) { askScan(1) } }
                    )
                    Button(onClick = {
                        scope.launch {
                            runCatching {
                                // النواة بتقرا الوسيط الأول كـIP لوحده — التقسيم هنا
                                val (host, port) = QrScan.splitHostPort(ip)
                                withContext(Dispatchers.IO) { node.addPeer(host, port?.toUShort()) }
                                refresh()
                            }.onFailure { note = it.message ?: "" }
                        }
                    }) { Text(t("add")) }
                }
                if (note.isNotEmpty()) Text(
                    note, color = if (noteBad) g.rose else g.mute, fontSize = 13.sp
                )
                if (permNote.isNotEmpty()) {
                    ScanNote(g, permNote, true, t("openSettings"), ::openAppSettings)
                }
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
                        label = { Text(t("pairCode")) }, singleLine = true,
                        // نفس زر المسح: أول ٦ أرقام في الكود بتملّي الخانة
                        trailingIcon = { ScanButton(g) { askScan(0) } }
                    )
                    if (pairNote.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            pairNote, color = if (pairNoteBad) g.rose else g.mute,
                            fontSize = 12.sp
                        )
                    }
                    if (permNote.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        ScanNote(g, permNote, true, t("openSettings"), ::openAppSettings)
                    }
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

    // نافذة المسح بتصميم التطبيق: زجاج + كاميرا CameraX جوّاها
    if (scanMode >= 0) {
        val forPair = scanMode == 0
        QrScannerDialog(
            g = g,
            title = if (forPair) t("scanPairTitle") else t("scanIpTitle"),
            hint = t("scanHint"),
            flashLabel = t("scanFlash"),
            closeLabel = t("scanClose"),
            onClose = { scanMode = -1 },
            onResult = { raw ->
                if (forPair) {
                    val c = QrScan.pairCodeFrom(raw)
                    if (c != null) {
                        pairCodeInput = c; pairNote = ""; pairNoteBad = false; true
                    } else {
                        pairNote = t("scanBadCode"); pairNoteBad = true; false
                    }
                } else {
                    val ep = QrScan.endpointFrom(raw)
                    if (ep != null) {
                        ip = ep; note = ""; noteBad = false; true
                    } else {
                        note = t("scanBadIp"); noteBad = true; false
                    }
                }
            }
        )
    }
}



/** أيقونة الكاميرا: خطوط رفيعة بنفس لغة أيقونات الشريط (حبر خفيف، بدون تعبئة). */
@Composable
fun CameraGlyph(color: Color) {
    androidx.compose.foundation.Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val sw = 1.6.dp.toPx()
        val st = androidx.compose.ui.graphics.drawscope.Stroke(
            width = sw,
            cap = androidx.compose.ui.graphics.StrokeCap.Round,
            join = androidx.compose.ui.graphics.StrokeJoin.Round
        )
        drawRoundRect(
            color, topLeft = Offset(w * 0.06f, w * 0.26f),
            size = androidx.compose.ui.geometry.Size(w * 0.88f, w * 0.62f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.16f), style = st
        )
        val bump = androidx.compose.ui.graphics.Path().apply {
            moveTo(w * 0.32f, w * 0.26f); lineTo(w * 0.40f, w * 0.12f)
            lineTo(w * 0.60f, w * 0.12f); lineTo(w * 0.68f, w * 0.26f)
        }
        drawPath(bump, color, style = st)
        drawCircle(color, radius = w * 0.20f, center = Offset(w * 0.5f, w * 0.57f), style = st)
    }
}
