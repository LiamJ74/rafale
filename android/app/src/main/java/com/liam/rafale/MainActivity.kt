package com.liam.rafale

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.liam.rafale.ui.*
import java.io.File
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

enum class Filter(@StringRes val titleRes: Int) {
    ALL(R.string.filter_all), RUNNING(R.string.filter_running), DONE(R.string.filter_done),
    PAUSED(R.string.filter_paused), FAILED(R.string.filter_failed),
}

val Filter.icon get() = when (this) {
    Filter.ALL -> Icons.Rounded.Layers
    Filter.RUNNING -> Icons.Rounded.Download
    Filter.DONE -> Icons.Rounded.Check
    Filter.PAUSED -> Icons.Rounded.Pause
    Filter.FAILED -> Icons.Rounded.Warning
}
val Filter.color: Color @Composable get() = when (this) {
    Filter.ALL -> C.accentA
    Filter.RUNNING -> C.info
    Filter.DONE -> C.success
    Filter.PAUSED -> C.warning
    Filter.FAILED -> C.danger
}

enum class Screen { DOWNLOADS, CLOUD, STATS }

/** Téléchargement dont on demande la suppression (menu, ou bouton « Annuler » d'une notification). */
val removeRequest = mutableStateOf<String?>(null)
const val REMOVE_ALL = "*all*"

/** Retire un téléchargement : confirmation, ou choix mémorisé si « Ne plus demander ». */
fun askRemove(id: String) {
    val s = Downloads.settings.value
    if (s.deleteAsk) removeRequest.value = id else Downloads.remove(id, s.deleteFiles)
}

