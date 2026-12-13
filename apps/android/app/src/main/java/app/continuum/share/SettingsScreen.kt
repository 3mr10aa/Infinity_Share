package app.continuum.share

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.continuum_share_ffi.NodeHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* صفحة الإعدادات: كل إعداد سطر واحد — عنوان على جنب وقيمة/مفتاح على الجنب التاني.
   مفيش أي جملة شرح، ومفيش براند تاني، وأرقام هندية جوه النص العربي. */

@Composable
fun SettingRow(
    g: Glass,
    label: String,
    value: String? = null,
    chevron: Boolean = false,
    onClick: (() -> Unit)? = null,
    control: (@Composable () -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clickable { onClick() } else Modifier
            )
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label, color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
        )
        if (value != null) {
            Spacer(Modifier.width(10.dp))
            Text(
                value, color = g.mute, fontSize = 14.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (control != null) {
            Spacer(Modifier.width(10.dp))
            control()
        }
        if (chevron) {
            Spacer(Modifier.width(8.dp))
            Text("\\u203A", color = g.mute, fontSize = 16.sp)
        }
    }
}

@Composable
fun SettingDivider(g: Glass) {
    Box(
        Modifier.fillMaxWidth().height(1.dp)
            .background(Color.White.copy(alpha = if (g.dark) 0.06f else 0.35f))
    )
}

@Composable
fun SettingSection(g: Glass, title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            title, color = g.mute, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp)
        )
        GlassCard(g, Modifier.fillMaxWidth(), strong = true) {
            content()
        }
    }
}

