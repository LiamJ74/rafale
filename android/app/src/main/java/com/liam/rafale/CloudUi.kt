package com.liam.rafale

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liam.rafale.ui.*
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

val Kind.icon: ImageVector get() = when (this) {
    Kind.S3 -> Icons.Rounded.Cloud
    Kind.WEBDAV -> Icons.Rounded.Public
    Kind.FTP -> Icons.Rounded.Dns
    Kind.SFTP, Kind.SCP -> Icons.Rounded.Terminal
    Kind.KDRIVE -> Icons.Rounded.CloudQueue
}

@Composable
fun StorageGlyph(kind: Kind, size: Int = 26) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size * 0.28f).dp)).background(C.info.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center) {
        Icon(kind.icon, null, tint = C.info, modifier = Modifier.size((size * 0.55f).dp))
    }
}

@Composable
private fun modeLabel(m: Mode) = stringResource(when (m) {
    Mode.MANUAL -> R.string.mode_manual
    Mode.AUTO -> R.string.mode_auto
    Mode.DIRECT -> R.string.mode_direct
})

// MARK: - écran « Cloud »

@Composable
fun CloudScreen(wide: Boolean) {
    val storages by Cloud.storages.collectAsState()
    val uploads by Cloud.uploads.collectAsState()
    var editing by remember { mutableStateOf<Storage?>(null) }
    editing?.let { StorageEditor(it) { editing = null } }

    LazyVerticalGrid(
        GridCells.Adaptive(if (wide) 400.dp else 320.dp),
        contentPadding = PaddingValues(start = if (wide) 8.dp else 16.dp, end = 16.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SideTitle(stringResource(R.string.cloud_storages))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    storages.forEach { s ->
                        Row(Modifier.clip(RoundedCornerShape(14.dp)).background(C.surface).border(1.dp, C.stroke, RoundedCornerShape(14.dp))
                            .clickable { editing = s }.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            StorageGlyph(s.kind)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(s.displayName.ifBlank { s.kind.title }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text("${s.kind.title}  ·  ${modeLabel(s.mode)}", fontSize = 11.sp,
                                    color = if (s.mode == Mode.MANUAL) C.muted else C.success)
                            }
                        }
                    }
                    AddStorageChip { editing = Storage(kind = it, port = 0) }
                }
                Spacer(Modifier.height(6.dp))
                SideTitle(stringResource(R.string.cloud_uploads))
            }
        }
        if (uploads.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.CloudUpload, null, tint = C.faint, modifier = Modifier.size(40.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(if (storages.isEmpty()) R.string.cloud_empty_none else R.string.cloud_empty_uploads),
                        fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.cloud_empty_hint), fontSize = 13.sp, color = C.muted,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        } else {
            items(uploads.size, key = { uploads[it].id }) { CloudRow(uploads[it], storages) }
        }
    }
}

@Composable
private fun AddStorageChip(onPick: (Kind) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.clip(RoundedCornerShape(14.dp)).background(C.accentA.copy(alpha = 0.14f))
            .border(1.dp, C.accentA.copy(alpha = 0.4f), RoundedCornerShape(14.dp)).clickable { menu = true }
            .padding(horizontal = 14.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Add, null, tint = C.accentA, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.cloud_add_storage), fontSize = 14.sp, color = C.accentA, fontWeight = FontWeight.SemiBold)
        }
        DropdownMenu(menu, { menu = false }) {
            Kind.entries.forEach { k ->
                DropdownMenuItem({ Text(stringResource(kindTitle(k))) }, { menu = false; onPick(k) },
                    leadingIcon = { Icon(k.icon, null, tint = C.info) })
            }
        }
    }
}

private fun kindTitle(k: Kind) = when (k) {
    Kind.S3 -> R.string.kind_s3
    Kind.WEBDAV -> R.string.kind_webdav
    Kind.FTP -> R.string.kind_ftp
    Kind.SFTP -> R.string.kind_sftp
    Kind.SCP -> R.string.kind_scp
    Kind.KDRIVE -> R.string.kind_kdrive
}