class MainActivity : ComponentActivity() {
    companion object { const val EXTRA_REMOVE = "remove" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        systemBars(Themes.current(this).dark)
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        Downloads.kick()
        handle(intent)
        setContent {
            RafaleTheme {
                // barres système : suivent le thème choisi (icônes foncées en Clair)
                val dark = C.dark
                LaunchedEffect(dark) { systemBars(dark) }
                Home()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        i?.getStringExtra(EXTRA_REMOVE)?.let { id ->
            i.removeExtra(EXTRA_REMOVE)
            if (Downloads.items.value.any { it.id == id }) removeRequest.value = id
        }
    }
}

/** Recherche insensible à la casse et aux accents. */
fun fold(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
    .replace(Regex("\\p{Mn}+"), "").lowercase()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Home() {
    val items by Downloads.items.collectAsState()
    val history by Downloads.speedHistory.collectAsState()
    val settings by Downloads.settings.collectAsState()
    var filter by remember { mutableStateOf(Filter.ALL) }
    var category by remember { mutableStateOf<Category?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var screen by remember { mutableStateOf(Screen.DOWNLOADS) }
    var query by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    var storageOk by remember { mutableStateOf(Environment.isExternalStorageManager()) }

    LaunchedEffect(Unit) {
        while (true) { storageOk = Environment.isExternalStorageManager(); kotlinx.coroutines.delay(1500) }
    }

    val q = fold(query.trim())
    val found = if (q.isEmpty()) items else items.filter { fold(it.name).contains(q) || fold(it.url).contains(q) }
    val visible = found.filter { category == null || it.category == category }.filter {
        when (filter) {
            Filter.ALL -> true
            Filter.RUNNING -> it.status == Status.ACTIVE || it.status == Status.QUEUED
            Filter.DONE -> it.status == Status.DONE
            Filter.PAUSED -> it.status == Status.PAUSED
            Filter.FAILED -> it.status == Status.ERROR
        }
    }

    // Fold ouvert / tablette : deux colonnes (navigation + vitesse à gauche, contenu à droite)
    val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600
    BackHandlerCompat(screen != Screen.DOWNLOADS) { screen = Screen.DOWNLOADS }

    Box(Modifier.fillMaxSize().backdrop()) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            // en-tête
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(30.dp).clip(RoundedCornerShape(9.dp)).background(C.logo), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.KeyboardDoubleArrowDown, null, tint = C.onAccent, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.app_name), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                if (!wide) {
                    // écran étroit : Cloud et Statistiques dans l'en-tête (Fold ouvert : dans la colonne latérale)
                    ScreenIcon(Screen.CLOUD, screen) { screen = it }
                    Spacer(Modifier.width(6.dp))
                    ScreenIcon(Screen.STATS, screen) { screen = it }
                    Spacer(Modifier.width(6.dp))
                }
                if (screen == Screen.DOWNLOADS) {
                    if (items.any { it.status != Status.DONE }) {
                        RoundIcon(Icons.Rounded.DeleteSweep, stringResource(R.string.action_remove_all)) { removeRequest.value = REMOVE_ALL }
                        Spacer(Modifier.width(6.dp))
                    }
                    RoundIcon(Icons.Rounded.Pause, stringResource(R.string.action_pause_all)) { Downloads.pauseAll() }
                    Spacer(Modifier.width(6.dp))
                    RoundIcon(Icons.Rounded.PlayArrow, stringResource(R.string.action_resume_all)) { Downloads.resumeAll() }
                    Spacer(Modifier.width(6.dp))
                }
                RoundIcon(Icons.Rounded.Settings, stringResource(R.string.settings)) { showSettings = true }
            }

            if (screen == Screen.DOWNLOADS) SearchBar(query) { query = it }

            if (!storageOk) {
                Banner(stringResource(R.string.storage_banner), stringResource(R.string.action_allow)) {
                    ctx.startActivity(Intent(AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
                }
            }

            ClipboardBanner(items)

            val counts = Filter.entries.associateWith { f ->
                when (f) {
                    Filter.ALL -> found.size
                    Filter.RUNNING -> found.count { it.status == Status.ACTIVE || it.status == Status.QUEUED }
                    Filter.DONE -> found.count { it.status == Status.DONE }
                    Filter.PAUSED -> found.count { it.status == Status.PAUSED }
                    Filter.FAILED -> found.count { it.status == Status.ERROR }
                }
            }
            val cats = Category.entries.filter { c -> found.any { it.category == c } }

            if (wide) {
                Row(Modifier.weight(1f)) {
                    Column(Modifier.width(310.dp).fillMaxHeight().verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 8.dp, bottom = 24.dp)) {
                        SpeedCard(items, history, settings, Modifier)
                        Spacer(Modifier.height(18.dp))
                        SideTitle(stringResource(R.string.side_views))
                        Screen.entries.forEach { sc ->
                            SideItem(sc.icon, sc.color, stringResource(sc.titleRes), if (sc == Screen.CLOUD) cloudActive() else 0, screen == sc) {
                                screen = sc
                            }
                        }
                        if (screen == Screen.DOWNLOADS) {
                        Spacer(Modifier.height(14.dp))
                        SideTitle(stringResource(R.string.side_status))
                        Filter.entries.forEach { f ->
                            SideItem(f.icon, f.color, stringResource(f.titleRes), counts[f] ?: 0, f == filter && category == null) {
                                filter = f; category = null
                            }
                        }
                        }
                        if (screen == Screen.DOWNLOADS && cats.isNotEmpty()) {
                            Spacer(Modifier.height(14.dp))
                            SideTitle(stringResource(R.string.side_categories))
                            cats.forEach { c ->
                                SideItem(c.icon, c.color, stringResource(c.titleRes), found.count { it.category == c }, category == c) {
                                    category = if (category == c) null else c; filter = Filter.ALL
                                }
                            }
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (screen == Screen.CLOUD) CloudScreen(wide = true)
                        else if (screen == Screen.STATS) StatsScreen(wide = true)
                        else if (visible.isEmpty()) EmptyState(filter == Filter.ALL && category == null && q.isEmpty()) { showAdd = true }
                        else androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                            androidx.compose.foundation.lazy.grid.GridCells.Adaptive(400.dp),
                            contentPadding = PaddingValues(start = 8.dp, end = 16.dp, bottom = 96.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(visible.size, key = { visible[it].id }) { TaskRow(visible[it]) }
                        }
                    }
                }
            } else if (screen == Screen.CLOUD) {
                Box(Modifier.weight(1f)) { CloudScreen(wide = false) }
            } else if (screen == Screen.STATS) {
                Box(Modifier.weight(1f)) { StatsScreen(wide = false) }
            } else {
                SpeedCard(items, history, settings, Modifier.padding(horizontal = 16.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Filter.entries.forEach { f ->
                        val n = counts[f] ?: 0
                        Chip("${stringResource(f.titleRes)}${if (n > 0) "  $n" else ""}", f == filter) { filter = f }
                    }
                }
                if (cats.size > 1) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        cats.forEach { c ->
                            val sel = category == c
                            Row(Modifier.clip(CircleShape).then(if (sel) Modifier.background(C.flow) else Modifier.background(C.surface))
                                .border(1.dp, if (sel) Color.Transparent else C.stroke, CircleShape)
                                .clickable { category = if (sel) null else c }.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(c.icon, null, tint = if (sel) C.onAccent else c.color, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(c.titleRes), fontSize = 12.sp, color = if (sel) C.onAccent else C.text)
                            }
                        }
                    }
                }
                if (visible.isEmpty()) {
                    EmptyState(filter == Filter.ALL && category == null && q.isEmpty()) { showAdd = true }
                } else {
                    LazyColumn(
                        Modifier.weight(1f),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(visible, key = { it.id }) { TaskRow(it) }
                    }
                }
            }
        }

        // bouton +
        if (screen == Screen.DOWNLOADS) Box(
            Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(20.dp).size(60.dp)
                .clip(RoundedCornerShape(18.dp)).background(C.flow).clickable { showAdd = true },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Rounded.Add, stringResource(R.string.action_add), tint = C.onAccent, modifier = Modifier.size(28.dp)) }
    }

    if (showAdd) AddSheet { showAdd = false }
    if (showSettings) SettingsSheet(settings) { showSettings = false }
    removeRequest.value?.let { id ->
        if (id == REMOVE_ALL) return@let RemoveAllDialog { removeRequest.value = null }
        items.firstOrNull { it.id == id }?.let { RemoveDialog(it, settings) { removeRequest.value = null } }
            ?: run { removeRequest.value = null }
    }
}

val Screen.titleRes get() = when (this) {
    Screen.DOWNLOADS -> R.string.screen_downloads
    Screen.CLOUD -> R.string.screen_cloud
    Screen.STATS -> R.string.screen_stats
}
val Screen.icon get() = when (this) {
    Screen.DOWNLOADS -> Icons.Rounded.Download
    Screen.CLOUD -> Icons.Rounded.CloudUpload
    Screen.STATS -> Icons.Rounded.BarChart
}
val Screen.color: Color @Composable get() = when (this) {
    Screen.DOWNLOADS -> C.accentA
    Screen.CLOUD -> C.info
    Screen.STATS -> C.warning
}

