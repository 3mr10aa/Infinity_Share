package app.continuum.share

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.random.Random

/**
 * كود الاقتران: **واحد للتطبيق كله، ومفتوح طول ما التطبيق شغال**.
 *
 * قبل كده كان الكود بيتولّد جوه شاشة الاستقبال وبس، وبيتقفل أول ما تسيبها —
 * يعني جهازين لسه متسطّبين ما كانش عندهم كود غير لو المستخدم واقف بالظبط على
 * شاشة الاستقبال في التاني. ده اللي كان بيخلي «دوس إرسال» توصل لخانة فاضية
 * ومفيش كود يتكتب فيها.
 *
 * ونفس الكود بيتصرف لما الاقتران ينجح (النواة بتحرقه)، فالسطر اللي على الشاشة
 * كان بيفضل يعرض كود ميت. [newCode] بيتنادى بعد كل اقتران ناجح، فالشاشة بتعرض
 * كود شغال دايمًا.
 */
object PairWindow {
    var code by mutableStateOf<String?>(null)
        private set

    fun newCode(): String {
        val c = String.format("%06d", Random.nextInt(0, 1000000))
        code = c
        return c
    }

    fun clear() {
        code = null
    }
}

/**
 * نافذة اقتران واحدة، بتستخدم في تاب الأجهزة وفي تاب الإرسال — نفس الكلام ونفس
 * السلوك. بتقول اسم الجهاز، وبتقول الكود فين، ولو الجهاز مالوش عنوان اقتران
 * بتقول السبب بدل ما الزرار يعمل حاجة من غير ما يقول.
 */
@Composable
fun PairDeviceDialog(
    g: Glass,
    lang: String,
    device: Device,
    input: String,
    onInput: (String) -> Unit,
    note: String,
    noteBad: Boolean,
    myCode: String?,
    onScan: (() -> Unit)? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    fun t(k: String) = Strings.t(lang, k)
    val shape = RoundedCornerShape(30.dp)
    val dark = g.dark
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (dark) 0.52f else 0.28f)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 42.dp)
                    .shadow(
                        30.dp, shape, clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.5f),
                        spotColor = Color.Black.copy(alpha = 0.45f)
                    )
                    .clip(shape)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.White.copy(alpha = if (dark) 0.14f else 0.90f),
                                Color.White.copy(alpha = if (dark) 0.055f else 0.66f)
                            )
                        )
                    )
                    .border(
                        1.dp,
                        Brush.linearGradient(
                            listOf(
                                Color.White.copy(alpha = if (dark) 0.34f else 0.95f),
                                Color.White.copy(alpha = if (dark) 0.08f else 0.35f),
                                Color.White.copy(alpha = if (dark) 0.22f else 0.7f)
                            )
                        ),
                        shape
                    )
                    .padding(20.dp)
            ) {
                // سطر واحد: العنوان في النص، والخروج من فوق على الطرف
                Box(Modifier.fillMaxWidth()) {
                    Text(
                        t("pair") + " · " + device.alias.ifBlank { device.deviceId.take(8) },
                        color = g.ink, fontWeight = FontWeight.Bold, fontSize = 19.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 34.dp)
                            .align(Alignment.Center)
                    )
                    Box(
                        Modifier.size(34.dp).clip(CircleShape)
                            .background(Color.White.copy(alpha = if (dark) 0.10f else 0.55f))
                            .clickable { onDismiss() }
                            .align(Alignment.TopEnd),
                        contentAlignment = Alignment.Center
                    ) { GlyphClose(g.ink) }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    t("enterCode"), color = g.mute, fontSize = 13.5.sp,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                )
                myCode?.let {
                    Spacer(Modifier.height(16.dp))
                    // الكود بتاعي: بلوك لوحده، الرقم هو أوضح حاجة في النافذة
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        g.teal.copy(alpha = if (dark) 0.10f else 0.16f),
                                        Color.White.copy(alpha = if (dark) 0.03f else 0.55f)
                                    )
                                )
                            )
                            .border(1.dp, g.teal.copy(alpha = 0.32f), RoundedCornerShape(22.dp))
                            .padding(vertical = 14.dp, horizontal = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(t("yourCode"), color = g.mute, fontSize = 11.5.sp)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            it, color = g.teal, fontSize = 40.sp, fontWeight = FontWeight.Bold,
                            letterSpacing = 8.sp
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                OutlinedTextField(
                    value = input, onValueChange = onInput,
                    label = { Text(t("pairCode")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    trailingIcon = onScan?.let { cb -> { ScanButton(g, cb) } }
                )
                if (note.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(note, color = if (noteBad) g.rose else g.mute, fontSize = 12.sp)
                }
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onConfirm,
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = g.teal,
                        contentColor = if (dark) Color(0xFF06110F) else Color.White
                    ),
                    modifier = Modifier.fillMaxWidth().height(56.dp)
                ) { Text(t("pair"), fontSize = 17.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}