@Composable
private fun CloudRow(u: UploadItem, storages: List<Storage>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s = storages.firstOrNull { it.id == u.storageId }
    var menu by remember { mutableStateOf(false) }
    val where = s?.displayName ?: stringResource(R.string.cloud_err_storage_gone)
    val detail = when (u.state) {
        UState.UPLOADING -> "$where  ·  " + (u.error ?: stringResource(R.string.size_of, fmtBytes(u.sent), fmtBytes(u.size)))
        UState.QUEUED -> "$where  ·  " + stringResource(R.string.status_queued)
        UState.DONE -> "$where  ·  ${fmtBytes(u.size)}  ·  " +
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(u.date))
        UState.FAILED -> "$where  ·  ${u.error ?: stringResource(R.string.error_generic)}"
    }
    fun deleteRemote() = scope.launch {
        Cloud.deleteRemote(u.id)?.let {
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.cloud_delete_failed, it), android.widget.Toast.LENGTH_LONG).show()
        }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.surface)
            .border(1.dp, C.stroke, RoundedCornerShape(16.dp)).clickable { menu = true }.padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(Category.of(u.name), 42.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(u.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                when (u.state) {
                    UState.UPLOADING -> Text(stringResource(R.string.percent, (u.progress * 100).toInt()), color = C.info,
                        fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    UState.QUEUED -> Badge(stringResource(R.string.status_queued), C.info)
                    UState.DONE -> Badge(stringResource(R.string.cloud_sent), C.success)
                    UState.FAILED -> Badge(stringResource(R.string.status_failed), C.danger)
                }
            }
            if (u.state == UState.UPLOADING || u.state == UState.QUEUED) {
                Spacer(Modifier.height(8.dp))
                FlowBar(u.progress, indeterminate = u.state == UState.QUEUED)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                s?.let { Icon(it.kind.icon, null, tint = C.info, modifier = Modifier.size(12.dp)); Spacer(Modifier.width(5.dp)) }
                Text(detail, fontSize = 12.sp, color = if (u.state == UState.FAILED) C.danger else C.muted, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(8.dp))
        when (u.state) {
            UState.DONE -> RoundIcon(Icons.Rounded.Link, stringResource(R.string.menu_copy_link), C.info) {
                Cloud.link(u.id)?.let { copyText(ctx, it) }
            }
            UState.FAILED -> RoundIcon(Icons.Rounded.Refresh, stringResource(R.string.action_retry), C.info) { Cloud.retry(u.id) }
            else -> RoundIcon(Icons.Rounded.Close, stringResource(R.string.notif_cancel)) { Cloud.forget(u.id) }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.action_more), tint = C.muted) }
            DropdownMenu(menu, { menu = false }) {
                if (u.state == UState.DONE) DropdownMenuItem({ Text(stringResource(R.string.menu_copy_link)) }, {
                    menu = false; Cloud.link(u.id)?.let { copyText(ctx, it) }
                })
                if (u.state == UState.FAILED) DropdownMenuItem({ Text(stringResource(R.string.action_retry)) }, { menu = false; Cloud.retry(u.id) })
                if (u.state == UState.DONE || u.state == UState.FAILED) DropdownMenuItem(
                    { Text(stringResource(R.string.cloud_delete_remote), color = C.danger) }, { menu = false; deleteRemote() })
                DropdownMenuItem({ Text(stringResource(R.string.menu_remove)) }, { menu = false; Cloud.forget(u.id) })
            }
        }
    }
}

// MARK: - « Envoyer vers… »

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SendToSheet(item: Item, onDismiss: () -> Unit) {
    val storages by Cloud.storages.collectAsState()
    val picked = remember { mutableStateListOf<String>().apply { if (storages.size == 1) add(storages[0].id) } }
    ModalBottomSheet(onDismiss, containerColor = C.sheet) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.send_to_title), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("${item.name} · ${fmtBytes(item.total)}", fontSize = 13.sp, color = C.muted, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            if (storages.isEmpty()) {
                Text(stringResource(R.string.cloud_empty_none), color = C.faint, modifier = Modifier.padding(vertical = 18.dp))
                Text(stringResource(R.string.send_to_configure), color = C.muted, fontSize = 13.sp)
            }
            storages.forEach { s ->
                val on = s.id in picked
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { if (on) picked.remove(s.id) else picked.add(s.id) }
                    .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(on, { if (it) picked.add(s.id) else picked.remove(s.id) }, colors = CheckboxDefaults.colors(checkedColor = C.accentA))
                    StorageGlyph(s.kind, 22)
                    Spacer(Modifier.width(10.dp))
                    Text(s.displayName, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(s.kind.title, fontSize = 12.sp, color = C.faint)
                }
            }
            PrimaryButton(stringResource(R.string.send_to_action), Icons.Rounded.CloudUpload, Modifier.fillMaxWidth(), enabled = picked.isNotEmpty()) {
                storages.filter { it.id in picked }.forEach { Cloud.enqueue(item.path, item.name, it, deleteLocal = false, taskId = null) }
                onDismiss()
            }
        }
    }
}

