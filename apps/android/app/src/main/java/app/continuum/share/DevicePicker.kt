package app.continuum.share

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

/**
 * قائمة اختيار الجهاز: سطح زجاجي بلغة التطبيق، نجمة مفضلة لكل جهاز،
 * وكارت منفصل للأجهزة المفضلة تحت كارت الاختيار (دوسة واحدة = إرسال فوري).
 *
 * المفضلة بتتحفظ في نفس SharedPreferences بمفتاح واحد (`favDevices`)،
 * والقراءة بتعدي على حالة Compose عشان النجمة تتغير في نفس اللحظة.
 */
object Favorites {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("infinity", Context.MODE_PRIVATE)

    /** الأجهزة المفضلة — حالة Compose عشان النجمة والكارت يتحدّثوا فورًا. */
    var ids by mutableStateOf<List<String>>(emptyList())
        private set

    fun load(ctx: Context) {
        val raw = prefs(ctx).getString("favDevices", "") ?: ""
        ids = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun has(id: String) = ids.contains(id)

    /** بترجّع الحالة الجديدة (مفضّل ولا لأ). */
    fun toggle(ctx: Context, id: String): Boolean {
        val next = if (ids.contains(id)) ids - id else ids + id
        ids = next
        prefs(ctx).edit().putString("favDevices", next.joinToString(",")).apply()
        return next.contains(id)
    }
}

/** النجمة: `☆` باهتة لما مش مفضّل، `★` بلون teal لما مفضّل، بمساحة لمس ٤٠dp. */
@Composable
fun FavStar(g: Glass, favorite: Boolean, onToggle: () -> Unit) {
    val scale by animateFloatAsState(
        targetValue = if (favorite) 1f else 0.92f,
        animationSpec = tween(180),
        label = "fav-star",
    )
    Box(
        Modifier.size(40.dp).clip(CircleShape).clickable { onToggle() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (favorite) "★" else "☆",
            color = if (favorite) g.teal else g.mute,
            fontSize = 20.sp,
            modifier = Modifier.scale(scale),
        )
    }
}

/** مربّع أول حرف من اسم الجهاز. */
@Composable
private fun DeviceAvatar(g: Glass, alias: String, size: Int) {
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape((size / 3.6f).dp)).background(g.panelStrong),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            alias.trim().take(1).uppercase().ifEmpty { "?" },
            color = g.ink.copy(alpha = 0.72f),
            fontSize = (size / 2.6f).sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun PresenceDot(g: Glass, presence: String) {
    val color = when (presence) {
        "online-nearby" -> g.ok
        "online-remote" -> g.cyan
        "nearby-unpaired" -> g.rose
        else -> g.mute.copy(alpha = 0.55f)
    }
    Box(Modifier.size(6.dp).clip(CircleShape).background(color))
}

/**
 * السطح المنسدل. لازم يتحط جوه نفس الـBox اللي فيه الزر، وبعد ما نقيس الزر
 * عشان نعرف العرض والارتفاع.
 */
@Composable
fun DevicePickerMenu(
    g: Glass,
    lang: String,
    devices: List<Device>,
    selectedId: String?,
    expanded: Boolean,
    widthDp: Int,
    offsetY: Int,
    onDismiss: () -> Unit,
    onPick: (Device) -> Unit,
    onToggleFav: (Device) -> Unit,
) {
    val ctx = LocalContext.current
    if (!expanded) return
    Popup(
        alignment = Alignment.TopStart,
        offset = IntOffset(0, offsetY),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier
                .widthIn(min = widthDp.dp, max = widthDp.dp)
                .heightIn(max = 340.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = RoundedCornerShape(22.dp),
                    ambientColor = Color.Black.copy(alpha = if (g.dark) 0.34f else 0.12f),
                    spotColor = Color.Black.copy(alpha = if (g.dark) 0.34f else 0.12f),
                )
                .clip(RoundedCornerShape(22.dp))
                .background(
                    if (g.dark) Color(0xFF0F1115).copy(alpha = 0.94f)
                    else Color.White.copy(alpha = 0.90f)
                )
                .border(
                    width = 1.dp,
                    color = if (g.dark) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.92f),
                    shape = RoundedCornerShape(22.dp),
                )
                .verticalScroll(rememberScrollState())
                .padding(vertical = 6.dp),
        ) {
            devices.forEach { d ->
                val isSelected = d.deviceId == selectedId
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (isSelected) g.teal.copy(alpha = 0.08f) else Color.Transparent)
                        .clickable { onPick(d) }
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DeviceAvatar(g, d.alias, 44)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            d.alias.ifBlank { d.deviceId.take(8) },
                            color = if (isSelected) g.teal else g.ink,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PresenceDot(g, d.presence)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                presenceText(lang, d),
                                color = g.mute,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FavStar(g, Favorites.has(d.deviceId)) { onToggleFav(d) }
                }
            }
        }
    }
}

/** صف مفضّل مدمج: دوسة واحدة = إرسال فوري، ودوسة النجمة بتشيله من غير إرسال. */
@Composable
private fun FavoriteRow(
    g: Glass,
    lang: String,
    d: Device,
    onSend: (Device) -> Unit,
    onToggleFav: (Device) -> Unit,
) {
    val reachable = d.sendTarget != null
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onSend(d) }
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceAvatar(g, d.alias, 40)
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(
                d.alias.ifBlank { d.deviceId.take(8) },
                color = if (reachable) g.ink else g.ink.copy(alpha = 0.6f),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                PresenceDot(g, d.presence)
                Spacer(Modifier.width(6.dp))
                Text(
                    presenceText(lang, d) + protoText(lang, d),
                    color = g.mute.copy(alpha = if (reachable) 1f else 0.6f),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        FavStar(g, true) { onToggleFav(d) }
    }
}

/**
 * كارت المفضلة — منفصل تحت كارت الاختيار. بيختفي خالص لو مفيش مفضلة.
 * دوسة صف = يختار الجهاز ويبعت فورًا اللي متجهّز؛ الجهاز غير المتاح بيدي
 * نفس رسالة «اختار جهاز» بدل الإرسال.
 */
@Composable
fun FavoritesCard(
    g: Glass,
    lang: String,
    devices: List<Device>,
    onSend: (Device) -> Unit,
    onToggleFav: (Device) -> Unit,
) {
    fun t(k: String) = Strings.t(lang, k)
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { Favorites.load(ctx) }
    val favorites = devices.filter { Favorites.has(it.deviceId) }
    AnimatedVisibility(
        visible = favorites.isNotEmpty(),
        enter = fadeIn(tween(140)) + slideInVertically(tween(140)) { it / 8 },
        exit = fadeOut(tween(140)) + slideOutVertically(tween(140)) { it / 8 },
    ) {
        Column {
        Spacer(Modifier.height(14.dp))
        GlassCard(g, Modifier.fillMaxWidth()) {
            Text(
                t("favorites").uppercase(),
                color = g.mute,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.6.sp,
            )
            Spacer(Modifier.height(4.dp))
            favorites.forEach { d ->
                FavoriteRow(g, lang, d, onSend, onToggleFav)
            }
        }
        }
    }
}