@Composable
fun SettingsTab(
    g: Glass, lang: String, setLang: (String) -> Unit,
    themePref: String, setTheme: (String) -> Unit,
    node: NodeHandle, alias: String, setAliasUi: (String) -> Unit
) {
    fun t(k: String) = Strings.t(lang, k)
    fun n(v: String) = locNum(v, lang)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var nameInput by remember(alias) { mutableStateOf(alias) }
    var langMenu by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var diag by remember { mutableStateOf("") }

    val inboxPath = remember { runCatching { node.inboxPath() }.getOrDefault("") }
    val acceptLs = remember { runCatching { node.acceptLocalsend() }.getOrDefault(true) }
    var acceptLsUi by remember { mutableStateOf(acceptLs) }
    val identity = remember { runCatching { prettyJson(node.identityJson()) }.getOrDefault("") }
    val port = remember { Regex("\"tcpPort\"\\s*:\\s*(\\d+)").find(identity)?.groupValues?.get(1) ?: "53317" }
    val ips = remember { Regex("\"ips\"\\s*:\\s*\\[([^\\]]*)\\]").find(identity)?.groupValues?.get(1)?.replace("\"", "") ?: "" }

    // ---- التحديثات ----
    var updCur by remember { mutableStateOf("") }
    var updMsg by remember { mutableStateOf("") }
    var updNeutral by remember { mutableStateOf(true) }
    var updAsset by remember { mutableStateOf("") }
    var updUrl by remember { mutableStateOf("") }
    var updRepo by remember { mutableStateOf(UpdPrefs.repo(ctx)) }
    var updAuto by remember { mutableStateOf(UpdPrefs.auto(ctx)) }
    var updBusy by remember { mutableStateOf(false) }
    fun doCheck(silent: Boolean) {
        if (updBusy) return
        updBusy = true
        if (!silent) updMsg = t("checking")
        scope.launch {
            val r = withContext(Dispatchers.IO) { Updater.check(updRepo, updCur) }
            when (r) {
                is Updater.Result.Found -> { updMsg = t("updFound") + " · " + r.tag; updAsset = r.name; updUrl = r.url; updNeutral = false }
                Updater.Result.None -> { updMsg = t("updNone"); updNeutral = true }
                Updater.Result.UpToDate -> { updMsg = t("updCurrent"); updNeutral = true }
                is Updater.Result.Failed -> { updMsg = if (silent) "" else t("updFailed"); updNeutral = true }
            }
            updBusy = false
        }
    }
    LaunchedEffect(Unit) {
        updCur = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }.getOrDefault("")
        if (UpdPrefs.auto(ctx)) doCheck(true)
    }

    val locPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val path = treeUriToPath(uri)
            if (path != null && writableDir(path)) {
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { node.setInbox(path) } }
                }
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {

        // ===== عام =====
        item {
            SettingSection(g, t("general")) {
                SettingRow(
                    g, t("theme"),
                    control = {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("system" to "themeSystem", "light" to "themeLight", "dark" to "themeDark")
                                .forEach { (v, key) ->
                                    val on = themePref == v
                                    Box(
                                        Modifier.clip(RoundedCornerShape(10.dp))
                                            .background(
                                                if (on) Color.White.copy(alpha = if (g.dark) 0.14f else 0.9f)
                                                else Color.Transparent
                                            )
                                            .border(
                                                1.dp,
                                                Color.White.copy(alpha = if (on) (if (g.dark) 0.28f else 1f) else (if (g.dark) 0.08f else 0.5f)),
                                                RoundedCornerShape(10.dp)
                                            )
                                            .clickable { setTheme(v) }
                                            .padding(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            t(key),
                                            color = if (on) g.ink else g.mute,
                                            fontSize = 12.5.sp,
                                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal
                                        )
                                    }
                                }
                        }
                    }
                )
                SettingDivider(g)
                SettingRow(g, t("font"), value = "Inter · Noto Sans Arabic")
                SettingDivider(g)
                Box {
                    SettingRow(
                        g, t("language"), value = Strings.names[lang] ?: lang, chevron = true,
                        onClick = { langMenu = true }
                    )
                    DropdownMenu(expanded = langMenu, onDismissRequest = { langMenu = false }) {
                        Strings.langs.forEach { l ->
                            DropdownMenuItem(
                                text = { Text(Strings.names[l] ?: l) },
                                onClick = { setLang(l); langMenu = false }
                            )
                        }
                    }
                }
            }
        }

        // ===== استلام =====
        item {
            SettingSection(g, t("receive")) {
                SettingRow(g, t("downloadLoc"), value = t("downloadFolderFriendly"))
                SettingDivider(g)
                SettingRow(
                    g, t("setInbox"), chevron = true,
                    onClick = { locPicker.launch(null) }
                )
                SettingDivider(g)
                SettingRow(
                    g, t("acceptIncoming"),
                    control = {
                        Switch(
                            checked = acceptLsUi,
                            onCheckedChange = { v ->
                                acceptLsUi = v
                                Prefs.setAcceptLocalSend(ctx, v)
                                scope.launch { withContext(Dispatchers.IO) { node.setAcceptLocalsend(v) } }
                            }
                        )
                    }
                )
                SettingDivider(g)
                SettingRow(g, t("pin"), value = t("off"))
            }
        }

        // ===== الجهاز =====
        item {
            SettingSection(g, t("device")) {
                SettingRow(g, t("deviceName"), value = nameInput, chevron = true, onClick = { })
                SettingDivider(g)
                SettingRow(g, t("deviceType"), value = t("phone"))
                SettingDivider(g)
                SettingRow(g, t("port"), value = n(port))
                SettingDivider(g)
                SettingRow(g, t("status"), value = t("running"))
            }
        }

        // ===== شبكة =====
        item {
            SettingSection(g, t("network")) {
                SettingRow(g, t("address"), value = ips.ifBlank { "—" })
                SettingDivider(g)
                SettingRow(g, t("discoveryTimeout"), value = n("500") + " " + t("ms"))
            }
        }

        // ===== التحديثات =====
        item {
            SettingSection(g, t("updates")) {
                SettingRow(g, t("currentVersion"), value = updCur)
                if (updMsg.isNotEmpty()) {
                    SettingDivider(g)
                    SettingRow(
                        g, updMsg,
                        value = null,
                        control = null
                    )
                }
                SettingDivider(g)
                SettingRow(
                    g, t("checkUpdate"),
                    control = {
                        Box(
                            Modifier.clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = if (g.dark) 0.12f else 0.9f))
                                .border(1.dp, Color.White.copy(alpha = if (g.dark) 0.24f else 1f), RoundedCornerShape(12.dp))
                                .clickable(enabled = !updBusy) { doCheck(false) }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Text(t("check"), color = g.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                )
                if (updAsset.isNotEmpty()) {
                    SettingDivider(g)
                    SettingRow(
                        g, updAsset,
                        control = {
                            Box(
                                Modifier.clip(RoundedCornerShape(12.dp))
                                    .background(Color.White.copy(alpha = if (g.dark) 0.12f else 0.9f))
                                    .clickable {
                                        scope.launch {
                                            updMsg = t("downloading")
                                            val res = runCatching {
                                                withContext(Dispatchers.IO) {
                                                    val f = java.io.File(ctx.cacheDir, "update.apk")
                                                    Updater.download(updUrl, f)
                                                    Updater.install(ctx, f)
                                                }
                                            }
                                            val err = res.getOrNull()
                                            if (err != null) updMsg = err
                                        }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 7.dp)
                            ) { Text(t("install"), color = g.ink, fontSize = 13.sp) }
                        }
                    )
                }
                SettingDivider(g)
                SettingRow(
                    g, t("autoCheck"),
                    control = {
                        Switch(
                            checked = updAuto,
                            onCheckedChange = { v ->
                                updAuto = v; UpdPrefs.setAuto(ctx, v); if (v) doCheck(true)
                            }
                        )
                    }
                )
                SettingDivider(g)
                SettingRow(g, t("updSource"), value = Updater.repoOf(updRepo), chevron = true, onClick = { })
            }
        }

        // ===== أخرى =====
        item {
            SettingSection(g, t("other")) {
                SettingRow(
                    g, t("diagnostics"),
                    chevron = true,
                    onClick = {
                        showDiag = !showDiag
                        if (showDiag) scope.launch {
                            diag = withContext(Dispatchers.IO) {
                                prettyJson(node.diagnosticsJson())
                            }
                        }
                    }
                )
                if (showDiag) {
                    Spacer(Modifier.height(4.dp))
                    Text(diag, color = g.mute, fontSize = 11.sp)
                }
                SettingDivider(g)
                SettingRow(g, t("family"), value = "CONTINUUM")
            }
        }

        item { Spacer(Modifier.height(6.dp)) }
    }
}
