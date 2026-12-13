@file:OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)

package app.continuum.share

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight

/* الخطوط مضمّنة جوه التطبيق، مرخّصة للتضمين (SIL Open Font License):
   Inter — بديل SF Pro للحروف اللاتينية والأرقام.
   Noto Sans Arabic — خط عربي عالي الجودة بنفس المقاسات والأوزان.
   مش خط النظام، ومش بنعتمد على وجود خط على جهاز المستخدم. */
private fun vf(res: Int, w: Int, style: FontStyle = FontStyle.Normal) = Font(
    res,
    weight = FontWeight(w),
    style = style,
    variationSettings = FontVariation.Settings(FontVariation.weight(w))
)

val InterFamily = FontFamily(
    vf(R.font.inter, 400),
    vf(R.font.inter, 500),
    vf(R.font.inter, 600),
    vf(R.font.inter, 700)
)

val ArabicFamily = FontFamily(
    vf(R.font.noto_sans_arabic, 400),
    vf(R.font.noto_sans_arabic, 500),
    vf(R.font.noto_sans_arabic, 600),
    vf(R.font.noto_sans_arabic, 700)
)

fun appFont(lang: String) = if (lang == "ar") ArabicFamily else InterFamily
