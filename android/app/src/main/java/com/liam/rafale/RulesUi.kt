package com.liam.rafale

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.liam.rafale.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private val LIMITS = listOf(0, 512, 1024, 2048, 5120, 10240, 25600)

/** Réglages ajoutés en 0.7 : réseau et batterie, planificateur, fin de téléchargement, règles par site. */
@Composable
fun ExtraSettings(s: Settings) {
    fun set(n: Settings) = Downloads.updateSettings(n)
    HorizontalDivider(color = C.stroke)
    Text(stringResource(R.string.set_network), fontSize = 16.sp, fontWeight = FontWeight.Bold)
    Toggle(stringResource(R.string.set_wifi_only), stringResource(R.string.set_wifi_only_hint), s.wifiOnly) { set(s.copy(wifiOnly = it)) }
    Column {
        Text(stringResource(R.string.set_battery), fontSize = 14.sp)
        Text(stringResource(R.string.set_battery_hint), color = C.muted, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0, 10, 15, 20, 30).forEach { p ->
                Chip(if (p == 0) stringResource(R.string.battery_never) else "$p %", s.batteryMin == p) { set(s.copy(batteryMin = p)) }
            }
        }
    }

    HorizontalDivider(color = C.stroke)
    var slotEdit by remember { mutableStateOf<Int?>(null) }      // index, -1 = nouvelle plage
    Column {
        Text(stringResource(R.string.set_scheduler), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.set_scheduler_hint), color = C.muted, fontSize = 12.sp)
    }
    s.slots.forEachIndexed { i, sl ->
        ListRow("${hhmm(sl.start)} – ${hhmm(sl.end)}", limitLabel(sl.limitKBs), onClick = { slotEdit = i }) {
            RoundIcon(Icons.Rounded.Delete, stringResource(R.string.menu_delete), C.danger) { set(s.copy(slots = s.slots - sl)) }
        }
    }
    SecondaryButton(stringResource(R.string.slot_add), Icons.Rounded.Schedule, Modifier.fillMaxWidth()) { slotEdit = -1 }
    if (s.slots.isNotEmpty()) Toggle(stringResource(R.string.set_offpeak), stringResource(R.string.set_offpeak_hint), s.offPeakOnly) {
        set(s.copy(offPeakOnly = it))
    }
    slotEdit?.let { i ->
        SlotDialog(s.slots.getOrNull(i), { sl ->
            set(s.copy(slots = if (i in s.slots.indices) s.slots.toMutableList().also { it[i] = sl } else s.slots + sl)); slotEdit = null
        }) { slotEdit = null }
    }

    HorizontalDivider(color = C.stroke)
    Toggle(stringResource(R.string.set_hash), stringResource(R.string.set_hash_hint), s.hashOnDone) { set(s.copy(hashOnDone = it)) }
    Toggle(stringResource(R.string.set_extract), stringResource(R.string.set_extract_hint), s.autoExtract) { set(s.copy(autoExtract = it)) }
    if (s.autoExtract) Toggle(stringResource(R.string.set_extract_delete), "", s.extractDelete) { set(s.copy(extractDelete = it)) }

    HorizontalDivider(color = C.stroke)
    var ruleEdit by remember { mutableStateOf<Int?>(null) }
    Column {
        Text(stringResource(R.string.set_rules), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.set_rules_hint), color = C.muted, fontSize = 12.sp)
    }
    val storages by Cloud.storages.collectAsState()
    s.siteRules.forEachIndexed { i, r ->
        val dest = storages.firstOrNull { it.id == r.dest }?.let { st -> "☁ " + st.displayName + (r.folder?.let { "/$it" } ?: "") }
            ?: r.dir?.let(::shortPath) ?: stringResource(R.string.downloads_folder)
        ListRow(r.domain, listOf(filterLabel(r.filter), dest,
            stringResource(if (r.auto) R.string.rule_summary_auto else R.string.rule_summary_ask)).joinToString(" · "), onClick = { ruleEdit = i }) {
            fun move(d: Int) = set(s.copy(siteRules = s.siteRules.toMutableList().also { l -> l.add(i + d, l.removeAt(i)) }))
            if (i > 0) RoundIcon(Icons.Rounded.KeyboardArrowUp, stringResource(R.string.cd_up)) { move(-1) }
            if (i < s.siteRules.lastIndex) RoundIcon(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.cd_down)) { move(1) }
        }
    }
    SecondaryButton(stringResource(R.string.rule_add), Icons.Rounded.Language, Modifier.fillMaxWidth()) { ruleEdit = -1 }
    ruleEdit?.let { i ->
        val list = s.siteRules
        RuleDialog(list.getOrNull(i),
            onSave = { r -> set(s.copy(siteRules = if (i in list.indices) list.toMutableList().also { it[i] = r } else list + r)); ruleEdit = null },
            onDelete = if (i in list.indices) ({ set(s.copy(siteRules = list.filterIndexed { j, _ -> j != i })); ruleEdit = null }) else null,
        ) { ruleEdit = null }
    }
}

