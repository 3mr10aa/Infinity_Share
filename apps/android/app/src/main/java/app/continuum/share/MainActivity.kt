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
import app.infinity.quickshare.p0.QuickSharePrefs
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
        // لو النود مات (إغلاق ذاتي أو الخدمة اتقتلت) نرجّعه: الاستقبال يبقى شغال
        if (NodeHolder.handle == null) TransferService.start(this)
        // بحث تلقائي عن الأجهزة طول ما إحنا في المقدمة (مفيش حاجة بتشتغل في الخلفية)
        DiscoveryLoop.start()
        // كل ميزة ورا toggle: أي استثناء هنا بيتحوّل لصمت — عمره ما بيقفل التطبيق
        // (ميزة بتقفل التطبيق أسوأ من ميزة مش موجودة)
        // المحرك الواحد بيشغّل كل لهجات Quick Share: السجل، البلوتوث، المستقبل، والبحث
        runCatching { ShareEngine.start(this) }
        // المقدمة: ده اللي بيخلي شيت موافقة Quick Share قابل للعرض. قبل كده
        // الإشارة دي ما كانتش بتترفع أبدًا، فالشيت ما كانش بيظهر والشيت هو
        // البديل الوحيد للإشعار (والإشعار ما بيدخلش لأن إذن الإشعارات ما
        // بيطلبش أبدًا) — يعني كل استقبال كان بيترفض قبل ما حد يسأل.
        runCatching { ShareEngine.setForeground(true) }
        // الشيت بيظهر بس والتطبيق قدام المستخدم. الكتابة دي **مباشرة** عن قصد:
        // `ShareEngine.setForeground` بترجع بدري لو القيمة متساوية (وهي متساوية
        // دايمًا لأن start() بتحطّها true)، فالكتابة اللي جواه ما كانتش بتتنفّذ.
        runCatching { QuickShareConsentState.appVisible = true }
        runCatching { WifiDirectLink.start(this, NodeHolder.handle) }
        // المفضلة: بتتقري من التفضيلات مرة كل دخول عشان النجمة تبان صح
        Favorites.load(this)
        // سجل التحويلات: بيتحمّل من التخزين عشان يفضل بعد قفل التطبيق
        TransferLog.load(this)
        // ورق الحائط بيتغيّر من بره التطبيق — بنقراه تاني كل مرة نرجع للمقدمة
        wallpaperTick.intValue++
    }

    override fun onPause() {
        super.onPause()
        DiscoveryLoop.stop()
        // الخلفية بتخفّض وضع البلوتوث بس. الإعلان والمستقبل بيفضلوا شغالين طول ما
        // المفتاح مفتوح — الاختفاء في الخلفية هو نفسه العَرَض اللي بنصلحه.
        runCatching { ShareEngine.setForeground(false) }
        runCatching { QuickShareConsentState.appVisible = false }
        // الشاشة بتسيب المسار بس. لو الخدمة مالكاه بيكمل شغال في الخلفية،
        // ولو الشاشة هي اللي فتحته بيتقفل زي الأول.
        runCatching { WifiDirectLink.detachActivity() }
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
        // 41 = صلاحية الأجهزة القريبة (واي فاي مباشر). كانت بتتطلب ومفيش حد
        // بيسمع النتيجة، فالمستخدم يوافق ومسار الواي فاي مباشر يفضل مقفول.
        if (requestCode == 41) {
            runCatching { WifiDirectLink.startFromService(this, NodeHolder.handle) }
        }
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
        // مفيش طلب إذن إشعارات: التطبيق مالوش إشعارات ظاهرة (قرار Amr).
        // إشعار موافقة Quick Share والتطبيق مقفول هو الاستثناء الوحيد، وبيظهر
        // بس لو المستخدم فتح الإشعارات من إعدادات النظام بنفسه.
        LinkGate.install(applicationContext)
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
    /** مقبض الكوروتين: الإلغاء بيقفل النقل من غير ما نسيب صف «جارٍ» للأبد. */
    var coro: kotlinx.coroutines.Job? = null,
    /** البروتوكول اللي النقل ماشي عليه — بيتعرض في الصف. */
    var proto: String = ""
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

val SEND_CARD_IDS = listOf("target", "sources", "jobs")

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
    val tabCtx = androidx.compose.ui.platform.LocalContext.current
    var tab by remember { mutableStateOf(Tab.from(Prefs.tab(tabCtx))) }
    fun selectTab(t: Tab) {
        tab = t
        Prefs.setTab(tabCtx, t.key)
    }
    // كود جاي من الكاميرا: بيتسلّم لتبويب الأجهزة مرة واحدة وبيتمسح
    var scanIn by remember { mutableStateOf<String?>(null) }
    // جهاز اتطلب اقترانه من شاشة الإرسال: معرّفه، وشيت الاقتران بيفتح عليه
    var pairRequest by remember { mutableStateOf<String?>(null) }
    // كود الاقتران مفتوح طول ما التطبيق شغال، مش بس على شاشة الاستقبال
    LaunchedEffect(node) {
        val c = PairWindow.newCode()
        withContext(Dispatchers.IO) { runCatching { node.setPairCode(c) } }
    }
    DisposableEffect(node) {
        onDispose {
            PairWindow.clear()
            runCatching { node.setPairCode(null) }
        }
    }
    fun reissueCode() {
        scope.launch {
            val c = PairWindow.newCode()
            withContext(Dispatchers.IO) { runCatching { node.setPairCode(c) } }
        }
    }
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
    // آخر نتيجة فحص حياة لكل جهاز نواة: true = بيرد، false = مش بيرد، غياب = لسه
    // ما اتفحصش. الفحص بيتم كل ~١٥ ثانية جوّه حلقة التحديث، مش poll منفصل.
    var live by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var tick by remember { mutableStateOf(0) }
    // اسم فريد للجهاز (`Infinity 4K7`) — بيتولّد مرة واحدة ويتحفظ
    LaunchedEffect(node) { DeviceName.ensure(ctx, node) }

    val selected = devices.firstOrNull { it.deviceId == selectedId }
        ?: devices.firstOrNull { it.paired && it.presence == "online-nearby" }
        ?: devices.firstOrNull { it.sendTarget != null }

    fun addJob(name: String, proto: String = "core"): Job {
        val job = Job(System.nanoTime(), name, "running", proto = proto)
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
                // فحص حياة خفيف: كل تكة خامسة (~١٥ ثانية) نسأل جهاز النواة اللي
                // في القايمة إذا كان بيرد فعلًا على نفس نداء الاكتشاف. النتيجة
                // بتتحفظ في خريطة وبس — مفيش منع للإرسال، فمفيش «رفض كاذب»
                // لجهاز بطيء: الصف بيقول إنه مش بيرد، والقرار للمستخدم.
                if (tick % 5 == 0) {
                    val probes = withContext(Dispatchers.IO) {
                        devices.filter { it.coreCapable && it.endpoint != null && it.paired }
                            .mapNotNull { d ->
                                val ep = d.endpoint ?: return@mapNotNull null
                                val (h, p) = QrScan.splitHostPort(ep)
                                val ok = runCatching { node.addPeer(h, p?.toUShort()) }.isSuccess
                                d.deviceId to ok
                            }
                            .toMap()
                    }
                    if (probes.isNotEmpty()) live = live + probes
                }
                tick++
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

    /** Send staged files/text to the selected device via the real core. */
    fun sendItems(items: List<SendItem>, to: Device? = null) {
        val dev = to ?: selected
        if (dev == null) {
            // مفيش جهاز مختار: بنحتفظ باللي اتجهّز، والكاميرا أو القايمة بتكمّل.
            PendingSend.put(items)
            statusBad = false
            status = t("pickOrScan")
            return
        }
        if (dev.sendTarget == null) {
            // بنفتحله شيت الاقتران **مكانه**، من غير ما ننقله لتاب تاني ويبقى
            // قدامه خانة فاضية من غير تفسير.
            statusBad = false
            status = t("pairFirst")
            pairRequest = dev.deviceId
            return
        }
        // واي فاي مباشر مالوش هدف جاهز: بنوصل الأول، ونتحقق إنه جهاز من تطبيقنا،
        // وبعدين نبعت لجهاز النواة اللي ظهر على نفس العنوان. الصف المدموج
        // (Quick Share أو النواة + واي فاي مباشر) بيفضّل المسار الجاهز، والواي
        // فاي مباشر آخر حل — عشان ما نودّيش المستخدم على مسار اتصال إضافي وهو
        // عنده مسار شغال.
        val target = dev.sendTarget!!
        // مسارنا: جهاز نواة مش مربوط = اقتران في مكانه، مش تحويل صامت على
        // Quick Share. قبل كده الصف غير المربوط كان بيتبعت على Quick Share
        // والطرف التاني يرفض، والمستخدم ما يعرفش ليه.
        if (dev.coreCapable && !dev.paired) {
            statusBad = false
            status = t("pairFirst")
            pairRequest = dev.deviceId
            return
        }
        // صف مالوش عنوان نواة خالص (اتشاف على Quick Share بس): بنقولها صريحة
        // بدل ما نبعت على مسار تاني من غير ما نطلب.
        if (!dev.coreCapable && !target.startsWith("ls:") && !target.startsWith(Device.P2P_TARGET_PREFIX)) {
            statusBad = true
            status = t("whyNoEndpoint")
            return
        }
        if (target.startsWith(Device.P2P_TARGET_PREFIX)) {
            val p2p = dev.p2pAddress ?: target.removePrefix(Device.P2P_TARGET_PREFIX)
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
        // نص على Quick Share: المسار ده ملفات بس. بنقولها صريحة قبل ما نعمل
        // جوب، بدل صف فاشل بحجم ٠ بايت في السجل.
        if (target.startsWith(UnifiedDevices.QS_PREFIX) && items.any { it is SendItem.Text }) {
            statusBad = true
            status = t("whyQsText")
            return
        }
        items.forEach { item ->
            val job = addJob(
                TransferLog.prettyName(item.name),
                proto = when {
                    target.startsWith(UnifiedDevices.QS_PREFIX) -> "quickshare"
                    target.startsWith("ls:") -> "localsend"
                    else -> "core"
                },
            )
            IdleShutdown.transferStarted()
            job.coro = scope.launch {
                // finally: حتى لو الكوروتين اتلغى (الشاشة قفلت)، العدّاد يرجع صفر
                try {
                    // NonCancellable: لو الشاشة اتقفلت في نص النقل، النقل بيكمل والجوب
                    // بيتقفل — مش يفضل «جارٍ» للأبد.
                    withContext(NonCancellable) {
                    try {
                        job.detail = t("waitingPeer")
                        updateJob(job)
                        withContext(Dispatchers.IO) {
                            when {
                                target.startsWith("ls:") -> {
                                    val ep = target.removePrefix("ls:")
                                    if (item is SendItem.Text) node.localsendSendText(ep, item.text)
                                    else node.localsendSendFile(ep, (item as SendItem.FileItem).file.absolutePath)
                                }
                                target.startsWith(UnifiedDevices.QS_PREFIX) -> {
                                    // Quick Share الرسمي: الملفات بس، وبمسار المكتبة نفسها
                                    val id = target.removePrefix(UnifiedDevices.QS_PREFIX)
                                    val peer = QuickShareBrowser.peers.firstOrNull { it.endpointId == id }
                                        ?: throw IllegalStateException("quickshare peer is gone")
                                    if (item !is SendItem.FileItem) {
                                        throw IllegalStateException("quickshare text is not wired")
                                    }
                                    QuickShareSend.send(
                                        ctx, peer, listOf(fileUri(ctx, item.file))
                                    ).getOrThrow()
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
                        job.status = "done"; job.progress = 1f; job.detail = ""
                        status = t("done") + ": " + item.name
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        job.status = "cancelled"; job.detail = ""
                        throw e
                    } catch (e: Exception) {
                        job.status = "error"; job.detail = whyOf(e, lang)
                    }
                    // مفيش جوب يفضل «جارٍ» للأبد: أي خروج — نجاح أو فشل أو إلغاء — بيقفل الحالة
                    if (job.status == "running") job.status = "error"
                    updateJob(job)
                    // السجل: الاسم اللي المستخدم شافه، والحجم، والاتجاه، والحالة
                    TransferLog.add(
                        ctx,
                        item.name,
                        (item as? SendItem.FileItem)?.file?.length()
                            ?: item.name.toByteArray(Charsets.UTF_8).size.toLong(),
                        sent = true,
                        ok = job.status == "done",
                        why = if (job.status == "done") "" else job.detail,
                    )
                    }
                } finally {
                    IdleShutdown.transferFinished()
                }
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
        
        // على شاشة الكاميرا مفيش شريط أحمر: البطاقة بتحكي حالتها بنفسها.
        // نص التقدّم (بنقترن/بنعمل اتصال/بنبعت) بيفضل ظاهر عادي.
        if (status.isNotEmpty() && !(tab == Tab.CAMERA && statusBad)) {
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
    /** اقتران من أي مكان: بيجدّد الكود المستهلك، وبيبلّغ بالنتيجة في نفس الشاشة. */
    fun pairNow(d: Device, code: String, onNote: (String, Boolean) -> Unit) {
        val ep = d.endpoint
        if (ep == null) { onNote(t("pairNoEndpoint"), true); return }
        if (code.trim().length < 4) { onNote(t("pairCodeShort"), true); return }
        scope.launch {
            runCatching {
                val r = withContext(Dispatchers.IO) { JSONObject(node.pair(ep, code.trim())) }
                reissueCode()
                refresh()
                statusBad = false
                status = t("pairedOk") + " · " + t("sas") + ": " + r.optString("sasCode")
                onNote("", false)
            }.onFailure {
                statusBad = true
                status = whyOf(it, lang)
                onNote(whyOf(it, lang), true)
            }
        }
    }

    // صلاحية الأجهزة القريبة لازم تتطلب قبل أي مسح، لأن المسح بيدخل مسار
    // الواي فاي مباشر لما مفيش شبكة مشتركة. الكود اللي اتقرا بيتحفظ، والمسح
    // بيكمل لوحده بعد الموافقة — من غير ما المستخدم يمسح تاني.
    var pendingScan by remember { mutableStateOf<String?>(null) }
    var nearbyGranted by remember { mutableStateOf(0) }
    val nearbyLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val ok = grants.isNotEmpty() && grants.values.all { it }
        if (ok) {
            // المسار ملك الخدمة، فبنشغّله من هنا كمان: الموافقة دي جاية من
            // ActivityResult API، ومش بتمر على onRequestPermissionsResult.
            runCatching { WifiDirectLink.startFromService(ctx, NodeHolder.handle) }
            nearbyGranted++
        } else {
            pendingScan = null
            statusBad = true
            status = t("wdPermDenied")
            runCatching {
                TransferLog.add(
                    ctx, "QR", 0L, sent = false, ok = false, why = t("wdPermDenied")
                )
            }
        }
    }

    // مسح الكود من الكاميرا: ربط فوري وبعدها إرسال اللي متجهّز — من غير ما يعدّي
    // على قايمة الأجهزة. لو الجهاز مربوط من قبل، مفيش اقتران جديد خالص.
    fun scanAndSend(raw: String) {
        // الصلاحية الأول: من غيرها مسار الواي فاي مباشر مش هيشتغل خالص، وكان
        // المسح بيفضل يستنى ٣٠ ثانية ويقول «تعذّر الوصول» من غير ما يقول السبب.
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, WifiDirectLink.permission()
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingScan = raw
            statusBad = false
            status = t("scanNeedNearby")
            runCatching { nearbyLauncher.launch(WifiDirectLink.neededPermissions()) }
            return
        }
        scope.launch {
            statusBad = false
            status = t("scanLinking")
            val code = QrScan.pairCodeFrom(raw)
            val candidates = QrScan.candidatesFrom(raw)
            val service = QrScan.p2pServiceFrom(raw)
            var target: Device? = null
            var why = ""
            suspend fun linkAt(ep: String) {
                val (host, port) = QrScan.splitHostPort(ep)
                val observed = withContext(Dispatchers.IO) {
                    runCatching { JSONObject(node.addPeer(host, port?.toUShort())) }.getOrNull()
                }
                if (observed == null) { why = "unreachable"; return }
                // الاقتران بيمشي على العنوان اللي النواة اتكلمت معاه **فعلًا**،
                // مش على 53317. قبل كده، كود من غير منفذ (أو عنوان من شبكة قديمة)
                // كان بيروح لمنفذ 53317، وجهاز نواته على 53318 (لأن 53317 كان
                // مشغول) كان الاقتران بيفشل معاه والصف ما كانش بيتكتب في السجل.
                val reached = observed.optString("endpoint").trim()
                val pairEp = reached.takeIf { it.isNotEmpty() && it.contains(':') }
                    ?: if (port != null) ep else "$host:53317"
                val id = observed.optJSONObject("info")?.optString("deviceId").orEmpty()
                if (id.isEmpty()) { why = "unreachable"; return }
                if (observed.optBoolean("paired", false)) {
                    target = parseDevices(node.devicesJson()).firstOrNull { it.deviceId == id }
                    if (target != null) return
                }
                if (code == null) { why = "unpaired"; return }
                status = t("scanPairing")
                val paired = withContext(Dispatchers.IO) {
                    runCatching { JSONObject(node.pair(pairEp, code)) }.getOrNull()
                }
                if (paired == null) { why = "pairing code proof failed"; return }
                val pid = paired.optJSONObject("device")?.optString("deviceId").orEmpty()
                target = parseDevices(node.devicesJson()).firstOrNull { it.deviceId == pid }
                if (target == null) why = "unreachable"
            }
            for (ep in candidates) {
                if (target != null) break
                linkAt(ep)
            }
            // الكود مفيهوش عنوان: بنربط بخدمة الواي فاي مباشر بالاسم، وده بيفضل صح
            // حتى لو العنوان اتغيّر.
            if (target == null && candidates.isEmpty() && service != null) {
                val got = kotlinx.coroutines.CompletableDeferred<String?>()
                WifiDirectLink.connectToService(service) { got.complete(it) }
                val addr = kotlinx.coroutines.withTimeoutOrNull(30_000) { got.await() }
                if (addr != null) linkAt(addr) else why = "unreachable"
            }
            // شبكة الباعث: لو الكود حامل اسم شبكة ورقمها، بننضم ليها من جوه
            // التطبيق وبنجرّب العناوين تاني — دي الحالة اللي الجهازين فيها على
            // شبكتين مختلفتين. أندرويد بيعرض نافذة موافقة واحدة، مفيش طريقة
            // نشيلها، ومفيش صلاحية زيادة مطلوبة.
            if (target == null) {
                val hs = QrScan.hotspotFrom(raw)
                if (hs != null) {
                    status = t("scanJoiningWifi")
                    val ok = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    Hotspot.join(ctx, hs.first, hs.second) { ok.complete(it) }
                    val joined = kotlinx.coroutines.withTimeoutOrNull(50_000) { ok.await() } ?: false
                    if (joined) {
                        for (ep in candidates) {
                            if (target != null) break
                            linkAt(ep)
                        }
                        if (target == null && why.isEmpty()) why = "unreachable"
                    } else if (why.isEmpty()) why = "hotspotJoinFailed"
                    // انضمّينا للشبكة بس الكود مش حامل عنوان نجرّبه (شبكة
                    // المستخدم مش بنعرف رقمها): بنقول الخطوة الصريحة بدل
                    // «تعذّر الوصول» اللي مش بتفسّر حاجة.
                    if (joined && candidates.isEmpty()) why = "needManualJoin"
                }
            }
            // آخر طريق، وهو اللي بيخلي «امسح وبس» يشتغل من غير أي شبكة مشتركة:
            // الكود بيحمل عنوان جهاز الواي فاي مباشر، فبنكوّن المجموعة معاه
            // بنفسنا وبنبعت على عنوان الـgroup owner. NSD فوق بيفشل كتير لما
            // الجهازين ما شافوش بعض في نفس اللحظة؛ الاتصال المباشر مش محتاج ده.
            if (target == null) {
                val device = QrScan.p2pDeviceFrom(raw)
                if (device != null) {
                    status = t("scanForming")
                    val got = kotlinx.coroutines.CompletableDeferred<String?>()
                    WifiDirectLink.connectAndAwait(device) { got.complete(it) }
                    val go = kotlinx.coroutines.withTimeoutOrNull(30_000) { got.await() }
                    if (go != null) linkAt("$go:53317") else if (why.isEmpty()) why = "unreachable"
                }
            }
            val dev = target
            if (dev == null) {
                statusBad = true
                status = when (why) {
                    "unpaired" -> t("scanNeedPair")
                    "unreachable" -> t("scanUnreachable")
                    else -> withWhy(t("scanFailed"), whyOfText(why, lang))
                }
                // الفشل بيسيب صف في السجل. قبل كده كان رسالة على الشاشة بس،
                // والمستخدم يفتح السجل يلاقيه فاضي وما يعرفش حصل إيه ولا ليه.
                val rowWhy = when (why) {
                    "unpaired" -> t("whyNoPairCode")
                    "unreachable" -> t("scanUnreachable")
                    else -> withWhy(t("scanFailed"), whyOfText(why, lang))
                }
                val pending = PendingSend.items.toList()
                runCatching {
                    TransferLog.add(
                        ctx,
                        pending.firstOrNull()?.name ?: "QR",
                        pending.sumOf { it ->
                            when (it) {
                                is SendItem.FileItem -> it.file.length()
                                is SendItem.Text -> it.text.toByteArray().size.toLong()
                            }
                        },
                        sent = false,
                        ok = false,
                        why = rowWhy,
                    )
                }
                return@launch
            }
            selectedId = dev.deviceId
            reissueCode()
            refresh()
            val items = PendingSend.items.toList()
            PendingSend.clear()
            selectTab(Tab.SEND)
            if (items.isNotEmpty()) {
                status = t("scanSending")
                sendItems(items, dev)
            } else status = t("linkedPickWhat")
        }
    }

    // الموافقة وصلت: بنكمّل نفس المسح اللي كان مستني، من غير ما المستخدم يمسح تاني.
    LaunchedEffect(nearbyGranted) {
        if (nearbyGranted > 0) {
            val raw = pendingScan
            pendingScan = null
            if (raw != null) scanAndSend(raw)
        }
    }

            AnimatedContent(targetState = tab, label = "workspace-tab", transitionSpec = {
                // تبويب الكاميرا ليه حركة دخول وخروج خاصة: الشاشة بتتفتح من تحت
                // بزجاج بيتمدد (مش سلايد عادي)، وبتقفل بتقلّص سريع. الحركة كلها
                // scale/alpha/translate بس — مفيش layout ولا إعادة قياس، والكاميرا
                // بتبدأ تتربط قبلها فمفيش تأخير في الصورة.
                val opening = targetState == Tab.CAMERA
                val closing = initialState == Tab.CAMERA
                when {
                    opening -> (
                        androidx.compose.animation.fadeIn(tween(150)) +
                            androidx.compose.animation.scaleIn(
                                initialScale = 0.90f,
                                animationSpec = spring(dampingRatio = 0.74f, stiffness = 300f),
                            ) +
                            androidx.compose.animation.slideInVertically(
                                animationSpec = spring(dampingRatio = 0.80f, stiffness = 300f),
                                initialOffsetY = { it / 12 },
                            )
                        ) togetherWith androidx.compose.animation.fadeOut(tween(110))
                    closing -> (
                        androidx.compose.animation.fadeIn(tween(170)) +
                            androidx.compose.animation.scaleIn(initialScale = 0.985f, animationSpec = tween(190))
                        ) togetherWith (
                        androidx.compose.animation.fadeOut(tween(170)) +
                            androidx.compose.animation.scaleOut(targetScale = 0.94f, animationSpec = tween(190))
                        )
                    else -> (
                        androidx.compose.animation.slideInVertically(
                            animationSpec = spring(dampingRatio = 0.85f, stiffness = 360f), initialOffsetY = { it / 14 }
                        ) + androidx.compose.animation.fadeIn(tween(190))
                        ) togetherWith
                            (androidx.compose.animation.slideOutVertically(tween(170)) { -it / 20 } + androidx.compose.animation.fadeOut(tween(130)))
                }
            }) { activeTab ->
                androidx.compose.runtime.CompositionLocalProvider(LocalSeq provides seq) {
                when (activeTab) {
                    Tab.SEND -> SendTab(
                        g, lang, devices, selected, { selectedId = it }, shared,
                        ::sendItems, jobs, devError, onScan = { selectTab(Tab.CAMERA) },
                        pairFor = devices.firstOrNull { it.deviceId == pairRequest },
                        onPairConfirm = { d, c, note -> pairNow(d, c, note) },
                        onPairDismiss = { pairRequest = null },
                    )
                    Tab.RECEIVE -> ReceiveTab(g, lang, node) { fix ->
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
                            else -> selectTab(Tab.SETTINGS)
                        }
                    }
                    Tab.CAMERA -> CameraTab(
                        g = g,
                        lang = lang,
                        active = tab == Tab.CAMERA,
                        onScanned = { raw -> scanAndSend(raw) },
                        onManualEntry = { selectTab(Tab.DEVICES) },
                    )
                    Tab.DEVICES -> DevicesTab(
                        g, lang, node, devices, selected, { selectedId = it }, sas, devError, ::refresh,
                        setStatus = { status = it },
                        incomingScan = scanIn,
                        onScanHandled = { scanIn = null },
                        pairRequestId = pairRequest,
                        onPairRequest = { pairRequest = null },
                        onPair = { d, c, note -> pairNow(d, c, note) },
                        onReissueCode = { reissueCode() },
                    )
                    Tab.SETTINGS -> SettingsTab(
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
            val navItems = Tab.bar.map { it.key to it.glyph }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val itemW = maxWidth / navItems.size
                val target = itemW * Tab.bar.indexOf(tab)
                val lensX by animateDpAsState(
                    targetValue = target,
                    animationSpec = spring(dampingRatio = 0.62f, stiffness = 300f),
                    label = "nav-lens-x"
                )
                // العدسة لزجة: تتسحب بالإيد على الشريط، ولما تسيبها تلزق على أقرب تاب
                val density = androidx.compose.ui.platform.LocalDensity.current
                val motionOn = LocalMotion.current
                val itemPx = with(density) { itemW.toPx() }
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
                                    val maxX = itemPx * (navItems.size - 1)
                                    lensDragPx = ((lensDragPx ?: restPx) + delta.x).coerceIn(0f, maxX)
                                },
                                onDragEnd = {
                                    val idx = (((lensDragPx ?: restPx) / itemPx).roundToInt())
                                        .coerceIn(0, navItems.size - 1)
                                    lensDragPx = null
                                    selectTab(Tab.bar[idx])
                                },
                                onDragCancel = { lensDragPx = null }
                            )
                        },
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    navItems.forEachIndexed { i, (key, icon) ->
                        val on = Tab.bar.indexOf(tab) == i
                        val (nSrc, nPress) = pressScale()
                        val label = t(key)
                        // اسم التاب مش مكتوب تحت الأيقونة: الشريط بقى أيقونات بس.
                        // الاسم لسه موجود لقارئ الشاشة عن طريق onClickLabel.
                        Column(
                            Modifier.weight(1f).then(nPress).fillMaxHeight()
                                .padding(horizontal = 2.dp, vertical = 4.dp)
                                // التاب النشط: حبر أفتح + وزن خط أعلى بس. المستطيل الصغير
                                // اللي كان جوه الكبسولة اتشال — الكبسولة نفسها زي ما هي
                                .clickable(
                                    interactionSource = nSrc,
                                    indication = null,
                                    onClickLabel = label
                                ) { selectTab(Tab.bar[i]) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            if (Tab.bar[i] == Tab.CAMERA) {
                                // أيقونة الكاميرا مرسومة بالكانفس: نفس وزن الحروف
                                // المجاورة، وباللونين (مختار/مش مختار) زي الباقي.
                                CameraGlyph(color = if (on) g.ink else g.mute)
                            } else {
                                Text(icon, color = if (on) g.ink else g.mute, fontSize = 17.sp)
                            }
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
 * اللي اتجهّز للإرسال ومستني جهاز.
 *
 * المسار اللي المستخدم طلبه: يختار الملف الأول (صور/ملفات/نص/حافظة)، وبعد كده يا
 * إما يختار جهاز من القايمة يا إما يمسح كود الجهاز التاني بالكاميرا. فلو مفيش جهاز
 * مختار، اللي اتجهّز بيتحفظ هنا بدل ما يضيع، والكاميرا بتصرفه أول ما تربط.
 */
object PendingSend {
    val items = mutableStateListOf<SendItem>()
    fun clear() = items.clear()
    fun put(list: List<SendItem>) {
        items.clear()
        items.addAll(list)
    }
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
/**
 * القايمة الموحّدة: أجهزة النواة + أجهزة Quick Share + أجهزة الواي فاي مباشر،
 * صف واحد لكل جهاز حقيقي. التفاصيل وقاعدة الدمج في [UnifiedDevices].
 */
fun withP2pPeers(core: List<Device>): List<Device> = UnifiedDevices.merge(
    core = core,
    // Quick Share مش بيدخل القايمة خالص دلوقتي: مفيش صف بيتعرض للمستخدم
    // ومالوش مسار إرسال. الكود لسه موجود (QuickShareBrowser) ومش بيتنادى.
    quickShare = emptyList(),
    wifiDirect = runCatching { WifiDirectLink.peers }.getOrDefault(emptyList()),
    linkedPeerAddress = runCatching { WifiDirectLink.linkedPeerAddress }.getOrNull(),
    groupOwnerAddress = runCatching { WifiDirectLink.groupOwnerAddress }.getOrNull(),
    groupFormed = runCatching { WifiDirectLink.groupFormed }.getOrDefault(false),
    isGroupOwner = runCatching { WifiDirectLink.isGroupOwner }.getOrDefault(false),
)

/** البروتوكولات اللي الجهاز ده بيتوصل بيها، جنب حالته. */
fun protoText(lang: String, d: Device): String {
    if (d.protocols.isEmpty()) return ""
    val names = d.protocols.sortedBy { it.ordinal }.joinToString(" · ") { p ->
        Strings.t(
            lang, when (p) {
                Proto.QUICK_SHARE -> "protoQuickShare"
                Proto.LOCAL_SEND -> "protoLocalSend"
                Proto.WIFI_DIRECT -> "protoWifiDirect"
                Proto.CORE -> "protoCore"
            }
        )
    }
    return "  ·  " + names
}

/** اسم البروتوكول المعروض للمستخدم. */
fun protoLabel(lang: String, proto: String): String = Strings.t(
    lang, when (proto) {
        "quickshare" -> "protoQuickShare"
        "localsend" -> "protoLocalSend"
        "wifidirect" -> "protoWifiDirect"
        else -> "protoCore"
    }
)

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
fun DeviceRow(
    g: Glass, lang: String, d: Device, selected: Boolean, onClick: () -> Unit,
    /** آخر فحص حياة: null = لسه ما اتفحصش. مش بياثر على الدوس، بيشرح بس. */
    alive: Boolean? = null,
    trailing: @Composable () -> Unit = {},
) {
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
            // جهاز اتشاف بس مش بيرد على الشبكة: بنقولها على الصف بدل ما الإرسال
            // يفشل عند الاتصال من غير سبب مفهوم.
            if (alive == false) {
                Text(
                    Strings.t(lang, "peerNotAnswering"),
                    color = g.rose, fontSize = 11.sp, maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
    sendItems: (List<SendItem>, Device?) -> Unit, jobs: List<Job>,
    devError: String, onScan: () -> Unit = {},
    pairFor: Device? = null,
    onPairConfirm: (Device, String, (String, Boolean) -> Unit) -> Unit = { _, _, _ -> },
    onPairDismiss: () -> Unit = {},
) {
    fun t(k: String) = Strings.t(lang, k)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf("") }
    var peerMenu by remember { mutableStateOf(false) }
    var textSheet by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var clipImage by remember { mutableStateOf<Uri?>(null) }

    // اختيار الصور: الجاليري بيفتح على طول، وأول ما يختار بيتبعت — مفيش خطوة زيادة.
    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.map { SendItem.FileItem(stageUri(ctx, it), image = mimeOf(ctx, it).startsWith("image/")) }
            }
            sendItems(items, null)
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.map { SendItem.FileItem(stageUri(ctx, it), image = mimeOf(ctx, it).startsWith("image/")) }
            }
            sendItems(items, null)
        }
    }
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) scope.launch {
            val staged = withContext(Dispatchers.IO) { stageTree(ctx, uri) }
            sendItems(listOf(SendItem.FileItem(staged, folder = true)), null)
        }
    }

    // ترتيب كروت الشاشة: بيتحفظ، وبيتظبط لو الملف المحفوظ ناقص أو فيه حاجة غريبة
    val ctxOrder = remember {
        mutableStateListOf<String>().also {
            it.addAll(sanitizeCardOrder(parseCardOrder(Prefs.cardOrder(ctx)), SEND_CARD_IDS))
        }
    }
    // تجهيز اللي متجهّز للإرسال (نفس خطوات زرار الإرسال، منسوخة عشان مسار
    // المفضلة يبقى إضافة خالصة من غير أي تعديل على الزرار الشغال)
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

    // أي حاجة جاية من «مشاركة» في تطبيق تاني بتتحوّل لـ«جاهز للإرسال»
    LaunchedEffect(shared.size) {
        if (shared.isNotEmpty()) stagedItems { items ->
            val dev = selected
            if (dev != null) sendItems(items, dev) else PendingSend.put(PendingSend.items + items)
        }
    }

    // لصق فوري: صورة تظهر جاهزة للإرسال، ونص بيتحط في خانة النص معدّل ومستني.
    fun pasteNow() {
        val img = clipboardImageUri(ctx)
        if (img != null) { clipImage = img; note = ""; return }
        val txt = clipboardText(ctx)
        if (txt.isNullOrBlank()) { note = t("clipEmpty"); return }
        text = txt
        note = ""
        textSheet = true
    }

    var pairInput by remember { mutableStateOf("") }
    var pairNote by remember { mutableStateOf("") }
    var pairNoteBad by remember { mutableStateOf(false) }
    pairFor?.let { d ->
        PairDeviceDialog(
            g = g, lang = lang, device = d,
            input = pairInput, onInput = { pairInput = it },
            note = pairNote, noteBad = pairNoteBad,
            myCode = PairWindow.code,
            onConfirm = { onPairConfirm(d, pairInput) { m, b -> pairNote = m; pairNoteBad = b } },
            onDismiss = { pairInput = ""; pairNote = ""; onPairDismiss() },
        )
    }

    // موافقة استقبال Quick Share جوه التطبيق (مفيش إشعار، ومفيش إذن إشعارات)
    QuickShareConsentSheet(g, lang)

    if (textSheet) {
        // الشيت بقت من نفس عيلة الزجاج: نفس التدرّج والحافة والظل، وحواف
        // علوية دائرية متناظرة، وخلفية شفافة عشان ورق الحائط يبان من وراها
        // بدل لوح أسود مطفي. السحب والزرار التلاتة زي ما هم.
        val sheetShape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp)
        ModalBottomSheet(
            onDismissRequest = { textSheet = false },
            containerColor = Color.Transparent,
            scrimColor = Color.Black.copy(alpha = if (g.dark) 0.42f else 0.22f),
            tonalElevation = 0.dp,
            dragHandle = null,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(sheetShape)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.White.copy(alpha = if (g.dark) 0.10f else 0.78f),
                                Color.White.copy(alpha = if (g.dark) 0.05f else 0.55f),
                                Color.White.copy(alpha = if (g.dark) 0.07f else 0.62f),
                            )
                        )
                    )
                    .border(
                        1.dp,
                        Brush.linearGradient(
                            listOf(
                                Color.White.copy(alpha = if (g.dark) 0.34f else 0.95f),
                                Color.White.copy(alpha = if (g.dark) 0.06f else 0.35f),
                                Color.White.copy(alpha = if (g.dark) 0.20f else 0.70f),
                            )
                        ),
                        sheetShape,
                    )
                    .padding(horizontal = 20.dp, vertical = 8.dp)
            ) {
                // مقبض السحب — جوه الزجاج، بنفس لونه
                Box(
                    Modifier.align(Alignment.CenterHorizontally)
                        .padding(top = 6.dp, bottom = 12.dp)
                        .size(width = 46.dp, height = 5.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = if (g.dark) 0.28f else 0.55f))
                )
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    placeholder = { Text(t("writeText")) },
                    modifier = Modifier.fillMaxWidth().height(150.dp)
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = {
                        val body = text
                        if (body.isNotBlank()) {
                            textSheet = false
                            text = ""
                            sendItems(listOf(SendItem.Text(body)), null)
                        }
                    }, Modifier.weight(1f)) { Text(t("send")) }
                    OutlinedButton(onClick = {
                        if (text.isNotBlank()) { setClipboard(ctx, text); note = t("copied") }
                    }) { Text(t("copy")) }
                    OutlinedButton(onClick = {
                        val txt = clipboardText(ctx)
                        if (txt.isNullOrBlank()) note = t("clipEmpty") else text = txt
                    }) { Text(t("paste")) }
                }
                Spacer(Modifier.height(22.dp))
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ctxOrder.forEach { cardId ->
            when (cardId) {
                "target" -> item(key = "target") {
            GlassCard(g, Modifier.fillMaxWidth(), strong = true, onDragEnd = { dy -> moveCardTo("target", dy) }, onMeasured = { sz -> cardHeights["target"] = sz.height }) {
                Text(t("sendTo"), color = g.mute, fontSize = 12.5.sp)
                Spacer(Modifier.height(8.dp))
                val cur = selected
                if (devices.isEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(9.dp).clip(CircleShape).background(g.mute.copy(alpha = 0.4f)))
                        Spacer(Modifier.width(11.dp))
                        Text(t("devices"), color = g.mute, fontSize = 14.sp)
                        Spacer(Modifier.weight(1f))
                        Text("\u21E7", color = g.mute.copy(alpha = 0.6f), fontSize = 14.sp)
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
                    var boxW by remember { mutableStateOf(0) }
                    var boxH by remember { mutableStateOf(0) }
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { boxW = it.size.width; boxH = it.size.height }) {
                        val (pSrc, pPress) = pressScale()
                        Row(
                            Modifier.fillMaxWidth().then(pPress).clip(RoundedCornerShape(18.dp))
                                .background(Color.White.copy(alpha = if (g.dark) 0.06f else 0.55f))
                                .border(1.dp, Color.White.copy(alpha = if (g.dark) 0.18f else 0.85f), RoundedCornerShape(18.dp))
                                .clickable(interactionSource = pSrc, indication = null) { peerMenu = true }
                                .padding(horizontal = 14.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.size(9.dp).clip(CircleShape).background(
                                when (cur?.presence) {
                                    "online-nearby" -> g.ok
                                    "online-remote" -> g.ink.copy(alpha = 0.75f)
                                    "nearby-unpaired" -> g.rose
                                    else -> g.mute.copy(alpha = 0.55f)
                                }
                            ))
                            Spacer(Modifier.width(11.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    cur?.alias?.ifBlank { cur.deviceId.take(8) } ?: t("chooseDevice"),
                                    color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    cur?.let { presenceText(lang, it) } ?: t("chooseDevice"),
                                    color = g.mute, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text("\u25BE", color = g.mute, fontSize = 15.sp)
                        }
                        // قائمة الاختيار الزجاجية (بتحل مكان DropdownMenu بتاع Material)
                        val menuW = if (boxW > 0) with(androidx.compose.ui.platform.LocalDensity.current) { boxW.toDp().value.toInt() } else 280
                        DevicePickerMenu(
                            g, lang, devices, cur?.deviceId, peerMenu, menuW, boxH,
                            onDismiss = { peerMenu = false },
                            onPick = { d -> onSelect(d.deviceId); peerMenu = false },
                            onToggleFav = { d -> Favorites.toggle(ctx, d.deviceId) },
                        )
                    }
                }
            }
            FavoritesCard(
                g, lang, devices,
                onSend = { d -> onSelect(d.deviceId); stagedItems { items -> sendItems(items, d) } },
                onToggleFav = { d -> Favorites.toggle(ctx, d.deviceId) },
            )
                }
                "sources" -> item(key = "sources") {
            GlassCard(g, Modifier.fillMaxWidth(), onDragEnd = { dy -> moveCardTo("sources", dy) }, onMeasured = { sz -> cardHeights["sources"] = sz.height }) {
                // أربع مربعات في صف واحد — الترتيب اللي Amr طلبه: صور، ملفات،
                // حافظة، نص. كل مربع بيعمل شغله بدوسة واحدة، ومفيش زرار «اختر
                // صورًا» تاني: المربع نفسه هو المدخل.
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SourceTile(g, "images", t("images"), g.ink, Modifier.weight(1f)) {
                        imagePicker.launch("image/*")
                    }
                    SourceTile(g, "files", t("files"), g.violet, Modifier.weight(1f)) {
                        filePicker.launch("*/*")
                    }
                    SourceTile(g, "clipboard", t("clipboard"), g.cyan, Modifier.weight(1f)) {
                        pasteNow()
                    }
                    SourceTile(g, "text", t("text"), g.teal, Modifier.weight(1f)) {
                        text = ""; textSheet = true
                    }
                }

                // صورة من الحافظة: بتظهر هنا جاهزة للإرسال
                clipImage?.let { uri ->
                    Spacer(Modifier.height(10.dp))
                    val bmp = remember(uri) { thumb(ctx, uri, 640) }
                    if (bmp != null) Image(
                        bmp.asImageBitmap(), null,
                        Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(18.dp)),
                        contentScale = ContentScale.Crop
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = {
                            val u = uri
                            clipImage = null
                            scope.launch {
                                val staged = withContext(Dispatchers.IO) { stageUri(ctx, u) }
                                sendItems(
                                    listOf(SendItem.FileItem(staged, image = true, clipboardImage = true, mime = mimeOf(ctx, u))),
                                    null
                                )
                            }
                        }) { Text(t("send")) }
                        OutlinedButton(onClick = { clipImage = null }) { Text(t("clear")) }
                    }
                }

                // اللي متجهّز ومستني جهاز — مكانه هنا، مش في كارت تاني
                val pend = PendingSend.items
                if (pend.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(g.line))
                    Spacer(Modifier.height(10.dp))
                    Text(
                        t("readyToSend") + " (" + pend.size + ")",
                        color = g.ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    pend.take(4).forEach { item ->
                        Text(
                            item.name, color = g.mute, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = { sendItems(pend.toList(), null) }) { Text(t("send")) }
                        OutlinedButton(onClick = { PendingSend.clear() }) { Text(t("clear")) }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(g.line))
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        selected?.alias?.takeIf { it.isNotBlank() } ?: t("pickOrScan"),
                        color = g.mute, fontSize = 12.sp, modifier = Modifier.weight(1f),
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(10.dp))
                    OutlinedButton(onClick = onScan) { Text(t("scanToSend")) }
                }
                if (note.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(note, color = g.mute, fontSize = 13.sp)
                }
            }
                }
                "jobs" -> if (jobs.isNotEmpty() || TransferLog.entries.isNotEmpty()) item(key = "jobs") {
            GlassCard(g, Modifier.fillMaxWidth(), onDragEnd = { dy -> moveCardTo("jobs", dy) }, onMeasured = { sz -> cardHeights["jobs"] = sz.height }) {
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
                                    "cancelled" -> "⊘ " + t("cancelled")
                                    else -> t("sending")
                                },
                                color = when (job.status) {
                                    "done" -> g.ok; "error" -> g.rose
                                    "cancelled" -> g.mute; else -> g.cyan
                                }, fontSize = 13.sp
                            )
                        }
                        if (job.proto.isNotEmpty()) {
                            Text(
                                protoLabel(lang, job.proto), color = g.mute, fontSize = 11.sp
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
                        // مفيش زرار إلغاء هنا عن قصد: النقل بيتنفّذ جوه NonCancellable
                        // عشان يكمل لو الشاشة اتقفلت، فالزرار كان هيبقى زرار ما بيعملش
                        // حاجة. الإلغاء بيرجع لما مسار Quick Share يطلع بره الغلاف.
                    }
                }
                // سجل التحويلات المكتملة — بيفضل بعد ما التطبيق يقفل
                TransferLogSection(g, lang, TransferLog.entries) { id ->
                    TransferLog.remove(ctx, id)
                }
            }
                }
            }
        }
        item { Spacer(Modifier.height(4.dp)) }
    }
}

