package app.continuum.share

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/* خلفية التطبيق: بلور لورق حائط الموبايل، نفس إحساس درج التطبيقات وشريط الإشعارات.
   بنقرا الورق عند الفتح وكل مرة التطبيق يرجع للمقدمة (onResume)، بنصغّره لـ64px،
   وبنموّه: RenderEffect على أندرويد 12+، وbox blur على 8..11.
   فوقه طبقة تعتيم لونها وكثافتها بتتحسب من سطوع الورق نفسه، مش رقم ثابت،
   عشان النص يفضل مقروء على ورق فاتح وغامق بنفس الكود. */

private const val WP_W = 64

/** ملف كاش صغير (64px عرضًا) لآخر ورق حائط مقروء + سطوعه. */
private const val CACHE_FILE = "wallpaper-cache.png"
private const val CACHE_LUMA = "wallpaperCacheLuma"
private const val APP_PREFS = "infinity"

/**
 * آخر ورق اتحمّل في نفس العملية.
 *
 * الورق بيتقرا في الخلفية، وأول فريم كان بيترسم من غير طبقة خلفية خالص — ولإن نافذة
 * التطبيق مش translucent في الواقع، الفريم ده كان بيطلع أسود (نفس العيب اللي الوصف
 * اللي فوق بيحكيه). الكاش ده بيدي أول فريم خلفية جاهزة بدل الأسود.
 */
@Volatile
private var memoryCache: Wallpaper? = null

/** ورق الحائط المموّه + سطوع أفتح منطقة فيه (p90 في sRGB). null معناها النظام مش سامح نقراه. */
class Wallpaper(val image: ImageBitmap?, val luma: Float)

@Suppress("DEPRECATION")
fun loadWallpaper(ctx: Context): Wallpaper? = runCatching {
    val wm = WallpaperManager.getInstance(ctx)
    // getDrawable() متاح من API 1؛ بنحوّله لـBitmap بنفسنا (مفيش getBitmap)
    val src = drawableToBitmap(wm.drawable) ?: return@runCatching null
    val h = (src.height.toFloat() * WP_W / src.width.toInt().coerceAtLeast(1)).toInt().coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(src, WP_W, h, true)
    val luma = p90Luma(small)
    val ready = if (Build.VERSION.SDK_INT >= 31) small else boxBlur(small, 18)
    Wallpaper(ready.asImageBitmap(), luma).also { wp ->
        memoryCache = wp
        saveCache(ctx, ready, luma)
    }
}.getOrNull()

/** بيحفظ البلور الصغير على القرص عشان التشغيل الجاي يبدأ بخلفية جاهزة مش أسود. */
private fun saveCache(ctx: Context, bitmap: Bitmap, luma: Float) {
    runCatching {
        java.io.File(ctx.cacheDir, CACHE_FILE).outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        ctx.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
            .edit().putFloat(CACHE_LUMA, luma).apply()
    }
}

/**
 * آخر ورق معروف من غير أي قراءة جديدة: من الذاكرة، وإلا من الكاش على القرص.
 * مفيش صلاحيات ومفيش WallpaperManager هنا — ملف ٦٤px في cacheDir التطبيق.
 */
fun cachedWallpaper(ctx: Context): Wallpaper? {
    memoryCache?.let { return it }
    return runCatching {
        val file = java.io.File(ctx.cacheDir, CACHE_FILE)
        if (!file.isFile) return null
        val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath) ?: return null
        val luma = ctx.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
            .getFloat(CACHE_LUMA, 0.5f)
        Wallpaper(bitmap.asImageBitmap(), luma).also { memoryCache = it }
    }.getOrNull()
}

private fun drawableToBitmap(d: Drawable?): Bitmap? {
    if (d == null) return null
    if (d is BitmapDrawable) d.bitmap?.let { return it }
    val w = d.intrinsicWidth.takeIf { it > 0 } ?: 1080
    val h = d.intrinsicHeight.takeIf { it > 0 } ?: 1920
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    d.setBounds(0, 0, c.width, c.height)
    d.draw(c)
    return bmp
}


/** box blur على 96px: كفاية لأندرويد 8..11 اللي ماعندهوش RenderEffect. */
private fun boxBlur(src: Bitmap, radius: Int): Bitmap {
    val w = src.width
    val h = src.height
    if (w <= 0 || h <= 0) return src
    val px = IntArray(w * h)
    src.getPixels(px, 0, w, 0, 0, w, h)
    val tmp = IntArray(w * h)
    repeat(3) {
        boxPass(px, tmp, w, h, radius, true)
        boxPass(tmp, px, w, h, radius, false)
    }
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    out.setPixels(px, 0, w, 0, 0, w, h)
    return out
}