@Composable
private fun cloudActive(): Int {
    val ups by Cloud.uploads.collectAsState()
    return ups.count { it.state == UState.UPLOADING || it.state == UState.QUEUED }
}

/** Icône d'en-tête qui bascule entre l'écran demandé et la liste. */
@Composable
private fun ScreenIcon(target: Screen, current: Screen, onChange: (Screen) -> Unit) {
    val on = current == target
    RoundIcon(target.icon, stringResource(target.titleRes), if (on) target.color else C.text) {
        onChange(if (on) Screen.DOWNLOADS else target)
    }
}

@Composable
private fun BackHandlerCompat(enabled: Boolean, onBack: () -> Unit) =
    androidx.activity.compose.BackHandler(enabled, onBack)

@Composable
private fun SearchBar(query: String, onChange: (String) -> Unit) {
    Row(
        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp).fillMaxWidth().height(44.dp).clip(CircleShape)
            .background(C.surface).border(1.dp, C.stroke, CircleShape).padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Search, null, tint = C.faint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text(stringResource(R.string.search_hint), color = C.faint, fontSize = 14.sp)
            androidx.compose.foundation.text.BasicTextField(query, onChange, singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(color = C.text, fontSize = 14.sp),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(C.accentA), modifier = Modifier.fillMaxWidth())
        }
        if (query.isNotEmpty()) {
            Icon(Icons.Rounded.Close, stringResource(R.string.action_clear), tint = C.muted,
                modifier = Modifier.size(32.dp).clip(CircleShape).clickable { onChange("") }.padding(7.dp))
        }
    }
}

/** « Supprimer aussi le fichier ? » : retirer seulement, supprimer le fichier (ou partiel / dossier du torrent), annuler. */
@Composable
private fun RemoveDialog(item: Item, s: Settings, onDismiss: () -> Unit) {
    var never by remember { mutableStateOf(false) }
    fun apply(delete: Boolean) {
        if (never) Downloads.updateSettings(Downloads.settings.value.copy(deleteAsk = false, deleteFiles = delete))
        Downloads.remove(item.id, delete)
        onDismiss()
    }
    androidx.compose.ui.window.Dialog(onDismiss) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(C.sheet)
            .border(1.dp, C.stroke, RoundedCornerShape(22.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.remove_title), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(item.name, fontSize = 13.sp, color = C.muted, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
            Text(stringResource(when {
                item.status == Status.DONE && item.isTorrent -> R.string.remove_hint_torrent
                item.status == Status.DONE -> R.string.remove_hint_done
                else -> R.string.remove_hint_partial
            }), fontSize = 13.sp, color = C.faint)
            Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable { never = !never }.padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(never, { never = it }, colors = CheckboxDefaults.colors(checkedColor = C.accentA))
                Text(stringResource(R.string.remove_never_ask), fontSize = 13.sp)
            }
            SecondaryButton(stringResource(R.string.remove_keep_file), Icons.Rounded.PlaylistRemove, Modifier.fillMaxWidth()) { apply(false) }
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.danger.copy(alpha = 0.16f))
                .border(1.dp, C.danger.copy(alpha = 0.4f), RoundedCornerShape(12.dp)).clickable { apply(true) }
                .padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.DeleteForever, null, tint = C.danger, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.menu_delete_file), color = C.danger, style = MaterialTheme.typography.labelLarge)
                }
            }
            TextButton(onDismiss, Modifier.align(Alignment.End)) { Text(stringResource(R.string.notif_cancel), color = C.muted) }
        }
    }
}

/** « Tout supprimer ? » : tous les téléchargements non terminés. Toujours demandé, même avec « Ne plus demander ». */
@Composable
private fun RemoveAllDialog(onDismiss: () -> Unit) {
    fun apply(delete: Boolean) { Downloads.removeAll(delete); onDismiss() }
    androidx.compose.ui.window.Dialog(onDismiss) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(C.sheet)
            .border(1.dp, C.stroke, RoundedCornerShape(22.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.remove_all_title), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.remove_all_hint), fontSize = 13.sp, color = C.faint)
            SecondaryButton(stringResource(R.string.remove_all_keep), Icons.Rounded.PlaylistRemove, Modifier.fillMaxWidth()) { apply(false) }
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.danger.copy(alpha = 0.16f))
                .border(1.dp, C.danger.copy(alpha = 0.4f), RoundedCornerShape(12.dp)).clickable { apply(true) }
                .padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.DeleteForever, null, tint = C.danger, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.remove_all_delete), color = C.danger, style = MaterialTheme.typography.labelLarge)
                }
            }
            TextButton(onDismiss, Modifier.align(Alignment.End)) { Text(stringResource(R.string.notif_cancel), color = C.muted) }
        }
    }
}

@Composable
internal fun SideTitle(t: String) {
    Text(t, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = C.faint, modifier = Modifier.padding(start = 10.dp, bottom = 6.dp))
}

@Composable
internal fun SideItem(icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, title: String, count: Int,
                     selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(12.dp))
            .then(if (selected) Modifier.background(C.flow) else Modifier)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (selected) C.onAccent else color, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Text(title, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) C.onAccent else C.text, modifier = Modifier.weight(1f))
        if (count > 0) Text("$count", fontSize = 13.sp, color = if (selected) C.onAccent else C.faint)
    }
}

@Composable
private fun Banner(text: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(C.warning.copy(alpha = 0.12f)).border(1.dp, C.warning.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.FolderOff, null, tint = C.warning)
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 13.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onClick) { Text(action, color = C.warning) }
    }
}