/**
 * صف مدخل واحد في شاشة الإرسال: أيقونة، عنوان، سطر بيقول بيروح فين، وسهم.
 * [trailing] بيحل محل السهم لما الصف ليه إجراء تاني (زي «مجلد» في صف الملفات).
 */
/**
 * مربع مدخل واحد: مربع زجاج، أيقونة، واسم — دوسة واحدة وبيحصل اللي مكتوب.
 * نفس عيلة الكروت (تدرّج خفيف + حافة + ظل) عشان يبان من نفس التطبيق.
 */
@Composable
private fun SourceTile(
    g: Glass,
    kind: String,
    title: String,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val (src, press) = pressScale()
    Column(
        modifier
            .aspectRatio(1f)
            .then(press)
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = if (g.dark) 0.085f else 0.72f),
                        Color.White.copy(alpha = if (g.dark) 0.035f else 0.45f),
                    )
                )
            )
            .border(
                1.dp,
                Color.White.copy(alpha = if (g.dark) 0.16f else 0.55f),
                RoundedCornerShape(22.dp)
            )
            .clickable(interactionSource = src, indication = null) { onClick() },
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // أيقونة بس، وكبيرة، عشان المربع ما يبانش فاضي من غير كلام.
        Box(
            Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp)),
            contentAlignment = Alignment.Center,
        ) { SlotGlyph(kind, tint, 34.dp) }
    }
}

