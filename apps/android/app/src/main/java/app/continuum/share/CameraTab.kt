package app.continuum.share

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * تبويب الكاميرا — التصميم رقم ٣ اللي اختاره Amr: مفيش كارت ومفيش زر «امسح كود»،
 * الكاميرا هي الشاشة، والزجاج على قد ما يلزم: حبة فوق بتقول الحالة، وزرارين
 * في متناول الإبهام، وشيب صغير للعنوان.
 *
 * الكاميرا بتفتح أول ما التبويب يتفتح، والصلاحية بتتعالج في نفس الشاشة: طلب،
 * مرفوضة بشرح وطريق للإعدادات، والعنوان اليدوي دايماً متاح. الخروج من التبويب
 * بيفك الكاميرا فورًا (مفيش مستشعر ولا بطارية في الخلفية).
 */
@Composable
fun CameraTab(
    g: Glass,
    lang: String,
    active: Boolean,
    onScanned: (String) -> Unit,
    onManualEntry: () -> Unit,
) {
    val t = { key: String -> Strings.t(lang, key) }
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val motion = LocalMotion.current

    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var asked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        asked = true
    }

    // الطلب بيتبعت أول دخول للتبويب وبس، والشاشة مش بتفضل فاضية في أي حالة.
    LaunchedEffect(active) {
        if (active && !granted && !asked) ask.launch(Manifest.permission.CAMERA)
    }

    val previewView = remember {
        PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val found = remember { AtomicBoolean(false) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var front by remember { mutableStateOf(false) }
    var torch by remember { mutableStateOf(false) }

    DisposableEffect(granted, front, active) {
        if (!granted || !active) return@DisposableEffect onDispose { }
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            runCatching {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    try {
                        if (!found.get()) {
                            val text = QrScan.decode(proxy)
                            if (text != null && found.compareAndSet(false, true)) {
                                previewView.post { onScanned(text) }
                            }
                        }
                    } catch (_: Throwable) {
                        // فريم بايظ؟ اللي بعده
                    } finally {
                        proxy.close()
                    }
                }
                provider.unbindAll()
                val cam = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.Builder()
                        .requireLensFacing(
                            if (front) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                        )
                        .build(),
                    preview,
                    analysis,
                )
                camera = cam
                runCatching { cam.cameraControl.enableTorch(torch) }
            }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose {
            runCatching { future.get().unbindAll() }
            camera = null
        }
    }
    DisposableEffect(Unit) { onDispose { runCatching { executor.shutdown() } } }
    LaunchedEffect(torch) { runCatching { camera?.cameraControl?.enableTorch(torch) } }

    // الدخول كله من قيمة واحدة: الإطار بيترسم (٠ → ٠.٥)، الحبة بتنزل (٠.٢ → ١)،
    // والزرارين بيطلعوا (٠.٣٥ → ١). قيمة واحدة = مفيش تنافس بين أنيميشنات،
    // ومفيش إعادة قياس، فالحركة ناعمة على جهاز متوسط.
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        if (motion) {
            enter.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = 300f))
        } else {
            enter.animateTo(1f, tween(120))
        }
    }
    fun stage(from: Float): Float = ((enter.value - from) / (1f - from)).coerceIn(0f, 1f)
    val frameProgress = stage(0f)
    val pillProgress = stage(0.18f)
    val controlsProgress = stage(0.34f)
    val lift = (1f - controlsProgress) * 14f
    val sweep = rememberInfiniteTransition(label = "cam-sweep")
        .animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "cam-sweep-y",
        )

    // الكاميرا بقت بطاقة زجاج في وسط الشاشة، مش ملء الشاشة: نفس عيلة كروت
    // الإرسال (تدرّج أبيض خفيف + حافة ضوء + ظل ناعم)، وحواف دائرية متناظرة.
    //
    // حبة الحالة فوق البطاقة، و«اتصال بالـ IP» تحتها: البطاقة نفسها للمعاينة
    // بس (ومعاها الفلاش والتبديل لأنهم بيتلمسوا جوه الكادر).
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val cardShape = RoundedCornerShape(36.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // حبة الحالة — بره البطاقة، فوقها
            Box(
                Modifier
                    .offset(y = (6 * (1f - pillProgress)).dp)
                    .graphicsLayer { alpha = pillProgress }
                    .clip(RoundedCornerShape(30.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(30.dp))
                    .padding(horizontal = 18.dp, vertical = 9.dp),
            ) {
                Text(
                    t("cameraLive"),
                    color = g.ink.copy(alpha = 0.9f),
                    fontSize = 13.sp,
                )
            }
            Spacer(Modifier.height(10.dp))

            Box(
                Modifier.fillMaxWidth(0.86f)
                    .aspectRatio(0.98f)
                    .graphicsLayer {
                        // البطاقة بتطلع من تحت (ناحية أيقونة الكاميرا) وتكبر لمكانها
                        val s = 0.55f + 0.45f * enter.value
                        scaleX = s; scaleY = s
                        alpha = enter.value
                        transformOrigin = TransformOrigin(0.5f, 1.35f)
                    }
                    .shadow(22.dp, cardShape, clip = false,
                        ambientColor = Color.Black.copy(alpha = if (g.dark) 0.45f else 0.10f),
                        spotColor = Color.Black.copy(alpha = if (g.dark) 0.30f else 0.06f))
                    .clip(cardShape)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.White.copy(alpha = if (g.dark) 0.085f else 0.72f),
                                Color.White.copy(alpha = if (g.dark) 0.035f else 0.45f),
                                Color.White.copy(alpha = if (g.dark) 0.055f else 0.55f)
                            )
                        )
                    )
                    .border(1.dp, Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = if (g.dark) 0.34f else 0.95f),
                            Color.White.copy(alpha = if (g.dark) 0.05f else 0.30f),
                            Color.White.copy(alpha = if (g.dark) 0.20f else 0.70f)
                        )
                    ), cardShape)
            ) {
                // المحتوى جوه البطاقة: المعاينة بتتقصّ على نفس الحواف
                Box(Modifier.fillMaxSize().clip(cardShape)) {
                    if (granted) {
                        AndroidView(modifier = Modifier.fillMaxSize(), factory = { previewView })
                        // إطار المسح + خط الفحص
                        Canvas(Modifier.fillMaxSize()) {
                            val side = minOf(size.width, size.height) * 0.70f
                            val left = (size.width - side) / 2f
                            val top = (size.height - side) / 2f
                            val arm = side * 0.16f
                            val sw = 2.6.dp.toPx()
                            val r = 22.dp.toPx()
                            val c = Color.White.copy(alpha = 0.92f * frameProgress)
                            fun corner(x: Float, y: Float, sx: Float, sy: Float) {
                                drawLine(c, Offset(x, y + sy * arm), Offset(x, y), sw)
                                drawLine(c, Offset(x, y), Offset(x + sx * arm, y), sw)
                            }
                            corner(left + r, top, 1f, 1f)
                            corner(left + side - r, top, -1f, 1f)
                            corner(left + r, top + side, 1f, -1f)
                            corner(left + side - r, top + side, -1f, -1f)
                            if (motion) {
                                val y = top + side * sweep.value
                                drawLine(
                                    g.teal.copy(alpha = 0.30f), Offset(left + r, y),
                                    Offset(left + side - r, y), 2.dp.toPx(),
                                )
                            }
                        }
                    } else {
                        // حالة الصلاحية: نفس الشاشة، مفيش صفحة ميتة
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                if (!asked) t("cameraAsk") else t("cameraDenied"),
                                color = g.ink, fontSize = 15.sp, textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(14.dp))
                            Button(
                                onClick = {
                                    if (!asked) ask.launch(Manifest.permission.CAMERA)
                                    else openCameraSettings(ctx)
                                },
                            ) { Text(if (!asked) t("cameraAllow") else t("openSettings")) }
                        }
                    }

                    // الفلاش على اليمين، والتبديل على الشمال — جوه الكادر،
                    // لأنهم بيتلمسوا وإيدك على الكاميرا.
                    Box(
                        Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 14.dp)
                            .offset(y = lift.dp)
                            .graphicsLayer { alpha = controlsProgress },
                    ) {
                        RoundGlass(g, { torch = !torch }) {
                            Text("\u26a1", color = if (torch) g.teal else g.ink, fontSize = 20.sp)
                        }
                    }
                    Box(
                        Modifier.align(Alignment.BottomStart).padding(start = 14.dp, bottom = 14.dp)
                            .offset(y = lift.dp)
                            .graphicsLayer { alpha = controlsProgress },
                    ) {
                        RoundGlass(g, { front = !front }) {
                            Text("\u21ba", color = g.ink, fontSize = 20.sp)
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // العنوان اليدوي — تحت البطاقة
            Box(
                Modifier
                    .offset(y = (6 * (1f - controlsProgress)).dp)
                    .graphicsLayer { alpha = controlsProgress }
                    .clip(RoundedCornerShape(30.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(30.dp))
                    .clickable { onManualEntry() }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(t("addByIp"), color = g.ink.copy(alpha = 0.85f), fontSize = 12.5.sp)
            }
        }
    }
}

@Composable
private fun RoundGlass(g: Glass, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(52.dp).clip(CircleShape)
            .background(Color.White.copy(alpha = 0.12f))
            .border(1.dp, Color.White.copy(alpha = 0.18f), CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** إعدادات التطبيق: المسار الوحيد لفتح صلاحية الكاميرا بعد الرفض. */
private fun openCameraSettings(ctx: Context) {
    runCatching {
        ctx.startActivity(
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