/** Propose le lien présent dans le presse-papiers s'il n'est pas déjà dans la liste. */
@Composable
private fun ClipboardBanner(items: List<Item>) {
    val ctx = LocalContext.current
    var link by remember { mutableStateOf<String?>(null) }
    var dismissed by remember { mutableStateOf(setOf<String>()) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                // Android ne donne le presse-papiers qu'une fois la fenêtre au premier plan
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    val t = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        ?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                    link = Regex("(https?://|magnet:)\\S+").find(t)?.value
                }, 400)
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val l = link ?: return
    if (l in dismissed || items.any { it.url == l }) return
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(C.accentA.copy(alpha = 0.12f)).border(1.dp, C.accentA.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.ContentPaste, null, tint = C.accentA, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.clipboard_link_copied), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(l, fontSize = 11.sp, color = C.muted, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        }
        TextButton({ dismissed = dismissed + l }) { Text(stringResource(R.string.action_ignore), color = C.muted) }
        TextButton({
            ctx.startActivity(Intent(ctx, CaptureActivity::class.java).setAction(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, l))
            dismissed = dismissed + l
        }) { Text(stringResource(R.string.action_download), color = C.accentA) }
    }
}

@Composable
private fun SpeedCard(items: List<Item>, history: List<Long>, settings: Settings, modifier: Modifier) {
    val active = items.count { it.status == Status.ACTIVE }
    val speed = items.sumOf { it.speed }
    val parts = fmtSpeed(speed).split(" ", limit = 2)
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(C.surface)
            .border(1.dp, Brush.linearGradient(listOf(C.accentA.copy(alpha = 0.5f), C.accentB.copy(alpha = 0.25f))), RoundedCornerShape(18.dp))
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(if (active > 0) C.success else C.faint))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.speed), color = C.muted, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Text(pluralStringResource(R.plurals.active_count, active, active), color = C.faint, fontSize = 12.sp)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(parts[0], fontSize = 38.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(6.dp))
            Text(parts.getOrElse(1) { "" }, color = C.muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = 7.dp))
        }
        Sparkline(history, Modifier.fillMaxWidth().height(44.dp))
        Spacer(Modifier.height(8.dp))
        val hold by Downloads.hold.collectAsState()
        hold?.takeIf { items.any { it.status == Status.QUEUED } }?.let {
            Text(stringResource(it), color = C.warning, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
        }
        Row {
            Icon(Icons.Rounded.Speed, null, tint = C.muted, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            val limit = limitAt(settings, minuteNow())
            Text(if (limit > 0) stringResource(R.string.speed_limited, fmtSpeed(limit * 1024L)) else stringResource(R.string.speed_unlimited),
                color = C.muted, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text(pluralStringResource(R.plurals.connections, settings.connections, settings.connections), color = C.faint, fontSize = 12.sp)
        }
    }
}

@Composable
internal fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text, fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        color = if (selected) C.onAccent else C.text,
        modifier = Modifier.clip(CircleShape)
            .then(if (selected) Modifier.background(C.flow) else Modifier.background(C.surface))
            .border(1.dp, if (selected) Color.Transparent else C.stroke, CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

@Composable
private fun TaskRow(item: Item) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var filesFor by remember { mutableStateOf<Item?>(null) }
    var sendTo by remember { mutableStateOf(false) }
    var sums by remember { mutableStateOf(false) }
    if (sums) SumDialog(item) { sums = false }
    filesFor?.let { FilesSheet(it) { filesFor = null } }
    if (sendTo) SendToSheet(item) { sendTo = false }
    // téléchargement « directement dans le stockage » : la ligne pointe vers le fichier distant
    val ups by Cloud.uploads.collectAsState()
    val remote = if (item.dest != null) ups.filter { it.taskId == item.id } else emptyList()
    val target = Cloud.storage(item.dest)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.surface)
            .border(1.dp, C.stroke, RoundedCornerShape(16.dp))
            .clickable {
                when {
                    item.dest != null && item.status == Status.DONE -> copyRemoteLink(ctx, remote)
                    item.status == Status.DONE -> open(ctx, item)
                    else -> menu = true
                }
            }
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(item.category, 44.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                when (item.status) {
                    Status.ACTIVE -> if (item.stalled && !item.isTorrent) Badge(stringResource(R.string.status_connecting), C.warning)
                        else Text(fmtSpeed(item.speed), color = C.info, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Status.SEEDING -> Text("↑ ${fmtSpeed(item.upSpeed)}", color = C.success, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Status.PAUSED -> Badge(stringResource(R.string.status_paused), C.warning)
                    Status.QUEUED -> Badge(stringResource(R.string.status_queued), C.info)
                    Status.ERROR -> Badge(stringResource(R.string.status_failed), C.danger)
                    Status.DONE -> Icon(Icons.Rounded.CheckCircle, null, tint = C.success, modifier = Modifier.size(16.dp))
                }
            }
            if (item.status != Status.DONE) {
                Spacer(Modifier.height(8.dp))
                FlowBar(item.progress, tint = when (item.status) {
                    Status.ERROR -> Brush.linearGradient(listOf(C.danger, C.danger))
                    Status.PAUSED -> Brush.linearGradient(listOf(C.warning, C.warning))
                    Status.QUEUED -> Brush.linearGradient(listOf(C.faint, C.faint))
                    Status.SEEDING -> Brush.linearGradient(listOf(C.success, C.success))
                    else -> C.flow
                }, indeterminate = item.status == Status.ACTIVE && item.total <= 0)
            }
            if (item.dest != null && item.status == Status.DONE && remote.any { it.state == UState.UPLOADING || it.state == UState.QUEUED }) {
                Spacer(Modifier.height(8.dp))
                FlowBar(remote.sumOf { it.sent }.toFloat() / remote.sumOf { it.size }.coerceAtLeast(1),
                    tint = Brush.linearGradient(listOf(C.info, C.info)))
            }
            Spacer(Modifier.height(6.dp))
            Text(detail(ctx.resources, item), fontSize = 12.sp, color = if (item.status == Status.ERROR) C.danger else C.muted, maxLines = 2)
            if (item.dest != null) {
                val failed = remote.firstOrNull { it.state == UState.FAILED }
                val line = when {
                    target == null -> stringResource(R.string.cloud_err_storage_gone)
                    item.status != Status.DONE -> if (item.chunks > 0) stringResource(R.string.dest_direct, target.displayName, item.chunk, item.chunks)
                        else stringResource(R.string.dest_pending, target.displayName)
                    failed != null -> stringResource(R.string.dest_failed, target.displayName, failed.error ?: "")
                    remote.isNotEmpty() && remote.all { it.state == UState.DONE } -> stringResource(R.string.dest_done, target.displayName)
                    else -> stringResource(R.string.dest_uploading, target.displayName,
                        (100f * remote.sumOf { it.sent } / remote.sumOf { it.size }.coerceAtLeast(1)).toInt())
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.CloudUpload, null, tint = if (failed != null) C.danger else C.info, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(line, fontSize = 12.sp, color = if (failed != null) C.danger else C.info, maxLines = 2)
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        when (item.status) {
            Status.ACTIVE, Status.QUEUED -> RoundIcon(Icons.Rounded.Pause, stringResource(R.string.action_pause)) { Downloads.pause(item.id) }
            Status.SEEDING -> RoundIcon(Icons.Rounded.Stop, stringResource(R.string.action_stop_seeding), C.success) { Downloads.pause(item.id) }
            Status.PAUSED -> RoundIcon(Icons.Rounded.PlayArrow, stringResource(R.string.action_resume), C.info) { Downloads.resume(item.id) }
            Status.ERROR -> RoundIcon(Icons.Rounded.Refresh, stringResource(R.string.action_retry), C.info) { Downloads.resume(item.id) }
            Status.DONE -> if (item.dest != null) RoundIcon(Icons.Rounded.Link, stringResource(R.string.menu_copy_remote_link), C.info) { copyRemoteLink(ctx, remote) }
                else RoundIcon(Icons.Rounded.Share, stringResource(R.string.action_share)) { share(ctx, item) }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.action_more), tint = C.muted) }
            DropdownMenu(menu, { menu = false }) {
                if (item.status == Status.DONE && item.dest == null) {
                    DropdownMenuItem({ Text(stringResource(R.string.action_open)) }, { menu = false; open(ctx, item) })
                    DropdownMenuItem({ Text(stringResource(R.string.menu_send_to)) }, { menu = false; sendTo = true })
                }
                if (item.dest != null && remote.isNotEmpty()) {
                    DropdownMenuItem({ Text(stringResource(R.string.menu_copy_remote_link)) }, { menu = false; copyRemoteLink(ctx, remote) })
                    if (remote.any { it.state == UState.FAILED })
                        DropdownMenuItem({ Text(stringResource(R.string.action_retry_upload)) }, {
                            menu = false; remote.filter { it.state == UState.FAILED }.forEach { Cloud.retry(it.id) }
                        })
                }
                if (item.isTorrent && item.status != Status.DONE) {
                    DropdownMenuItem({ Text(stringResource(R.string.menu_torrent_files)) }, { menu = false; filesFor = item })
                    DropdownMenuItem({ Text((if (item.sequential) "✓ " else "") + stringResource(R.string.menu_sequential)) },
                        { menu = false; Downloads.setSequential(item.id, !item.sequential) })
                }
                if (item.status == Status.DONE && !item.isTorrent && item.dest == null) DropdownMenuItem({ Text(stringResource(R.string.menu_sha256)) }, {
                    menu = false; sums = true
                })
                DropdownMenuItem({ Text(stringResource(R.string.menu_copy_link)) }, {
                    menu = false
                    (ctx.getSystemService(android.content.ClipboardManager::class.java))
                        .setPrimaryClip(android.content.ClipData.newPlainText(item.name, item.url))
                })
                DropdownMenuItem({ Text(stringResource(R.string.menu_delete), color = C.danger) }, { menu = false; askRemove(item.id) })
            }
        }
    }
}

