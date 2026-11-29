package com.liam.rafale

import androidx.compose.material.icons.rounded.Check
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.BorderStroke
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liam.rafale.ui.*

/** Demande reçue du module Brave, d'un partage ou de « Ouvrir avec ». */
data class Capture(val url: String, val name: String, val size: Long, val referrer: String?, val cookies: String?, val userAgent: String?)

/** Règle par site qui s'applique à la capture (domaine du lien ou de la page d'origine). */
fun ruleOf(c: Capture) = ruleFor(Downloads.settings.value.siteRules, c.url, c.name, c.referrer)

class CaptureActivity : ComponentActivity() {
    /** File des liens reçus : on affiche le plus récent, les autres attendent derrière. */
    private val queue = mutableStateListOf<Capture>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val first = parse(intent) ?: run { finish(); return }
        if (!Downloads.settings.value.askBeforeDownload || ruleOf(first)?.auto == true) {
            window.setDimAmount(0f)          // rien ne s'affiche : départ direct + notification
            startDirect(first); finish(); return
        }
        queue.add(first)
        setContent {
            RafaleTheme {
                val current = queue.lastOrNull()
                if (current != null) {
                    key(current) {
                        CaptureCard(current, waiting = queue.size - 1,
                            onAll = { launch -> queue.forEach(launch); queue.clear(); finish() },
                            close = { queue.remove(current); if (queue.isEmpty()) finish() })
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val c = parse(intent) ?: return
        if (!Downloads.settings.value.askBeforeDownload || ruleOf(c)?.auto == true) { startDirect(c); if (queue.isEmpty()) finish(); return }
        if (queue.none { it.url == c.url }) queue.add(c)
    }

    /** « Demander avant de télécharger » désactivé ou règle « sans demander » : on lance tout de suite (torrents compris), destination de la règle. */
    private fun startDirect(c: Capture) {
        val r = ruleOf(c)
        val id = Downloads.add(c.url, c.name, c.referrer, c.cookies, c.userAgent,
            dest = r?.dest?.takeIf { Cloud.storage(it) != null }, dir = r?.dir, folder = r?.folder) ?: return   // déjà en cours
        Notifier.started(this, id, c.name.ifBlank { c.url })
    }

    private fun parse(i: Intent): Capture? {
        val url = when (i.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)?.let { Regex("https?://\\S+").find(it)?.value }
            Intent.ACTION_VIEW -> i.data?.let { uri ->
                when (uri.scheme) {
                    "content", "file" -> torrentFromUri(uri) ?: return null
                    else -> i.dataString
                }
            }
            else -> i.getStringExtra("url")
        } ?: return null
        val name = i.getStringExtra("filename")?.takeIf { it.isNotBlank() && it != urlSegment(url) }
            ?: nameFromUrl(url)
        // torrent : nom et taille lus dans le fichier
        if (url.endsWith(".torrent") && url.startsWith("/")) {
            val ti = runCatching { org.libtorrent4j.TorrentInfo(java.io.File(url)) }.getOrNull()
                ?: run { android.widget.Toast.makeText(this, getString(R.string.capture_unreadable_torrent), android.widget.Toast.LENGTH_LONG).show(); return null }
            return Capture(url, ti.name(), ti.totalSize(), null, null, null)
        }
        if (url.startsWith("magnet:")) {
            val dn = Regex("[?&]dn=([^&]+)").find(url)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            return Capture(url, dn ?: "Torrent", -1, null, null, null)
        }
        return Capture(url, name, i.getLongExtra("size", -1), i.getStringExtra("referrer"),
            i.getStringExtra("cookies"), i.getStringExtra("userAgent"))
    }

    /** Copie le .torrent reçu (content://) dans le dossier privé de l'app et renvoie son chemin. */
    private fun torrentFromUri(uri: android.net.Uri): String? = runCatching {
        val dir = java.io.File(filesDir, "torrents").apply { mkdirs() }
        val f = java.io.File(dir, "${System.currentTimeMillis()}.torrent")
        contentResolver.openInputStream(uri)!!.use { inp -> f.outputStream().use { inp.copyTo(it) } }
        f.path
    }.getOrNull()
}

@Composable
private fun CaptureCard(c: Capture, waiting: Int, onAll: (launch: (Capture) -> Unit) -> Unit, close: () -> Unit) {
    var name by remember { mutableStateOf(c.name) }
    val rule = remember { ruleOf(c) }                         // règle par site : destination pré-remplie
    var dest by remember { mutableStateOf(rule?.dest?.takeIf { Cloud.storage(it) != null }) }
    var dir by remember { mutableStateOf(rule?.dir) }      // dossier local choisi (null = dossier par défaut)
    val pick = rememberFolderPicker { dir = it; dest = null }
    val storages by Cloud.storages.collectAsState()
    val targets = storages   // tout stockage peut servir de destination directe
    var destMenu by remember { mutableStateOf(false) }
    val cat = Category.of(name)
    val ext = name.substringAfterLast('.', "").uppercase().take(5)
    val host = runCatching { java.net.URI(c.url).host }.getOrNull()
    val meta = listOfNotNull(stringResource(cat.titleRes), c.size.takeIf { it > 0 }?.let(::fmtBytes), host).joinToString("  ·  ")
    val settings by Downloads.settings.collectAsState()

    val target = targets.firstOrNull { it.id == dest }
    var folder by remember(dest) { mutableStateOf(rule?.takeIf { it.dest == dest }?.folder ?: target?.folder ?: "") }
    // dossier distant : transmis seulement s'il diffère de celui du stockage
    val folderArg = target?.let { cleanFolder(folder).takeIf { f -> f != cleanFolder(it.folder) } }
    fun addOne(x: Capture, xName: String, paused: Boolean) =
        Downloads.add(x.url, xName, x.referrer, x.cookies, x.userAgent, paused, dest = dest, dir = dir, folder = folderArg)

    fun start(paused: Boolean) {
        addOne(c, name, paused)
        close()
    }
    val defaultLabel = settings.downloadDir.takeIf { it.isNotBlank() }?.let(::shortPath) ?: stringResource(R.string.downloads_folder)

    // clic hors de la carte = annuler (sources d'interaction mémorisées : sinon chaque recomposition recrée les deux nœuds cliquables)
    val outside = remember { MutableInteractionSource() }
    val absorb = remember { MutableInteractionSource() }
    Box(Modifier.fillMaxSize().clickable(outside, null, onClick = close).imePadding(),
        contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(20.dp).widthIn(max = 520.dp).fillMaxWidth()
                .clip(RoundedCornerShape(22.dp)).backdrop()
                .border(1.dp, C.stroke, RoundedCornerShape(22.dp))
                .clickable(absorb, null) {}   // absorbe les clics
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(C.info))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.capture_title), color = C.info, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    if (waiting > 0) {
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.capture_waiting, waiting), color = C.faint, fontSize = 12.sp)
                    }
                    Spacer(Modifier.weight(1f))
                    Icon(Icons.Rounded.Close, stringResource(R.string.action_close), tint = C.muted, modifier = Modifier.size(22.dp).clickable(onClick = close))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconTile(cat, 56.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BasicTextField(name, { name = it }, singleLine = true,
                                textStyle = TextStyle(color = C.text, fontSize = 17.sp, fontWeight = FontWeight.Bold),
                                cursorBrush = SolidColor(C.accentA), modifier = Modifier.weight(1f, fill = false))
                            if (ext.isNotEmpty()) {
                                Spacer(Modifier.width(8.dp))
                                Text(ext, color = cat.color, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(cat.color.copy(alpha = 0.15f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(meta, color = C.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                // destination : dossier par défaut, récents, autre dossier, ou un stockage « télécharger directement »
                BoxWithConstraints {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.well)
                            .border(1.dp, if (target != null) C.info.copy(alpha = 0.4f) else C.stroke, RoundedCornerShape(12.dp))
                            .clickable { destMenu = true }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (target != null) Icons.Rounded.CloudUpload else Icons.Rounded.Folder, null,
                            tint = if (target != null) C.info else C.accentA, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(target?.let { stringResource(R.string.dest_storage, it.displayName) } ?: dir?.let(::shortPath) ?: defaultLabel,
                            fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f))
                        Icon(Icons.Rounded.ExpandMore, null, tint = C.muted, modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(destMenu, { destMenu = false }, Modifier.width(maxWidth),
                        shape = RoundedCornerShape(18.dp), containerColor = C.surface,
                        border = BorderStroke(1.dp, C.stroke), shadowElevation = 12.dp) {
                        MenuSection(stringResource(R.string.dest_section_phone))
                        DestItem(Icons.Rounded.Folder, C.accentA, defaultLabel, shortPath(Downloads.baseDir),
                            target == null && dir == null) { dest = null; dir = null; destMenu = false }
                        settings.recentDirs.filter { it != Downloads.baseDir }.forEach { p ->
                            DestItem(Icons.Rounded.History, C.accentA, p.trimEnd('/').substringAfterLast('/'), shortPath(p),
                                target == null && dir == p) { dest = null; dir = p; destMenu = false }
                        }
                        DestItem(Icons.Rounded.CreateNewFolder, C.accentA, stringResource(R.string.folder_other),
                            stringResource(R.string.folder_other_hint), false) { destMenu = false; pick() }
                        if (targets.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(vertical = 6.dp, horizontal = 14.dp), color = C.stroke)
                            MenuSection(stringResource(R.string.dest_section_cloud))
                            targets.forEach { s ->
                                DestItem(s.kind.icon, C.info, s.displayName, s.kind.title, target?.id == s.id) { dest = s.id; destMenu = false }
                            }
                        }
                    }
                }
                // stockage : dossier distant modifiable pour ce téléchargement
                if (target != null) Column {
                    var browsing by remember { mutableStateOf(false) }
                    if (browsing) FolderBrowser(target, folder, onPick = { folder = it; browsing = false }) { browsing = false }
                    Text(stringResource(R.string.remote_folder), color = C.muted, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.well)
                        .border(1.dp, C.stroke, RoundedCornerShape(12.dp)), verticalAlignment = Alignment.CenterVertically) {
                        BasicTextField(folder, { folder = it }, singleLine = true,
                            textStyle = TextStyle(color = C.text, fontSize = 13.sp), cursorBrush = SolidColor(C.accentA),
                            modifier = Modifier.weight(1f).padding(12.dp))
                        Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable { browsing = true }.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.FolderOpen, null, tint = C.accentA, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.browse), color = C.accentA, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            HorizontalDivider(color = C.stroke)
            if (waiting > 0) {
                Text(stringResource(R.string.capture_download_all, waiting + 1), color = C.accentA, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 20.dp, top = 14.dp).clickable { onAll { addOne(it, it.name, false) } })
            }
            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(stringResource(R.string.action_later), modifier = Modifier.weight(1f)) { start(paused = true) }
                PrimaryButton(stringResource(R.string.action_download), Icons.Rounded.Download, Modifier.weight(1.3f)) { start(paused = false) }
            }
        }
    }
}