private fun boxPass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
    val div = 2 * r + 1
    for (y in 0 until h) {
        for (x in 0 until w) {
            var a = 0; var rr = 0; var gg = 0; var bb = 0
            for (k in -r..r) {
                val xx = if (horizontal) (x + k).coerceIn(0, w - 1) else x
                val yy = if (horizontal) y else (y + k).coerceIn(0, h - 1)
                val p = src[yy * w + xx]
                a += (p ushr 24) and 0xFF
                rr += (p ushr 16) and 0xFF
                gg += (p ushr 8) and 0xFF
                bb += p and 0xFF
            }
            dst[y * w + x] = ((a / div) shl 24) or ((rr / div) shl 16) or ((gg / div) shl 8) or (bb / div)
        }
    }
}

/**
 * الشريحة 90 لسطوع الورق (luma في فضاء sRGB، 0..1).
 * مش المتوسط: المتوسط بيرضى بمناطق فاتحة سايبة لوحدها، والنص اللي يقع عليها بيضيع.
 * ومش الفضاء الخطي: المزج على الشاشة بيحصل على القيم المشفّرة (sRGB) مش على الضوء الخطي،
 * فالرقم اللي بيتحسب عليه التعتيم لازم يكون من نفس الفضاء اللي المزج بيحصل فيه.
 */
private fun p90Luma(bmp: Bitmap): Float {
    val w = bmp.width
    val h = bmp.height
    if (w <= 0 || h <= 0) return 0.5f
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    val vals = FloatArray(px.size)
    for (i in px.indices) {
        val p = px[i]
        val r = ((p ushr 16) and 0xFF) / 255f
        val g = ((p ushr 8) and 0xFF) / 255f
        val b = (p and 0xFF) / 255f
        vals[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
    }
    vals.sort()
    return vals[(vals.size * 9 / 10).coerceIn(0, vals.size - 1)]
}

/**
 * لون التعتيم فوق البلور، محسوب في فضاء sRGB (نفس الفضاء اللي المزج بيحصل فيه).
 * الليلي: بنخفّض أفتح منطقة لسطوع خطي 0.13 → 0.395 في sRGB → أبيض عليها = 5.3:1.
 * النهاري: بنرفع أغمق منطقة لسطوع خطي 0.45 → 0.70 في sRGB → حبر غامق = 7:1+.
 * اتقاس على ٣ ورقات (غامق 0.15 / فاتح 0.50 / أبيض 0.96 في sRGB).
 */
/* التعتيم المسطّح مرفوض كأساس: صفر (شفاف تمامًا).
   بدله فينييت أسود هادي: 0.06 في النص لحد 0.18 عند الحواف.
   لو الورق الفاتح طلع صعب في القراءة، الرقمين دول هما اللي بيتحركوا — مش التعتيم. */
private const val SCRIM_TARGET = 0f
/* تينت أسود خفيف جدًا وموحّد فوق البلور، قبل الفينييت */
private const val TINT_ALPHA = 0.12f
private const val VIGNETTE_CENTER = 0.06f
private const val VIGNETTE_EDGE = 0.18f

fun scrimFor(dark: Boolean, luma: Float): Color {
    if (SCRIM_TARGET <= 0f) return Color.Transparent
    val w = luma.coerceIn(0.02f, 1f)
    return if (dark) {
        val a = (1f - 0.395f / w).coerceIn(0.10f, 0.72f)
        Color.Black.copy(alpha = a)
    } else {
        val a = ((0.70f - w) / (1f - w).coerceAtLeast(0.02f)).coerceIn(0.30f, 0.92f)
        Color.White.copy(alpha = a)
    }
}

/** طبقة الخلفية: بلور الورق + التعتيم + ظل خفيف فوق وتحت. */
@Composable
fun WallpaperBackdrop(g: Glass, wp: Wallpaper?, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().clipToBounds()) {
        // بنرسم الورق المموّه دايمًا، حتى لو النظام بيقول إنه بيعمل تمويه ورا النافذة:
        // نافذة التطبيق مش translucent، فلو ماعندناش طبقة اللي بيبان هو أسود،
        // وده بالظبط العيب اللي بنصلحه. الشكل واحد في الحالتين، ومفيش تعتيم.
        if (wp?.image != null) {
            val px = with(LocalDensity.current) { 140.dp.toPx() }
            Image(
                bitmap = wp.image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().then(
                    if (Build.VERSION.SDK_INT >= 31) Modifier.graphicsLayer {
                        renderEffect = android.graphics.RenderEffect
                            .createBlurEffect(px, px, android.graphics.Shader.TileMode.CLAMP)
                            .asComposeRenderEffect()
                        scaleX = 1.08f
                        scaleY = 1.08f
                    } else Modifier
                )
            )
            Box(Modifier.fillMaxSize().background(scrimFor(g.dark, wp.luma)))
        } else {
            // مفيش ورق مقروء؟ مفيش أي خلفية من عندنا: ورق الحائط الحقيقي بيبان من الشباك
            // (windowShowWallpaper في الثيم)، فمفيش خلفية غامقة بديلة.
        }
        // تينت أسود موحّد خفيف جدًا: يهدّي الورق من غير ما يبقى تعتيم
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = TINT_ALPHA)))
        // فينييت: أغمق عند الحواف وأفتح في النص، بشفافية إجمالية منخفضة.
        // مش تعتيم مسطّح — ده اللي بيدّي الإحساس بالفخامة من غير ما يغطّي الورق.
        Box(
            Modifier.fillMaxSize().background(
                Brush.radialGradient(
                    colorStops = arrayOf(
                        0.0f to Color.Black.copy(alpha = VIGNETTE_CENTER),
                        0.55f to Color.Black.copy(alpha = (VIGNETTE_CENTER + VIGNETTE_EDGE) / 2f),
                        1.0f to Color.Black.copy(alpha = VIGNETTE_EDGE)
                    ),
                    radius = Float.POSITIVE_INFINITY
                )
            )
        )
    }
}