@Composable
internal fun Badge(t: String, c: Color) {
    Text(t, color = c, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(CircleShape).background(c.copy(alpha = 0.14f)).padding(horizontal = 8.dp, vertical = 2.dp))
}

private fun detail(r: android.content.res.Resources, i: Item): String {
    val size = if (i.total > 0) r.getString(R.string.size_of, fmtBytes(i.done), fmtBytes(i.total)) else fmtBytes(i.done)
    val peers = r.getQuantityString(R.plurals.peers, i.connections, i.connections)
    return when (i.status) {
        Status.ERROR -> i.error ?: r.getString(R.string.error_generic)
        Status.PAUSED -> if (!i.resumable) r.getString(R.string.detail_no_resume, size) else size
        Status.QUEUED -> r.getString(R.string.detail_queued)
        Status.SEEDING -> r.getString(R.string.detail_seeding, java.text.NumberFormat.getInstance().apply {
            minimumFractionDigits = 2; maximumFractionDigits = 2 }.format(i.ratio), peers)
        Status.DONE -> "${fmtBytes(i.total)} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(i.date))}"
        Status.ACTIVE -> when {
            i.isTorrent && i.total <= 0 -> r.getString(R.string.detail_torrent_searching)
            i.isTorrent -> buildList {
                add(size); i.eta?.let { add(r.getString(R.string.eta_left, fmtEta(it))) }
                add("$peers · ${r.getQuantityString(R.plurals.sources, i.seeds, i.seeds)}")
            }.joinToString("  ·  ")
            i.stalled -> r.getString(R.string.detail_stalled, size)
            else -> buildList {
                add(size); i.eta?.let { add(r.getString(R.string.eta_left, fmtEta(it))) }
                add(r.getQuantityString(R.plurals.connections, i.connections, i.connections))
            }.joinToString("  ·  ")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilesSheet(item: Item, onDismiss: () -> Unit) {
    val files = remember { Downloads.torrentFiles(item.id) }
    val skip = remember { mutableStateListOf<Int>() }
    ModalBottomSheet(onDismiss, containerColor = C.sheet) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(stringResource(R.string.torrent_files), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            if (files == null) {
                Text(stringResource(R.string.torrent_files_pending), color = C.muted)
            } else {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(files.size) { i ->
                        val (path, size) = files[i]
                        Row(Modifier.fillMaxWidth().clickable { if (i in skip) skip.remove(i) else skip.add(i) }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(i !in skip, { if (it) skip.remove(i) else skip.add(i) },
                                colors = CheckboxDefaults.colors(checkedColor = C.accentA))
                            Column(Modifier.weight(1f)) {
                                Text(path.substringAfterLast('/'), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                                Text(fmtBytes(size), fontSize = 12.sp, color = C.muted)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                PrimaryButton(stringResource(R.string.action_apply), Icons.Rounded.Check, Modifier.fillMaxWidth()) {
                    Downloads.setSkipped(item.id, skip.toSet()); onDismiss()
                }
            }
        }
    }
}

private fun uriFor(ctx: android.content.Context, item: Item) =
    FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", File(item.path))

private fun open(ctx: android.content.Context, item: Item) {
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uriFor(ctx, item),
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(item.path).extension.lowercase()) ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }.onFailure { android.widget.Toast.makeText(ctx, ctx.getString(R.string.no_app_to_open), android.widget.Toast.LENGTH_SHORT).show() }
}

private fun share(ctx: android.content.Context, item: Item) {
    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("*/*")
        .putExtra(Intent.EXTRA_STREAM, uriFor(ctx, item)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), item.name))
}

@Composable
private fun EmptyState(all: Boolean, onAdd: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Box(Modifier.size(84.dp).clip(RoundedCornerShape(24.dp)).background(C.logo), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.KeyboardDoubleArrowDown, null, tint = C.onAccent, modifier = Modifier.size(48.dp))
        }
        Spacer(Modifier.height(18.dp))
        Text(if (all) stringResource(R.string.empty_title_first) else stringResource(R.string.empty_title_none), fontSize = 20.sp, fontWeight = FontWeight.Bold)
        if (all) {
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.empty_hint),
                color = C.muted, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            PrimaryButton(stringResource(R.string.action_add_link), Icons.Rounded.Add, onClick = onAdd)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember {
        val clip = ctx.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
            ?.getItemAt(0)?.text?.toString().orEmpty()
        mutableStateOf(if (clip.startsWith("http")) clip else "")
    }
    val expanded = remember(text) { expandLinks(text) }
    val urls = expanded.orEmpty()
    var dest by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismiss, containerColor = C.sheet) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(R.string.add_links_title), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 260.dp),
                placeholder = { Text(stringResource(R.string.add_links_placeholder)) }, shape = RoundedCornerShape(12.dp))
            Text(when {
                expanded == null -> stringResource(R.string.links_too_many, BULK_MAX)
                urls.isEmpty() -> stringResource(R.string.add_links_none)
                else -> pluralStringResource(R.plurals.links_ready, urls.size, urls.size)
            }, color = if (expanded == null) C.danger else if (urls.isEmpty()) C.faint else C.success, fontSize = 13.sp)
            DestinationChips(dest) { dest = it }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(stringResource(R.string.action_later), modifier = Modifier.weight(1f)) {
                    Downloads.addMany(urls, paused = true, dest = dest); onDismiss()
                }
                PrimaryButton(stringResource(R.string.action_download), Icons.Rounded.Download, Modifier.weight(1f), enabled = urls.isNotEmpty()) {
                    Downloads.addMany(urls, paused = false, dest = dest); onDismiss()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(s: Settings, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismiss, containerColor = C.sheet) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text(stringResource(R.string.settings), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            AppearanceSection(s)
            HorizontalDivider(color = C.stroke)
            ModeCard()
            Toggle(stringResource(R.string.set_ask_download), stringResource(R.string.set_ask_download_hint), s.askBeforeDownload) {
                Downloads.updateSettings(s.copy(askBeforeDownload = it))
            }
            Stepper(stringResource(R.string.set_concurrent), s.maxConcurrent, 1..10) { Downloads.updateSettings(s.copy(maxConcurrent = it)) }
            Stepper(stringResource(R.string.set_connections), s.connections, 1..32) { Downloads.updateSettings(s.copy(connections = it)) }
            Text(stringResource(R.string.set_connections_hint), color = C.faint, fontSize = 12.sp)
            val limits = listOf(0, 512, 1024, 2048, 5120, 10240, 25600)
            Column {
                Text(stringResource(R.string.set_speed_limit), fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    limits.forEach { l ->
                        Chip(if (l == 0) stringResource(R.string.limit_none) else fmtSpeed(l * 1024L), s.speedLimitKBs == l) {
                            Downloads.updateSettings(s.copy(speedLimitKBs = l))
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.set_organize), fontSize = 14.sp)
                    Text(stringResource(R.string.set_organize_hint), color = C.muted, fontSize = 12.sp)
                }
                Switch(s.organize, { Downloads.updateSettings(s.copy(organize = it)) },
                    colors = SwitchDefaults.colors(checkedTrackColor = C.accentA))
            }
            val pickDir = rememberFolderPicker { Downloads.updateSettings(Downloads.settings.value.copy(downloadDir = it)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable(onClick = pickDir)) {
                    Text(stringResource(R.string.set_download_dir), fontSize = 14.sp)
                    Text(s.downloadDir.takeIf { it.isNotBlank() }?.let(::shortPath) ?: stringResource(R.string.downloads_folder),
                        color = C.muted, fontSize = 12.sp)
                }
                if (s.downloadDir.isNotBlank()) TextButton({ Downloads.updateSettings(s.copy(downloadDir = "")) }) {
                    Text(stringResource(R.string.folder_reset), color = C.accentA)
                }
                IconButton(pickDir) { Icon(Icons.Rounded.Folder, stringResource(R.string.folder_other), tint = C.accentA) }
            }
            Toggle(stringResource(R.string.set_delete_ask), stringResource(R.string.set_delete_ask_hint), s.deleteAsk) {
                Downloads.updateSettings(s.copy(deleteAsk = it))
            }
            if (!s.deleteAsk) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(stringResource(R.string.remove_keep_file), !s.deleteFiles) { Downloads.updateSettings(s.copy(deleteFiles = false)) }
                Chip(stringResource(R.string.menu_delete_file), s.deleteFiles) { Downloads.updateSettings(s.copy(deleteFiles = true)) }
            }

            ExtraSettings(s)

            HorizontalDivider(color = C.stroke)
            Text(stringResource(R.string.set_torrents), fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Column {
                Text(stringResource(R.string.set_seed_after), fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0f, 0.5f, 1f, 2f, 5f).forEach { r ->
                        val l = if (r == 0f) stringResource(R.string.seed_no)
                            else stringResource(R.string.seed_ratio, java.text.NumberFormat.getInstance().format(r))
                        Chip(l, s.seedRatio == r) { Downloads.updateSettings(s.copy(seedRatio = r)) }
                    }
                }
            }
            if (s.seedRatio > 0f) {
                Column {
                    Text(stringResource(R.string.set_seed_max), fontSize = 14.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0 to stringResource(R.string.speed_unlimited), 30 to "30 min", 60 to "1 h", 180 to "3 h", 1440 to "24 h").forEach { (m, l) ->
                            Chip(l, s.seedMinutes == m) { Downloads.updateSettings(s.copy(seedMinutes = m)) }
                        }
                    }
                }
            }
            Column {
                Text(stringResource(R.string.set_upload_limit), fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0, 128, 256, 512, 1024, 5120).forEach { l ->
                        Chip(if (l == 0) stringResource(R.string.limit_none) else fmtSpeed(l * 1024L), s.uploadLimitKBs == l) {
                            Downloads.updateSettings(s.copy(uploadLimitKBs = l))
                        }
                    }
                }
            }
            Stepper(stringResource(R.string.set_max_peers), s.maxPeers / 50, 1..20) { Downloads.updateSettings(s.copy(maxPeers = it * 50)) }
            Text(pluralStringResource(R.plurals.total_connections, s.maxPeers, s.maxPeers), color = C.faint, fontSize = 12.sp)
            Column {
                Text(stringResource(R.string.set_encryption), fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to stringResource(R.string.enc_forced), 1 to stringResource(R.string.enc_preferred), 2 to stringResource(R.string.enc_disabled)).forEach { (v, l) ->
                        Chip(l, s.encryption == v) { Downloads.updateSettings(s.copy(encryption = v)) }
                    }
                }
            }
            Column {
                Text(stringResource(R.string.set_listen_port), fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to stringResource(R.string.port_random), 6881 to "6881", 51413 to "51413", 49160 to "49160").forEach { (v, l) ->
                        Chip(l, s.listenPort == v) { Downloads.updateSettings(s.copy(listenPort = v)) }
                    }
                }
            }
            Toggle("DHT", stringResource(R.string.set_dht_hint), s.dht) { Downloads.updateSettings(s.copy(dht = it)) }
            Toggle(stringResource(R.string.set_lsd), stringResource(R.string.set_lsd_hint), s.lsd) { Downloads.updateSettings(s.copy(lsd = it)) }
            Toggle("uTP", stringResource(R.string.set_utp_hint), s.utp) { Downloads.updateSettings(s.copy(utp = it)) }
            Toggle(stringResource(R.string.set_extra_trackers), stringResource(R.string.set_extra_trackers_hint), s.extraTrackers) {
                Downloads.updateSettings(s.copy(extraTrackers = it))
            }
            Toggle(stringResource(R.string.set_seq_default), stringResource(R.string.set_seq_default_hint), s.sequentialDefault) {
                Downloads.updateSettings(s.copy(sequentialDefault = it))
            }
        }
    }
}

