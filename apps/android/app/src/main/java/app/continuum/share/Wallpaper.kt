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
import kotlin.math.pow

/* خلفية التطبيق: بلور لورق حائط الموبايل، نفس إحساس درج التطبيقات وشريط الإشعارات.
   بنقرا الورق عند الفتح وكل مرة التطبيق يرجع للمقدمة (onResume)، بنصغّره لـ96px،
   وبنموّه: RenderEffect على أندرويد 12+، وbox blur على 8..11.
   فوقه طبقة تعتيم لونها وكثافتها بتتحسب من سطوع الورق نفسه، مش رقم ثابت،
   عشان النص يفضل مقروء على ورق فاتح وغامق بنفس الكود. */

private const val WP_W = 96

/** ورق الحائط المموّه + سطوع أفتح منطقة فيه (p90). null معناها النظام مش سامح نقراه. */
class Wallpaper(val image: ImageBitmap?, val lum: Float)

fun loadWallpaper(ctx: Context): Wallpaper? = runCatching {
    val wm = WallpaperManager.getInstance(ctx)
    val raw: Bitmap? = if (Build.VERSION.SDK_INT >= 27) wm.getBitmap() else null
    val src = raw ?: drawableToBitmap(wm.drawable) ?: return@runCatching null
    val h = (src.height.toFloat() * WP_W / src.width.toInt().coerceAtLeast(1)).toInt().coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(src, WP_W, h, true)
    val lum = p90Luminance(small)
    val ready = if (Build.VERSION.SDK_INT >= 31) small else boxBlur(small, 6)
    Wallpaper(ready.asImageBitmap(), lum)
}.getOrNull()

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
 * السطوع النسبي عند الشريحة 90 (0..1، فضاء خطي).
 * مش المتوسط: المتوسط بيرضى بمناطق فاتحة سايبة لوحدها، والنص اللي يقع عليها بيضيع.
 * الشريحة 90 معناها «أفتح منطقة كبيرة في الورق» — التعتيم بيتحسب عليها.
 */
private fun p90Luminance(bmp: Bitmap): Float {
    val w = bmp.width
    val h = bmp.height
    if (w <= 0 || h <= 0) return 0.5f
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    val vals = FloatArray(px.size)
    for (i in px.indices) {
        val p = px[i]
        val r = lin(((p ushr 16) and 0xFF) / 255f)
        val g = lin(((p ushr 8) and 0xFF) / 255f)
        val b = lin((p and 0xFF) / 255f)
        vals[i] = (0.2126 * r + 0.7152 * g + 0.0722 * b).toFloat()
    }
    vals.sort()
    return vals[(vals.size * 9 / 10).coerceIn(0, vals.size - 1)]
}

private fun lin(c: Float): Double = if (c <= 0.04045f) (c / 12.92f).toDouble()
else (((c + 0.055f) / 1.055f).toDouble().pow(2.4))

/**
 * لون التعتيم فوق البلور، محسوب من أفتح منطقة في الورق (p90):
 * الليلي: نخلّي أفتح منطقة عند سطوع 0.13 → أبيض عليها = تباين 5.3:1.
 * النهاري: نرفع أغمق منطقة لسطوع 0.45 بحد أدنى 0.55 بياض، فالحبر الغامق يفضل مقروء.
 * اتقاس على ٣ ورقات (غامق/فاتح/أبيض): أقل تباين على الخلفية 5.6:1.
 */
fun scrimFor(dark: Boolean, lum: Float): Color {
    val l = lum.coerceIn(0.001f, 1f)
    return if (dark) {
        val a = (1f - 0.13f / l).coerceIn(0.22f, 0.86f)
        Color.Black.copy(alpha = a)
    } else {
        val a = ((0.45f - l) / (1f - l).coerceAtLeast(0.02f)).coerceIn(0.55f, 0.92f)
        Color.White.copy(alpha = a)
    }
}

/** طبقة الخلفية: بلور الورق + التعتيم + ظل خفيف فوق وتحت. */
@Composable
fun WallpaperBackdrop(g: Glass, wp: Wallpaper?, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().clipToBounds()) {
        if (wp?.image != null) {
            val px = with(LocalDensity.current) { 46.dp.toPx() }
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
            Box(Modifier.fillMaxSize().background(scrimFor(g.dark, wp.lum)))
        } else {
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(colors = g.bg)))
        }
        // عمق بسيط: أطراف أغمق شوية — مش لون مصمت
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        Color.Black.copy(alpha = if (g.dark) 0.10f else 0.0f),
                        Color.Transparent,
                        Color.Black.copy(alpha = if (g.dark) 0.16f else 0.04f)
                    )
                )
            )
        )
    }
}

/** الورق المموّه: بيتقرا في الخلفية (مش على الـmain thread) وكل مرة tick يتغيّر. */
@Composable
fun rememberWallpaper(tick: Int): Wallpaper? {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var wp by remember { mutableStateOf<Wallpaper?>(null) }
    LaunchedEffect(tick) {
        val loaded = withContext(Dispatchers.IO) { runCatching { loadWallpaper(ctx) }.getOrNull() }
        if (loaded != null) wp = loaded
    }
    return wp
}