@Composable
private fun MenuSection(title: String) =
    Text(title.uppercase(), color = C.faint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp,
        modifier = Modifier.padding(start = 18.dp, top = 10.dp, bottom = 4.dp))

/** Ligne du menu de destination : pastille d'icône, titre, sous-titre, coche si sélectionnée. */
@Composable
private fun DestItem(icon: ImageVector, tint: Color, title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp).clip(RoundedCornerShape(12.dp))
            .background(if (selected) tint.copy(alpha = 0.10f) else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = C.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) Icon(Icons.Rounded.Check, null, tint = tint, modifier = Modifier.size(18.dp))
    }
}

/** Sélecteur de dossier du système → chemin réel où l'app peut écrire (mémorisé dans les récents), sinon message. */
@Composable
fun rememberFolderPicker(onPicked: (String) -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = runCatching { treePath(uri.authority, DocumentsContract.getTreeDocumentId(uri)) }.getOrNull()
        val err = when {
            path == null -> R.string.folder_unsupported
            !Downloads.writable(path) ->
                if (Environment.isExternalStorageManager()) R.string.folder_not_writable else R.string.folder_need_access
            else -> null
        }
        if (err != null) Toast.makeText(ctx, ctx.getString(err), Toast.LENGTH_LONG).show()
        else { Downloads.rememberDir(path!!); onPicked(path) }
    }
    return { runCatching { launcher.launch(null) } }
}
