package com.liam.rafale

import android.content.Intent
import android.os.Bundle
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

class CaptureActivity : ComponentActivity() {
    /** File des liens reçus : on affiche le plus récent, les autres attendent derrière. */
    private val queue = mutableStateListOf<Capture>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val first = parse(intent) ?: run { finish(); return }
        if (!Downloads.settings.value.askBeforeDownload) {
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
                            onAll = { paused, dest ->
                                queue.forEach { Downloads.add(it.url, it.name, it.referrer, it.cookies, it.userAgent, paused, dest = dest) }
                                queue.clear(); finish()
                            },
                            close = { queue.remove(current); if (queue.isEmpty()) finish() })
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val c = parse(intent) ?: return
        if (!Downloads.settings.value.askBeforeDownload) { startDirect(c); if (queue.isEmpty()) finish(); return }
        if (queue.none { it.url == c.url }) queue.add(c)
    }

    /** « Demander avant de télécharger » désactivé : on lance tout de suite (torrents compris). */
    private fun startDirect(c: Capture) {
        val id = Downloads.add(c.url, c.name, c.referrer, c.cookies, c.userAgent) ?: return   // déjà en cours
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
        val name = i.getStringExtra("filename")?.takeIf { it.isNotBlank() }
            ?: runCatching { java.net.URLDecoder.decode(url.substringBefore('?').substringAfterLast('/'), "UTF-8") }.getOrDefault("")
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
private fun CaptureCard(c: Capture, waiting: Int, onAll: (paused: Boolean, dest: String?) -> Unit, close: () -> Unit) {
    var name by remember { mutableStateOf(c.name) }
    var dest by remember { mutableStateOf<String?>(null) }
    val storages by Cloud.storages.collectAsState()
    val targets = storages   // tout stockage peut servir de destination directe
    var destMenu by remember { mutableStateOf(false) }
    val cat = Category.of(name)
    val ext = name.substringAfterLast('.', "").uppercase().take(5)
    val host = runCatching { java.net.URI(c.url).host }.getOrNull()
    val meta = listOfNotNull(stringResource(cat.titleRes), c.size.takeIf { it > 0 }?.let(::fmtBytes), host).joinToString("  ·  ")
    val settings by Downloads.settings.collectAsState()

    fun start(paused: Boolean) {
        Downloads.add(c.url, name, c.referrer, c.cookies, c.userAgent, paused, dest = dest)
        close()
    }

    // clic hors de la carte = annuler
    Box(Modifier.fillMaxSize().clickable(MutableInteractionSource(), null, onClick = close).imePadding(),
        contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(20.dp).widthIn(max = 520.dp).fillMaxWidth()
                .clip(RoundedCornerShape(22.dp)).backdrop()
                .border(1.dp, C.stroke, RoundedCornerShape(22.dp))
                .clickable(MutableInteractionSource(), null) {}   // absorbe les clics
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
                // destination : Téléchargements/Rafale ou un stockage « télécharger directement »
                val target = targets.firstOrNull { it.id == dest }
                Box {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.well)
                            .border(1.dp, if (target != null) C.info.copy(alpha = 0.4f) else C.stroke, RoundedCornerShape(12.dp))
                            .then(if (targets.isNotEmpty()) Modifier.clickable { destMenu = true } else Modifier).padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (target != null) Icons.Rounded.CloudUpload else Icons.Rounded.Folder, null,
                            tint = if (target != null) C.info else C.accentA, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(target?.let { stringResource(R.string.dest_storage, it.displayName) } ?: stringResource(R.string.downloads_folder),
                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (targets.isNotEmpty()) Icon(Icons.Rounded.ExpandMore, null, tint = C.muted, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.weight(1f))
                        Text(pluralStringResource(R.plurals.connections, settings.connections, settings.connections), color = C.faint, fontSize = 12.sp)
                    }
                    DropdownMenu(destMenu, { destMenu = false }) {
                        DropdownMenuItem({ Text(stringResource(R.string.downloads_folder)) }, { dest = null; destMenu = false },
                            leadingIcon = { Icon(Icons.Rounded.Folder, null, tint = C.accentA) })
                        targets.forEach { s ->
                            DropdownMenuItem({ Text(s.displayName) }, { dest = s.id; destMenu = false },
                                leadingIcon = { Icon(s.kind.icon, null, tint = C.info) })
                        }
                    }
                }
            }
            HorizontalDivider(color = C.stroke)
            if (waiting > 0) {
                Text(stringResource(R.string.capture_download_all, waiting + 1), color = C.accentA, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 20.dp, top = 14.dp).clickable { onAll(false, dest) })
            }
            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(stringResource(R.string.action_later), modifier = Modifier.weight(1f)) { start(paused = true) }
                PrimaryButton(stringResource(R.string.action_download), Icons.Rounded.Download, Modifier.weight(1.3f)) { start(paused = false) }
            }
        }
    }
}
