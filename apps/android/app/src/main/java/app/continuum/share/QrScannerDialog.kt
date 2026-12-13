package app.continuum.share

import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/* نافذة المسح: زجاج بنفس توكنز التطبيق، والكاميرا جوّاها (CameraX) — مفيش شاشة جاهزة
   ولا Activity برّه. الفك بيحصل على ثريد واحد من فريمات ImageAnalysis، وأول قراءة
   صح بتقفل النافذة مرة واحدة (debounce بـAtomicBoolean). */

private class CamHolder {
    var provider: ProcessCameraProvider? = null
    var analysis: ImageAnalysis? = null
    var camera: Camera? = null
}

@Composable
fun QrScannerDialog(
    g: Glass,
    title: String,
    hint: String,
    flashLabel: String,
    closeLabel: String,
    onClose: () -> Unit,
    onResult: (String) -> Boolean
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val cam = remember { CamHolder() }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val found = remember { AtomicBoolean(false) }

    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }
    val anim by animateFloatAsState(if (visible) 1f else 0f, tween(180), label = "qr-in")

    var torch by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }

    fun dismiss() {
        if (!visible) return
        visible = false
        scope.launch { delay(170); onClose() }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { cam.provider?.unbindAll() }
            runCatching { cam.analysis?.clearAnalyzer() }
            runCatching { executor.shutdown() }
        }
    }
    LaunchedEffect(torch) {
        runCatching { cam.camera?.cameraControl?.enableTorch(torch) }
    }

    Dialog(
        onDismissRequest = { dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp)
                    .graphicsLayer {
                        alpha = anim
                        scaleX = 0.96f + 0.04f * anim
                        scaleY = 0.96f + 0.04f * anim
                    }
                    .shadow(
                        26.dp, RoundedCornerShape(32.dp), clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.45f),
                        spotColor = Color.Black.copy(alpha = 0.35f)
                    )
                    .clip(RoundedCornerShape(32.dp))
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.White.copy(alpha = if (g.dark) 0.10f else 0.85f),
                                Color.White.copy(alpha = if (g.dark) 0.05f else 0.62f)
                            )
                        )
                    )
                    .border(
                        1.dp,
                        Brush.linearGradient(
                            listOf(
                                Color.White.copy(alpha = if (g.dark) 0.34f else 0.95f),
                                Color.White.copy(alpha = if (g.dark) 0.08f else 0.35f),
                                Color.White.copy(alpha = if (g.dark) 0.22f else 0.7f)
                            )
                        ),
                        RoundedCornerShape(32.dp)
                    )
                    .padding(14.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 6.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(title, color = g.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(hint, color = g.mute, fontSize = 11.5.sp, modifier = Modifier.weight(1f))
                    Box(
                        Modifier.size(34.dp).clip(CircleShape)
                            .background(Color.White.copy(alpha = if (g.dark) 0.10f else 0.55f))
                            .clickable { dismiss() },
                        contentAlignment = Alignment.Center
                    ) { GlyphClose(g.ink) }
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier.fillMaxWidth().height(380.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color.Black)
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { c ->
                            val view = PreviewView(c)
                            view.scaleType = PreviewView.ScaleType.FILL_CENTER
                            val future = ProcessCameraProvider.getInstance(c)
                            future.addListener({
                                runCatching {
                                    val provider = future.get()
                                    val preview = Preview.Builder().build()
                                    preview.setSurfaceProvider(view.surfaceProvider)
                                    val analysis = ImageAnalysis.Builder()
                                        .setBackpressureStrategy(
                                            ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                                        )
                                        .build()
                                    analysis.setAnalyzer(executor) { proxy ->
                                        try {
                                            if (!found.get()) {
                                                val text = QrScan.decode(proxy)
                                                if (text != null &&
                                                    found.compareAndSet(false, true)
                                                ) {
                                                    view.post {
                                                        val ok = onResult(text)
                                                        if (ok) {
                                                            // أول قراءة مقبولة: نقفل مرة واحدة
                                                            dismiss()
                                                        } else {
                                                            // كود مش مفهوم؟ بنرجّع المسح شغّال
                                                            // بعد شوية بدل ما نقفل على غلط
                                                            view.postDelayed(
                                                                { found.set(false) }, 1500
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        } catch (e: Exception) {
                                            // فريم بايظ؟ بنكمّل على اللي بعده
                                        } finally {
                                            proxy.close()
                                        }
                                    }
                                    provider.unbindAll()
                                    cam.provider = provider
                                    cam.analysis = analysis
                                    cam.camera = provider.bindToLifecycle(
                                        owner, CameraSelector.DEFAULT_BACK_CAMERA,
                                        preview, analysis
                                    )
                                }.onFailure { note = it.message ?: "" }
                            }, ContextCompat.getMainExecutor(c))
                            view
                        }
                    )
                    // إطار المسح: تعتيم برّه، وحواف مضيئة
                    Canvas(Modifier.fillMaxSize()) {
                        val side = minOf(size.width, size.height) * 0.66f
                        val left = (size.width - side) / 2f
                        val top = (size.height - side) / 2f
                        val scrim = Color.Black.copy(alpha = 0.34f)
                        drawRect(scrim, size = Size(size.width, top))
                        drawRect(
                            scrim, topLeft = Offset(0f, top + side),
                            size = Size(size.width, size.height - top - side)
                        )
                        drawRect(scrim, topLeft = Offset(0f, top), size = Size(left, side))
                        drawRect(
                            scrim, topLeft = Offset(left + side, top),
                            size = Size(size.width - left - side, side)
                        )
                        drawRoundRect(
                            Color.White.copy(alpha = 0.30f),
                            topLeft = Offset(left, top),
                            size = Size(side, side),
                            cornerRadius = CornerRadius(26.dp.toPx()),
                            style = Stroke(width = 1.2.dp.toPx())
                        )
                        val arm = side * 0.18f
                        val sw = 3.dp.toPx()
                        val c = Color.White.copy(alpha = 0.95f)
                        val r = 26.dp.toPx()
                        // الزوايا الأربع: كل زاوية خطين، منحنية شوية
                        drawLine(c, Offset(left + r, top), Offset(left + r + arm, top), sw)
                        drawLine(c, Offset(left, top + r), Offset(left, top + r + arm), sw)
                        drawLine(c, Offset(left + side - r, top), Offset(left + side - r - arm, top), sw)
                        drawLine(c, Offset(left + side, top + r), Offset(left + side, top + r + arm), sw)
                        drawLine(c, Offset(left + r, top + side), Offset(left + r + arm, top + side), sw)
                        drawLine(c, Offset(left, top + side - r), Offset(left, top + side - r - arm), sw)
                        drawLine(
                            c, Offset(left + side - r, top + side),
                            Offset(left + side - r - arm, top + side), sw
                        )
                        drawLine(
                            c, Offset(left + side, top + side - r),
                            Offset(left + side, top + side - r - arm), sw
                        )
                    }
                    if (note.isNotEmpty()) {
                        Text(
                            note, color = g.rose, fontSize = 12.sp,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        Modifier.clip(CircleShape)
                            .background(
                                Color.White.copy(
                                    alpha = if (torch) 0.22f else if (g.dark) 0.10f else 0.55f
                                )
                            )
                            .clickable { torch = !torch }
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            GlyphBolt(if (torch) g.ink else g.mute)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                flashLabel,
                                color = if (torch) g.ink else g.mute,
                                fontSize = 12.5.sp
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Text(closeLabel, color = g.mute.copy(alpha = 0.8f), fontSize = 11.5.sp)
                }
            }
        }
    }
}

/* أيقونة قفل صغيرة (X) — مرسومة بالكانفس زي باقي أيقونات التطبيق. */
@Composable
private fun GlyphClose(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val s = 1.8.dp.toPx()
        drawLine(color, Offset(0f, 0f), Offset(size.width, size.height), s)
        drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), s)
    }
}

/* أيقونة الفلاش (برق) — مرسومة بالكانفس. */
@Composable
private fun GlyphBolt(color: Color) {
    Canvas(Modifier.size(13.dp)) {
        val w = size.width
        val h = size.height
        val p = androidx.compose.ui.graphics.Path().apply {
            moveTo(w * 0.58f, 0f)
            lineTo(w * 0.16f, h * 0.56f)
            lineTo(w * 0.46f, h * 0.56f)
            lineTo(w * 0.38f, h)
            lineTo(w * 0.84f, h * 0.40f)
            lineTo(w * 0.52f, h * 0.40f)
            close()
        }
        drawPath(p, color)
    }
}