// MARK: - destination de téléchargement

/** Téléphone ou stockage en mode « télécharger directement ». Rien n'est affiché sans stockage de ce type. */
@Composable
fun DestinationChips(dest: String?, onChange: (String?) -> Unit) {
    val storages by Cloud.storages.collectAsState()
    val targets = storages   // tout stockage peut servir de destination directe
    if (targets.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.dest_title), fontSize = 13.sp, color = C.muted)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip(stringResource(R.string.dest_phone), dest == null) { onChange(null) }
            targets.forEach { s -> Chip("☁ " + s.displayName, dest == s.id) { onChange(s.id) } }
        }
    }
}

// MARK: - édition d'un stockage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageEditor(initial: Storage, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var s by remember { mutableStateOf(initial) }
    val isNew = Cloud.storage(initial.id) == null
    var secret by remember { mutableStateOf(if (isNew) "" else Secrets.get(initial.id)) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val valid = when (s.kind) {
        Kind.S3 -> s.endpoint.isNotBlank() && s.bucket.isNotBlank() && s.accessKey.isNotBlank() && secret.isNotEmpty()
        Kind.WEBDAV -> s.url.isNotBlank()
        Kind.KDRIVE -> s.driveId.isNotBlank() && s.driveId.trim().all(Char::isDigit) && secret.isNotBlank()
        else -> s.host.isNotBlank() && s.user.isNotBlank()
    }
    val okText = stringResource(R.string.cloud_test_ok)
    val chunkNone = stringResource(R.string.cloud_chunk_none)
    val chunkOk = stringResource(R.string.cloud_chunk_ok)
    var browsing by remember { mutableStateOf(false) }
    if (browsing) FolderBrowser(s, s.folder, secret, { s = s.copy(folder = it); browsing = false }) { browsing = false }
    val browse: @Composable () -> Unit = {
        Icon(Icons.Rounded.FolderOpen, stringResource(R.string.browse), tint = C.accentA,
            modifier = Modifier.clip(CircleShape).clickable { if (valid) browsing = true }.padding(8.dp))
    }

    ModalBottomSheet(onDismiss, containerColor = C.sheet, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StorageGlyph(s.kind, 30)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(kindTitle(s.kind)), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
            Field(stringResource(R.string.f_name), s.name, stringResource(R.string.f_name_hint)) { s = s.copy(name = it) }
            when (s.kind) {
                Kind.S3 -> {
                    Field(stringResource(R.string.f_endpoint), s.endpoint, "https://s3.eu-west-3.amazonaws.com", KeyboardType.Uri) { s = s.copy(endpoint = it) }
                    Text(stringResource(R.string.f_endpoint_hint), fontSize = 11.sp, color = C.faint)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f)) { Field(stringResource(R.string.f_region), s.region, "us-east-1") { s = s.copy(region = it) } }
                        Box(Modifier.weight(1f)) { Field(stringResource(R.string.f_bucket), s.bucket, "mon-bucket") { s = s.copy(bucket = it) } }
                    }
                    Field(stringResource(R.string.f_prefix), s.folder, stringResource(R.string.f_prefix_hint), trailing = browse) { s = s.copy(folder = it) }
                    Field(stringResource(R.string.f_access_key), s.accessKey, "AKIA…") { s = s.copy(accessKey = it) }
                    Field(stringResource(R.string.f_secret_key), secret, "", secret = true) { secret = it }
                    Toggle(stringResource(R.string.f_path_style), stringResource(R.string.f_path_style_hint), s.pathStyle) { s = s.copy(pathStyle = it) }
                }
                Kind.WEBDAV -> {
                    Field("URL", s.url, "https://cloud.exemple.fr/remote.php/dav/files/moi", KeyboardType.Uri) { s = s.copy(url = it) }
                    Field(stringResource(R.string.f_user), s.user, "") { s = s.copy(user = it) }
                    Field(stringResource(R.string.f_password), secret, "", secret = true) { secret = it }
                    Field(stringResource(R.string.f_folder), s.folder, stringResource(R.string.f_folder_hint), trailing = browse) { s = s.copy(folder = it) }
                }
                Kind.KDRIVE -> {
                    Field(stringResource(R.string.f_drive_id), s.driveId, "1234567", KeyboardType.Number) { s = s.copy(driveId = it.filter(Char::isDigit)) }
                    Text(stringResource(R.string.f_drive_id_hint), fontSize = 11.sp, color = C.faint)
                    Field(stringResource(R.string.f_api_token), secret, "", secret = true) { secret = it.trim() }
                    Text(stringResource(R.string.f_api_token_hint), fontSize = 11.sp, color = C.faint)
                    Field(stringResource(R.string.f_folder), s.folder, stringResource(R.string.f_folder_hint), trailing = browse) { s = s.copy(folder = it) }
                }
                else -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(2.2f)) { Field(stringResource(R.string.f_host), s.host, "nas.local", KeyboardType.Uri) { s = s.copy(host = it.trim()) } }
                        Box(Modifier.weight(1f)) {
                            Field(stringResource(R.string.f_port), if (s.port > 0) "${s.port}" else "", "${s.kind.defaultPort}", KeyboardType.Number) {
                                s = s.copy(port = it.filter(Char::isDigit).take(5).toIntOrNull() ?: 0)
                            }
                        }
                    }
                    Field(stringResource(R.string.f_user), s.user, "") { s = s.copy(user = it) }
                    Field(stringResource(if (s.kind.isSsh) R.string.f_password_or_key else R.string.f_password), secret, "", secret = true,
                        multiline = s.kind.isSsh && secret.startsWith("-----")) { secret = it }
                    if (s.kind.isSsh) Text(stringResource(R.string.f_key_hint), fontSize = 11.sp, color = C.faint)
                    Field(stringResource(R.string.f_folder), s.folder, stringResource(R.string.f_folder_remote_hint), trailing = browse) { s = s.copy(folder = it) }
                    if (s.kind == Kind.FTP) Toggle(stringResource(R.string.f_ftps), stringResource(R.string.f_ftps_hint), s.tls) { s = s.copy(tls = it) }
                    if (s.kind.isSsh) {
                        val fp = s.hostKey?.let { runCatching { SshBackend.fingerprint(it) }.getOrNull() }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.f_host_key), fontSize = 14.sp)
                                Text(fp ?: stringResource(R.string.f_host_key_none), fontSize = 11.sp, color = C.muted)
                            }
                            if (fp != null) TextButton({ s = s.copy(hostKey = null) }) { Text(stringResource(R.string.f_host_key_forget), color = C.warning) }
                        }
                    }
                }
            }
            Text(stringResource(R.string.f_secret_note), fontSize = 11.sp, color = C.faint)

            HorizontalDivider(color = C.stroke)
            Text(stringResource(R.string.f_mode), fontSize = 14.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Mode.entries.forEach { m -> Chip(modeLabel(m), s.mode == m) { s = s.copy(mode = m) } }
            }
            Text(stringResource(when (s.mode) {
                Mode.MANUAL -> R.string.mode_manual_hint
                Mode.AUTO -> R.string.mode_auto_hint
                Mode.DIRECT -> R.string.mode_direct_hint
            }), fontSize = 12.sp, color = C.muted)
            if (s.mode == Mode.AUTO) {
                Text(stringResource(R.string.f_categories), fontSize = 12.sp, color = C.muted)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Category.entries.forEach { c ->
                        val on = c.name in s.autoCategories
                        Chip(stringResource(c.titleRes), on) {
                            s = s.copy(autoCategories = if (on) s.autoCategories - c.name else s.autoCategories + c.name)
                        }
                    }
                }
                Toggle(stringResource(R.string.f_delete_local), stringResource(R.string.f_delete_local_hint), s.deleteLocal) { s = s.copy(deleteLocal = it) }
            }

            result?.let { (ok, text) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.Warning, null, tint = if (ok) C.success else C.danger, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(text, fontSize = 13.sp, color = if (ok) C.success else C.danger)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(if (testing) stringResource(R.string.cloud_testing) else stringResource(R.string.cloud_test),
                    Icons.Rounded.NetworkCheck, Modifier.weight(1f)) {
                    if (!valid || testing) return@SecondaryButton
                    testing = true; result = null
                    scope.launch {
                        val r = Cloud.test(s, secret)
                        // 1re connexion SSH : l'empreinte vue pendant le test sera mémorisée à l'enregistrement
                        if (r.hostKey != null && r.error == null) s = s.copy(hostKey = r.hostKey)
                        if (r.error == null && s.kind == Kind.WEBDAV) s = s.copy(chunkMethod = r.chunkMethod)
                        result = if (r.error == null) true to okText + "\n" + (r.chunkLabel?.let { chunkOk.format(it) } ?: chunkNone)
                                 else false to r.error
                        testing = false
                    }
                }
                PrimaryButton(stringResource(R.string.action_save), Icons.Rounded.Check, Modifier.weight(1f), enabled = valid) {
                    Cloud.save(s, secret); onDismiss()
                }
            }
            if (!isNew) {
                if (!confirmDelete) TextButton({ confirmDelete = true }) { Text(stringResource(R.string.cloud_remove_storage), color = C.danger) }
                else Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.cloud_remove_storage_confirm), fontSize = 13.sp, modifier = Modifier.weight(1f))
                    TextButton({ confirmDelete = false }) { Text(stringResource(R.string.notif_cancel), color = C.muted) }
                    TextButton({ Cloud.remove(initial); onDismiss() }) { Text(stringResource(R.string.cloud_remove_storage), color = C.danger) }
                }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, placeholder: String, type: KeyboardType = KeyboardType.Text,
                  secret: Boolean = false, multiline: Boolean = false, trailing: (@Composable () -> Unit)? = null,
                  onChange: (String) -> Unit) {
    var shown by remember { mutableStateOf(false) }
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), label = { Text(label) },
        placeholder = { if (placeholder.isNotEmpty()) Text(placeholder, color = C.faint, maxLines = 1) },
        singleLine = !multiline, maxLines = if (multiline) 6 else 1, shape = RoundedCornerShape(12.dp),
        visualTransformation = if (secret && !shown && !multiline) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else type, autoCorrectEnabled = false),
        trailingIcon = if (secret && !multiline) { {
            Icon(if (shown) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, tint = C.muted,
                modifier = Modifier.clip(CircleShape).clickable { shown = !shown }.padding(8.dp))
        } } else trailing,
    )
}

