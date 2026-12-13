package app.continuum.share

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * أيقونة فولدر مرسومة هنا بدل ما نضيف حزمة أيقونات كاملة: نفس مسار Material
 * (24×24) وبتتلوّن بـtint زي أي أيقونة تانية.
 */
private val FolderIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "Folder",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(10f, 4f)
            horizontalLineTo(4f)
            curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f)
            verticalLineTo(18f)
            curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f)
            horizontalLineTo(20f)
            curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
            verticalLineTo(8f)
            curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f)
            horizontalLineTo(12f)
            lineTo(10f, 4f)
            close()
        }
    }.build()
}

@Composable
private fun IconAction(
    g: Glass,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(40.dp).clip(CircleShape)
            .background(g.panelStrong.copy(alpha = 0.7f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // contentDescription = label: قارئ الشاشة بيقول الاسم، الأيقونة لوحدها مش كفاية
        Icon(icon, contentDescription = label, tint = g.ink.copy(alpha = 0.82f), modifier = Modifier.size(19.dp))
    }
}

/**
 * صف أزرار الملف المستلم: «فتح» نص، «عرض في المجلد» و«مشاركة» أيقونتين
 * بمساحة لمس ٤٠dp ووصف مترجم لكل واحدة.
 */
@Composable
fun InboxActionsRow(
    g: Glass,
    lang: String,
    onOpen: () -> Unit,
    onFolder: () -> Unit,
    onShare: () -> Unit,
) {
    fun t(k: String) = Strings.t(lang, k)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onOpen) { Text(t("open"), fontSize = 12.sp) }
        IconAction(g, FolderIcon, t("showInFolder"), onFolder)
        IconAction(g, Icons.Filled.Share, t("share"), onShare)
    }
}