@Composable
internal fun Toggle(title: String, subtitle: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            Text(subtitle, color = C.muted, fontSize = 12.sp)
        }
        Switch(value, onChange, colors = SwitchDefaults.colors(checkedTrackColor = C.accentA))
    }
}

/** « Apparence » : Automatique puis les thèmes de docs/themes.json, appliqués à la volée. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceSection(s: Settings) {
    val ctx = LocalContext.current
    val lang = androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language
    val themes = remember { Themes.all(ctx) }
    val sysDark = androidx.compose.foundation.isSystemInDarkTheme()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.set_appearance), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val auto = listOf(Themes.resolve(ctx, Themes.AUTO, false), Themes.resolve(ctx, Themes.AUTO, true))
            ThemeTile(stringResource(R.string.theme_auto), if (sysDark) auto.reversed() else auto, s.theme == Themes.AUTO) {
                Downloads.updateSettings(s.copy(theme = Themes.AUTO))
            }
            val mat = listOf(Themes.material(ctx, false), Themes.material(ctx, true))
            ThemeTile("Material You", if (sysDark) mat.reversed() else mat, s.theme == Themes.MATERIAL) {
                Downloads.updateSettings(s.copy(theme = Themes.MATERIAL))
            }
            themes.forEach { p ->
                ThemeTile(p.name(lang), listOf(p), s.theme == p.id) { Downloads.updateSettings(s.copy(theme = p.id)) }
            }
        }
    }
}

/** Vignette : mini-aperçu (fond, carte, barre en dégradé) ; « Automatique » montre ses deux thèmes côte à côte. */
@Composable
private fun ThemeTile(name: String, previews: List<Palette>, selected: Boolean, onClick: () -> Unit) {
    val desc = stringResource(R.string.theme_cd, name)
    Column(
        Modifier.width(96.dp).clip(RoundedCornerShape(14.dp))
            .border(if (selected) 2.dp else 1.dp, if (selected) C.accentA else C.stroke, RoundedCornerShape(14.dp))
            .selectable(selected, role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = desc }
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().height(58.dp).clip(RoundedCornerShape(9.dp))) {
            previews.forEach { p ->
                Box(Modifier.weight(1f).fillMaxHeight().background(p.bg).padding(6.dp)) {
                    Column(Modifier.fillMaxSize().clip(RoundedCornerShape(5.dp)).background(p.surface)
                        .border(1.dp, p.stroke, RoundedCornerShape(5.dp)).padding(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.fillMaxWidth(0.7f).height(4.dp).clip(CircleShape).background(p.text))
                        Box(Modifier.fillMaxWidth(0.45f).height(3.dp).clip(CircleShape).background(p.muted))
                        Spacer(Modifier.weight(1f))
                        Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(p.flow))
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (selected) { Icon(Icons.Rounded.Check, null, tint = C.accentA, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(3.dp)) }
            Text(name, fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

/** Mode root (module Vector actif dans Brave) ou sans root (partage / Ouvrir avec / presse-papiers). */
@Composable
private fun ModeCard() {
    val root = remember { ModuleStatus.isActive() }
    val color = if (root) C.success else C.info
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(color.copy(alpha = 0.10f))
            .border(1.dp, color.copy(alpha = 0.3f), RoundedCornerShape(14.dp)).padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (root) Icons.Rounded.Bolt else Icons.Rounded.Share, null, tint = color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (root) stringResource(R.string.mode_root) else stringResource(R.string.mode_noroot), fontWeight = FontWeight.SemiBold, color = color)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            if (root) stringResource(R.string.mode_root_desc) else stringResource(R.string.mode_noroot_desc),
            fontSize = 12.sp, color = C.muted,
        )
    }
}

@Composable
internal fun Stepper(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Row(Modifier.clip(CircleShape).background(C.well).border(1.dp, C.stroke, CircleShape).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(Icons.Rounded.Remove, stringResource(R.string.cd_decrease)) { if (value > range.first) onChange(value - 1) }
            Text("$value", fontWeight = FontWeight.Bold, modifier = Modifier.width(40.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            RoundIcon(Icons.Rounded.Add, stringResource(R.string.cd_increase)) { if (value < range.last) onChange(value + 1) }
        }
    }
}

/** Copie le lien distant (URL pré-signée 7 j pour S3) d'un téléchargement envoyé dans un stockage. */
private fun copyRemoteLink(ctx: android.content.Context, remote: List<UploadItem>) {
    val links = remote.filter { it.state == UState.DONE }.mapNotNull { Cloud.link(it.id) }
    if (links.isEmpty()) {
        android.widget.Toast.makeText(ctx, ctx.getString(R.string.cloud_not_sent_yet), android.widget.Toast.LENGTH_SHORT).show(); return
    }
    copyText(ctx, links.joinToString("\n"))
}

fun copyText(ctx: android.content.Context, text: String) {
    ctx.getSystemService(android.content.ClipboardManager::class.java)
        .setPrimaryClip(android.content.ClipData.newPlainText("Rafale", text))
    android.widget.Toast.makeText(ctx, ctx.getString(R.string.link_copied), android.widget.Toast.LENGTH_SHORT).show()
}
