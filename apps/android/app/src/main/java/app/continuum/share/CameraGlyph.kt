package app.continuum.share

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * أيقونة تبويب الكاميرا — مرسومة بالكانفس زي أيقونات الماسح في التطبيق، مش حرف
 * من الخط. دي الاختيار الأول من الخمسة اللي Amr شافهم: جسم بزوايا دائرية وعدسة
 * في النص، أهدى واحدة.
 *
 * كل المقاسات نسبة من صندوق التصميم (١٠٠٠) عشان تفضل متسقة مع أي حجم، والسُمك
 * بيتحسب من [stroke] مش من الحجم — عشان الأيقونة تفضل بنفس وزن جيرانها في الشريط.
 */
@Composable
fun CameraGlyph(
    color: Color,
    modifier: Modifier = Modifier,
    box: Dp = 21.dp,
    stroke: Dp = 1.7.dp,
) {
    Canvas(modifier.size(box)) {
        val s = size.minDimension
        fun p(v: Float) = v / 1000f * s
        val w = stroke.toPx()
        // الجسم: ١٤٠..٨٦٠ عرض، ٣٠٠..٧٧٠ ارتفاع، والعدسة ١٦٥ في النص
        drawRoundRect(
            color = color,
            topLeft = Offset(p(140f), p(300f)),
            size = Size(p(720f), p(470f)),
            cornerRadius = CornerRadius(p(80f)),
            style = Stroke(width = w),
        )
        // العدسة في النص
        drawCircle(
            color = color,
            radius = p(165f),
            center = Offset(p(500f), p(535f)),
            style = Stroke(width = w),
        )
    }
}