/** تينت طبقة الزجاج الأساسية: أسود بشفافية ٦٠٪ (ألفا ٠٫٤٠) — الورق بيفضل باين من وراه */
private const val GLASS_TINT = 0.40f

/**
 * سطح الزجاج الواحد للتطبيق: طبقة واحدة تحت كل حاجة (مش كروت).
 * ده الـbase layer: أول عنصر في جذر التطبيق، وتحته مفيش حاجة — كل المحتوى بيتحط فوقه.
 * ورق حائط مضبب بدرجة أقوى + تينت أسود ٠٫٤٠ (شفافية ٦٠٪) + لمعة ضوء هادية ٨٪
 * من فوق + حافة شعرية علوية.
 * لو قراءة الورق فشلت، التينت بيفضل يبان فوق ورق الحائط اللي النظام بيرسمه
 * (البلور مش متاح ساعتها) — ومفيش أي رجوع لخلفية معتمة.
 * البلور بيتحسب مرة واحدة على صورة الورق المصغّرة وقت القراءة، مش كل فريم.
 */
@Composable
fun AppGlassLayer(g: Glass, wp: Wallpaper?, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().clipToBounds()) {
        WallpaperBackdrop(g, wp)
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            // الزجاج: تينت أسود بشفافية ٦٠٪ — مش طبقة فوق المحتوى، ده أساس كل حاجة
            drawRect(Color.Black.copy(alpha = GLASS_TINT))
            // لمعة ضوء هادية من فوق (٨٪)
            drawRect(
                Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = 0.08f), Color.Transparent),
                    startY = 0f,
                    endY = size.height * 0.42f
                )
            )
            // حافة شعرية علوية
            drawLine(
                color = Color.White.copy(alpha = if (g.dark) 0.18f else 0.28f),
                start = Offset(0f, 0f),
                end = Offset(size.width, 0f),
                strokeWidth = 1.dp.toPx()
            )
        }
    }
}

/** الورق المموّه: بيتقرا في الخلفية (مش على الـmain thread) وكل مرة tick يتغيّر. */
@Composable
fun rememberWallpaper(tick: Int): Wallpaper? {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // أول قيمة بتيجي من الكاش فورًا — مش null — عشان أول فريم ما يطلعش من غير خلفية.
    var wp by remember { mutableStateOf(cachedWallpaper(ctx)) }
    LaunchedEffect(tick) {
        val loaded = withContext(Dispatchers.IO) { runCatching { loadWallpaper(ctx) }.getOrNull() }
        if (loaded != null) wp = loaded
    }
    return wp
}