// MARK: - navigateur de dossiers distants

/** Parcourt les dossiers d'un stockage (même non enregistré : [secret]) ; [onPick] reçoit le chemin choisi. */
@Composable
fun FolderBrowser(s: Storage, start: String, secret: String? = null, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var path by remember { mutableStateOf(cleanFolder(start)) }
    var dirs by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(path) {
        dirs = null; error = null
        dirs = try { if (secret != null) Cloud.dirs(s, path, secret) else Cloud.dirs(s, path) }
               catch (e: kotlinx.coroutines.CancellationException) { throw e }
               catch (e: Exception) { error = Cloud.human(e); emptyList() }
    }
    val root = stringResource(R.string.browse_root)
    AlertDialog(onDismiss, containerColor = C.surface, shape = RoundedCornerShape(22.dp),
        title = { Text(stringResource(R.string.browse_title), fontSize = 18.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StorageGlyph(s.kind, 22)
                    Spacer(Modifier.width(8.dp))
                    Text("${s.displayName} / ${path.ifEmpty { root }}", fontSize = 13.sp, color = C.muted, maxLines = 2,
                        overflow = TextOverflow.MiddleEllipsis)
                }
                Spacer(Modifier.height(6.dp))
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (path.isNotEmpty() && path != "/") BrowseRow(Icons.Rounded.ArrowUpward, stringResource(R.string.browse_up)) { path = parentFolder(path) }
                    val d = dirs
                    when {
                        d == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(26.dp), color = C.accentA, strokeWidth = 2.5.dp)
                        }
                        error != null -> Text(error!!, color = C.danger, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                        d.isEmpty() -> Text(stringResource(R.string.browse_empty), color = C.faint, fontSize = 13.sp,
                            modifier = Modifier.padding(vertical = 12.dp))
                        else -> d.forEach { n -> BrowseRow(Icons.Rounded.Folder, n) { path = childFolder(path, n) } }
                    }
                }
            }
        },
        confirmButton = { TextButton({ onPick(path) }) { Text(stringResource(R.string.browse_pick), color = C.accentA, fontWeight = FontWeight.SemiBold) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(android.R.string.cancel), color = C.muted) } },
    )
}

@Composable
private fun BrowseRow(icon: ImageVector, text: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = C.accentA, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Icon(Icons.Rounded.ChevronRight, null, tint = C.faint, modifier = Modifier.size(18.dp))
    }
}