@Composable
private fun limitLabel(kbs: Int) = if (kbs == 0) stringResource(R.string.speed_unlimited) else stringResource(R.string.speed_limited, fmtSpeed(kbs * 1024L))

@Composable
private fun filterLabel(f: String) = when (f) {
    "" -> stringResource(R.string.filter_any)
    "torrent" -> stringResource(R.string.filter_torrents)
    else -> runCatching { stringResource(Category.valueOf(f).titleRes) }.getOrDefault(f)
}

/** Ligne de liste des réglages : titre, sous-titre, actions à droite. */
@Composable
private fun ListRow(title: String, subtitle: String, onClick: () -> Unit, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.well).border(1.dp, C.stroke, RoundedCornerShape(12.dp))
        .clickable(onClick = onClick).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, fontSize = 12.sp, color = C.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
}

@Composable
private fun Sheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) = Dialog(onDismiss) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(C.sheet).border(1.dp, C.stroke, RoundedCornerShape(22.dp))
        .verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

/** Heure par pas de 30 min, en boucle. */
@Composable
private fun TimeStepper(label: String, value: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Row(Modifier.clip(CircleShape).background(C.well).border(1.dp, C.stroke, CircleShape).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(Icons.Rounded.Remove, stringResource(R.string.cd_decrease)) { onChange((value + 1440 - 30) % 1440) }
            Text(hhmm(value), fontWeight = FontWeight.Bold, modifier = Modifier.width(64.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            RoundIcon(Icons.Rounded.Add, stringResource(R.string.cd_increase)) { onChange((value + 30) % 1440) }
        }
    }
}

@Composable
private fun SlotDialog(slot: Slot?, onSave: (Slot) -> Unit, onDismiss: () -> Unit) {
    var start by remember { mutableIntStateOf(slot?.start ?: 60) }
    var end by remember { mutableIntStateOf(slot?.end ?: 420) }
    var limit by remember { mutableIntStateOf(slot?.limitKBs ?: 0) }
    Sheet(onDismiss) {
        Text(stringResource(R.string.slot_title), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        TimeStepper(stringResource(R.string.slot_start), start) { start = it }
        TimeStepper(stringResource(R.string.slot_end), end) { end = it }
        Text(stringResource(R.string.slot_limit), fontSize = 14.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LIMITS.forEach { l -> Chip(if (l == 0) stringResource(R.string.limit_none) else fmtSpeed(l * 1024L), limit == l) { limit = l } }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SecondaryButton(stringResource(R.string.notif_cancel), modifier = Modifier.weight(1f), onClick = onDismiss)
            PrimaryButton(stringResource(R.string.action_save), Icons.Rounded.Check, Modifier.weight(1f)) { onSave(Slot(start, end, limit)) }
        }
    }
}

@Composable
private fun RuleDialog(rule: SiteRule?, onSave: (SiteRule) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
    var domain by remember { mutableStateOf(rule?.domain ?: "") }
    var filter by remember { mutableStateOf(rule?.filter ?: "") }
    var dest by remember { mutableStateOf(rule?.dest) }
    var dir by remember { mutableStateOf(rule?.dir) }
    var auto by remember { mutableStateOf(rule?.auto ?: false) }
    val storages by Cloud.storages.collectAsState()
    val target = storages.firstOrNull { it.id == dest }
    var folder by remember(dest) { mutableStateOf(rule?.takeIf { it.dest == dest }?.folder ?: target?.folder ?: "") }
    var browsing by remember { mutableStateOf(false) }
    val pick = rememberFolderPicker { dir = it; dest = null }
    if (browsing && target != null) FolderBrowser(target, folder, onPick = { folder = it; browsing = false }) { browsing = false }
    Sheet(onDismiss) {
        Text(stringResource(R.string.rule_title), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        OutlinedTextField(domain, { domain = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(stringResource(R.string.rule_domain)) }, placeholder = { Text("c411.org") }, shape = RoundedCornerShape(12.dp))
        Text(stringResource(R.string.rule_filter), fontSize = 14.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (listOf("", "torrent") + Category.entries.filter { it != Category.OTHER }.map { it.name }).forEach { f ->
                Chip(filterLabel(f), filter == f) { filter = f }
            }
        }
        Text(stringResource(R.string.dest_title), fontSize = 14.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip(stringResource(R.string.downloads_folder), dest == null && dir == null) { dest = null; dir = null }
            Chip("📁 " + (dir?.let(::shortPath) ?: stringResource(R.string.folder_other)), dest == null && dir != null) { pick() }
            storages.forEach { st -> Chip("☁ " + st.displayName, dest == st.id) { dest = st.id; dir = null } }
        }
        if (target != null) {
            Text(stringResource(R.string.remote_folder), color = C.muted, fontSize = 12.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(folder, { folder = it }, Modifier.weight(1f), singleLine = true, shape = RoundedCornerShape(12.dp))
                TextButton({ browsing = true }) { Text(stringResource(R.string.browse), color = C.accentA) }
            }
        }
        Toggle(stringResource(R.string.rule_auto), stringResource(R.string.rule_auto_hint), auto) { auto = it }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (onDelete != null) SecondaryButton(stringResource(R.string.menu_delete).trimEnd('…'), Icons.Rounded.Delete, Modifier.weight(1f), onClick = onDelete)
            else SecondaryButton(stringResource(R.string.notif_cancel), modifier = Modifier.weight(1f), onClick = onDismiss)
            PrimaryButton(stringResource(R.string.action_save), Icons.Rounded.Check, Modifier.weight(1f), enabled = cleanDomain(domain).isNotEmpty()) {
                onSave(SiteRule(cleanDomain(domain), filter, dest, if (dest == null) dir else null,
                    target?.let { cleanFolder(folder).takeIf { f -> f != cleanFolder(it.folder) } }, auto))
            }
        }
    }
}

/** SHA-256 (calculé à la fin, sinon maintenant) avec copie, et vérification d'une somme collée. Calculs hors du thread UI. */
@Composable
fun SumDialog(item: Item, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val size = item.total.coerceAtLeast(1)
    var sha by remember { mutableStateOf(item.sha256) }
    var shaPct by remember { mutableStateOf<Int?>(null) }
    var missing by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    val parsed = parseSum(input)
    var verdict by remember { mutableStateOf<Boolean?>(null) }
    var checkPct by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        if (sha != null) return@LaunchedEffect
        shaPct = 0
        sha = withContext(Dispatchers.IO) { Downloads.hashOf(item.id) { shaPct = (it * 100 / size).toInt() } }
        missing = sha == null; shaPct = null
    }
    LaunchedEffect(parsed, sha) {
        verdict = null
        val (algo, hex) = parsed ?: return@LaunchedEffect
        if (algo == "SHA-256") { sha?.let { verdict = it == hex }; return@LaunchedEffect }
        checkPct = 0
        val got = withContext(Dispatchers.IO) { runCatching { digest(File(item.path), algo) { checkPct = (it * 100 / size).toInt() } }.getOrNull() }
        checkPct = null
        verdict = got?.let { it == hex }
        if (got == null) missing = true
    }
    Sheet(onDismiss) {
        Text(stringResource(R.string.sum_title), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(item.name, fontSize = 13.sp, color = C.muted, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
        Text("SHA-256", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        when {
            sha != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f)) { Text(sha!!, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
                TextButton({ copyText(ctx, sha!!) }) { Text(stringResource(R.string.action_copy), color = C.accentA) }
            }
            missing -> Text(stringResource(R.string.file_not_found), color = C.danger, fontSize = 13.sp)
            else -> Text(stringResource(R.string.sum_computing, "SHA-256", shaPct ?: 0), color = C.muted, fontSize = 13.sp)
        }
        HorizontalDivider(color = C.stroke)
        Text(stringResource(R.string.sum_verify), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), placeholder = { Text(stringResource(R.string.sum_hint)) },
            shape = RoundedCornerShape(12.dp), maxLines = 3)
        val algo = parsed?.first ?: ""
        when {
            input.isBlank() -> {}
            parsed == null -> Text(stringResource(R.string.sum_invalid), color = C.faint, fontSize = 13.sp)
            verdict == true -> Text("✓ " + stringResource(R.string.sum_match, algo), color = C.success, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            verdict == false -> Text("✗ " + stringResource(R.string.sum_mismatch, algo), color = C.danger, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            else -> Text(stringResource(R.string.sum_computing, algo, checkPct ?: shaPct ?: 0), color = C.muted, fontSize = 13.sp)
        }
        TextButton(onDismiss, Modifier.align(Alignment.End)) { Text(stringResource(R.string.action_close), color = C.muted) }
    }
}