@Composable
private fun SourceRow(
    g: Glass,
    kind: String,
    title: String,
    hint: String,
    tint: Color,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val (src, press) = pressScale()
    Row(
        Modifier.fillMaxWidth().then(press).clip(RoundedCornerShape(18.dp))
            .clickable(interactionSource = src, indication = null) { onClick() }
            .padding(horizontal = 10.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(38.dp).clip(RoundedCornerShape(13.dp))
                .background(Color.White.copy(alpha = if (g.dark) 0.07f else 0.6f)),
            contentAlignment = Alignment.Center,
        ) { SlotGlyph(kind, tint, 19.dp) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                hint, color = g.mute, fontSize = 11.5.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        if (trailing != null) trailing() else Text("\u203A", color = g.mute, fontSize = 18.sp)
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
    var qsNames by remember { mutableStateOf<Set<String>>(emptySet()) }
    var lastInbound by remember { mutableStateOf("") }
    val code = PairWindow.code
    var lan by remember { mutableStateOf<List<String>>(emptyList()) }
    // صف بوابة المتصفح بيفتح على الـQR بتاعها — الطية دي هي البوابة للآيفون
    var portalOpen by remember { mutableStateOf(false) }
    // الحالة بقت على مستوى التطبيق: مش بتضيع لما تبدّل تبويب
    val webdrop = WebDropState.info
    // بوابة واي فاي مباشر: الحالة الحيّة — عنواننا، اسم الخدمة، والسبب لو مش جاهزة
    val gate = P2pGate.state(ctx)
    // الصلاحية بتتطلب في اللحظة اللي الشاشة بتحتاجها فعلًا (الإعلان والاتصال
    // المباشر)، مش بعد ما المستخدم يدوّر على زرار. لو المستخدم رفض، السطر
    // اللي تحت بيقول الخطوة اللي بعدها بالعربي.
    LaunchedEffect(Unit) {
        if (gate.noteKey.startsWith("wdPermission")) onFixGateway(gate.noteKey)
    }

    // كود واحد لكل دخول للشاشة: بيتعرض في البطاقة وبيتحط في الـQR، فاللي بيبعت
    // بيقراه بالسكانر بدل ما حد يكتبه. بيتقفل أول ما الشاشة تخرج.
    DisposableEffect(Unit) {
        onDispose { P2pGate.stopAdvertising() }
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
            lastInbound = withContext(Dispatchers.IO) {
                runCatching {
                    JSONObject(node.diagnosticsJson()).optString("lastInbound")
                }.getOrDefault("")
            }
            delay(4000)
        }
    }

    // الحمولة بتتحسب من الحالة كل مرة، والـQR بيتعاد رسمه لما أي جزء منها يتغيّر
    val payload = Handshake.payload(
        code, lan, gate.selfAddress, gate.instanceName,
        hotspotSsid = Hotspot.ssid, hotspotPass = Hotspot.passphrase,
    )
    // QR تاني للانضمام للشبكة: ده اللي كاميرا الآيفون/الماك/أندرويد بتفهمه
    // وتقترح الانضمام على طول، من غير تطبيق عندنا ولا كتابة أي حاجة.
    val wifiPayload = remember(Hotspot.ssid, Hotspot.passphrase, Hotspot.mode) {
        // كود الانضمام بيتعرض بس لو إحنا اللي فتحنا الشبكة: شبكة المستخدم
        // إحنا مش عارفين رقمها، وكود ناقص أسوأ من مفيش كود.
        if (Hotspot.mode == Hotspot.Mode.CREATED) {
            Hotspot.ssid?.let { Handshake.wifiJoinPayload(it, Hotspot.passphrase) }
        } else null
    }
    val qr = remember(payload) { if (payload.isEmpty()) null else handshakeQr(node, payload) }

    LaunchedEffect(Unit) {
        while (true) {
            runCatching {
                inboxPath = withContext(Dispatchers.IO) { node.inboxPath() }
                qsNames = runCatching { QuickSharePrefs.receivedNames(ctx) }.getOrDefault(emptySet())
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
                                    // الشبكة الأول، والبوابة بعدها: رابط البوابة
                                    // بيتحسب وقت التشغيل، فلازم عنوان الشبكة
                                    // يكون موجود قبل ما البوابة تفتح.
                                    Hotspot.ensure(ctx) { ok, why ->
                                        if (ok) {
                                            scope.launch {
                                                runCatching { WebDropState.start(ctx, node, 900uL) }
                                                    .onFailure { note = it.message ?: "" }
                                            }
                                        } else {
                                            note = t(if (why == "wdPermission") "wdPermission" else "hotspotFailed")
                                        }
                                    }
                                } else {
                                    WebDropState.stop(ctx, node)
                                    Hotspot.stop()
                                }
                            }
                        }) { Text(t(if (webdrop == null) "start" else "stop")) }
                        Text(
                            if (portalOpen) "\u25B4" else "\u25BE",
                            color = g.mute, fontSize = 14.sp
                        )
                    },
                )
                if (portalOpen && webdrop != null) {
                    // كود واحد ورابط واحد. الكود هو حمولة الانضمام القياسية لما
                    // إحنا فاتحين الشبكة (كاميرا الآيفون/أندرويد بتفهمها)، وإلا
                    // بيبقى كود الرابط نفسه — وفي الحالتين تحتيه رابط واحد
                    // بزرار نسخ واحد.
                    val urls = webdrop.optJSONArray("urls")
                    val shareable = (0 until (urls?.length() ?: 0))
                        .map { urls!!.optString(it) }
                        .filter { it.isNotBlank() && !it.contains("127.0.0.1") && !it.contains("localhost") }
                    val bestUrl = shareable.firstOrNull()
                    val singlePayload = wifiPayload ?: bestUrl
                    if (singlePayload != null) {
                        val one = remember(singlePayload) { handshakeQr(node, singlePayload) }
                        if (one != null) {
                            Box(
                                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    one.asImageBitmap(), null,
                                    Modifier.size(190.dp).clip(RoundedCornerShape(18.dp))
                                )
                            }
                        }
                        Text(
                            if (wifiPayload != null) t("oneQrWifi") else t("oneQrLink"),
                            color = g.mute, fontSize = 12.sp,
                        )
                    }
                    if (shareable.isEmpty()) {
                        Text(t("portalNoLan"), color = g.rose, fontSize = 12.sp)
                    }
                    var moreAddrs by remember { mutableStateOf(false) }
                    val shown = if (moreAddrs) shareable else shareable.take(1)
                    for (url in shown) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 6.dp),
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
                    if (shareable.size > 1) {
                        TextButton(onClick = { moreAddrs = !moreAddrs }) {
                            Text(
                                if (moreAddrs) t("hideOtherAddrs")
                                else t("showOtherAddrs") + " (" + (shareable.size - 1) + ")",
                                fontSize = 12.5.sp,
                            )
                        }
                    }
                }
                // كويك شير اتشال من الواجهة (قرار Amr: مسارنا الأول وبس).
                // الصفوف اللي تحت هي مسارنا: واي فاي مباشر وبوابة المتصفح.
                // آخر طلب استقبال وصل للنواة، وأي نتيجة. بتكتبه النواة نفسها
                // (diagnostics().lastInbound)، فبيبان حتى لو التطبيق كان مقفول.
                if (lastInbound.isNotBlank()) {
                    Text(
                        t("coreLastInbound") + " " + lastInbound,
                        color = g.mute, fontSize = 11.5.sp,
                    )
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(g.line))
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
                            // البروتوكول اللي الملف وصل بيه: كل الملفات في قايمة واحدة،
                            // والفرق بينها بيتقال في سطر واحد بدل شاشة لكل بروتوكول.
                            val proto = if (qsNames.contains(f.name)) "quickshare" else "core"
                            Text(
                                ltrRun(InboxSaver.fmtBytes(f.size, lang) + " · " +
                                    fmtStamp(f.at, lang, "dd/MM HH:mm")) + "  ·  " +
                                    t("recvBy") + " " + protoLabel(lang, proto),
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
    devError: String, refresh: () -> Unit, setStatus: (String) -> Unit,
    incomingScan: String? = null, onScanHandled: () -> Unit = {},
    pairRequestId: String? = null, onPairRequest: () -> Unit = {},
    onPair: (Device, String, (String, Boolean) -> Unit) -> Unit = { _, _, _ -> },
    onReissueCode: () -> Unit = {},
) {
    fun t(k: String) = Strings.t(lang, k)
    val scope = rememberCoroutineScope()
    var pairTarget by remember { mutableStateOf<Device?>(null) }
    var pairCodeInput by remember { mutableStateOf("") }
    val myCode = PairWindow.code
    var ip by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var noteBad by remember { mutableStateOf(false) }
    var pairNote by remember { mutableStateOf("") }
    var pairNoteBad by remember { mutableStateOf(false) }
    var permNote by remember { mutableStateOf("") }
    // -1 مفيش ماسح مفتوح · 0 كود الاقتران · 1 عنوان IP
    var scanMode by remember { mutableStateOf(-1) }

    // النواة فتحت منفذ غير المطلوب؟ الملاحظة دي كانت في التشخيص بس ومحدش بيقراها،
    // فجهاز شغال على منفذ تاني كان بيبان كأنه مش موجود من غير سبب مفهوم.
    val portNote = remember(devices) { runCatching { LanEndpoints.portNote(node) }.getOrNull() }

    // فحص حياة كل ~١٥ ثانية لصفوف النواة المربوطة: الصف اللي مش بيرد بيقولها،
    // بدل ما الإرسال يفشل عند الاتصال. مش بيمنع أي دوس.
    var live by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    LaunchedEffect(devices) {
        val probes = withContext(Dispatchers.IO) {
            devices.filter { it.coreCapable && it.endpoint != null && it.paired }
                .mapNotNull { d ->
                    val ep = d.endpoint ?: return@mapNotNull null
                    val (h, p) = QrScan.splitHostPort(ep)
                    d.deviceId to runCatching { node.addPeer(h, p?.toUShort()) }.isSuccess
                }
                .toMap()
        }
        if (probes.isNotEmpty()) live = live + probes
    }

    // كود جاي من مكان تاني: بنجرّب كل عنوان فيه، ونتيجة الإضافة بتتقرا فعلًا بدل
    // ما تتجاهل — عشان لو العنوان غلط يقول السبب مش يسيب القايمة زي ما هي.
    LaunchedEffect(incomingScan) {
        val raw = incomingScan ?: return@LaunchedEffect
        val code = QrScan.pairCodeFrom(raw)
        val candidates = QrScan.candidatesFrom(raw)
        if (code != null) pairCodeInput = code
        var landed = false
        for (ep in candidates) {
            ip = ep
            val (host, port) = QrScan.splitHostPort(ep)
            val observed = withContext(Dispatchers.IO) {
                runCatching { JSONObject(node.addPeer(host, port?.toUShort())) }.getOrNull()
            }
            if (observed != null) { landed = true; break }
        }
        refresh()
        when {
            landed -> { note = ""; noteBad = false }
            candidates.isEmpty() -> { note = t("scanNoAddress"); noteBad = true }
            else -> { note = t("scanUnreachable"); noteBad = true }
        }
        onScanHandled()
    }

    // جهاز مش مربوط اتطلب من شاشة الإرسال: بنفتح شيت الاقتران بتاعه على طول.
    LaunchedEffect(pairRequestId) {
        val id = pairRequestId ?: return@LaunchedEffect
        devices.firstOrNull { it.deviceId == id }?.let { d ->
            pairTarget = d
            pairCodeInput = ""
        }
        onPairRequest()
    }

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
                portNote?.let { note ->
                    Spacer(Modifier.height(6.dp))
                    Text(t("portFallback") + " " + note, color = g.mute, fontSize = 12.sp)
                }
                devices.forEach { d ->
                    DeviceRow(g, lang, d, selected?.deviceId == d.deviceId, { onSelect(d.deviceId) },
                        alive = live[d.deviceId]) {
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
                    Button(onClick = { onReissueCode() }) { Text(t("genCode")) }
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
        PairDeviceDialog(
            g = g, lang = lang, device = d,
            input = pairCodeInput, onInput = { pairCodeInput = it },
            note = pairNote, noteBad = pairNoteBad,
            myCode = PairWindow.code,
            onScan = { askScan(0) },
            onConfirm = {
                val code = pairCodeInput.trim()
                pairTarget = null
                onPair(d, code) { msg, bad -> pairNote = msg; pairNoteBad = bad }
            },
            onDismiss = { pairTarget = null },
        )
    }

    // موافقة استقبال Quick Share جوه التطبيق (مفيش إشعار، ومفيش إذن إشعارات)
    QuickShareConsentSheet(g, lang)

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
                // الكود اللي التطبيق التاني بيعرضه فيه الكود والعنوان مع بعض،
                // فمسحة واحدة بتملّي الاتنين: الإضافة والاقتران بعدها دوسة واحدة.
                val link = QrScan.linkFrom(raw)
                val scannedCode = QrScan.pairCodeFrom(raw)
                val scannedEndpoint = QrScan.endpointFrom(raw)
                if (forPair) {
                    if (scannedCode != null) {
                        pairCodeInput = scannedCode
                        pairNote = ""
                        pairNoteBad = false
                        if (scannedEndpoint != null) ip = scannedEndpoint
                        true
                    } else {
                        pairNote = t("scanBadCode"); pairNoteBad = true; false
                    }
                } else {
                    if (scannedEndpoint != null) {
                        ip = scannedEndpoint
                        note = ""
                        noteBad = false
                        // نفس الكود فيه كود اقتران؟ بنملّي الخانة برضه
                        if (scannedCode != null) pairCodeInput = scannedCode
                        true
                    } else if (link != null && link.lan.isEmpty() && link.p2p == null) {
                        // حمولتنا فيها كود بس، ومفيش عنوان: نستخدم الكود ونقول السبب
                        pairCodeInput = link.code ?: ""
                        note = t("scanNoAddress"); noteBad = true; true
                    } else {
                        note = t("scanBadIp"); noteBad = true; false
                    }
                }
            }
        )
    }
}


