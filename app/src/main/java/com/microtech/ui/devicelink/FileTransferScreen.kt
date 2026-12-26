package com.microtech.ui.devicelink

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.microtech.R
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileDirection
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.FileActions
import com.microtech.session.FileSessionState
import com.microtech.session.TransferPhase
import com.microtech.session.TransferStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun FileTransferScreen(
    files: FileActions?,
    session: DeviceLinkSessionState,
    chooseUpload: () -> Unit,
    reconnect: () -> Unit,
) {
    val state by files?.state?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(FileSessionState()) }
    if (!session.canControlDevice || !state.connected || files == null) {
        Page("files-offline") {
            if (session.canControlDevice) Hint(stringResource(R.string.files_unsupported))
            else {
                Hint(stringResource(R.string.files_reconnect))
                Primary(stringResource(R.string.files_reconnect_button), "files-connect", !session.busy, reconnect)
            }
        }
        return
    }
    LaunchedEffect(files, session.pairing.authorizationId) {
        if (files.state.value.directory == null) files.list("")
    }
    FileBrowser(state, files, chooseUpload)
}

@Composable
internal fun FileBrowser(state: FileSessionState, files: FileActions, chooseUpload: () -> Unit) {
    val directory = state.directory
    val path = directory?.path.orEmpty()
    val list = rememberLazyListState()
    val canGoUp = path.isNotEmpty() && !state.busy
    val up = { files.list(path.substringBeforeLast('/', "")) }
    BackHandler(canGoUp, up)
    var priorPath by rememberSaveable { mutableStateOf(path) }
    LaunchedEffect(path, state.transfer?.direction) {
        if (path != priorPath || state.transfer != null) list.requestScrollToItem(0)
        priorPath = path
    }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("files-screen"), contentAlignment = Alignment.TopCenter) {
        val margin = if (maxWidth < 360.dp) 16.dp else 24.dp
        LazyColumn(
            state = list,
            modifier = Modifier.widthIn(max = 560.dp).fillMaxSize().testTag("file-list"),
            contentPadding = PaddingValues(horizontal = margin, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (state.transfer != null) item {
                TransferPanel(state.transfer, files)
            }
            item {
                Panel {
                    Row(Modifier.padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.SdCard, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 6.dp)) {
                            Text(stringResource(R.string.files_sd), style = MaterialTheme.typography.titleMedium)
                            if (directory != null) Capacity(directory)
                        }
                        IconButton({ files.list(path) }, Modifier.testTag("file-refresh"), enabled = !state.busy) {
                            Icon(Icons.Rounded.Refresh, stringResource(R.string.files_refresh))
                        }
                    }
                }
            }
            if (directory != null && state.transfer == null) item {
                Primary(stringResource(R.string.files_upload), "file-upload", !state.busy, chooseUpload)
            }
            state.notice?.let { message ->
                item { Hint(message, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) }
            }
            state.error?.let { message ->
                item {
                    Surface(Modifier.fillMaxWidth().testTag("file-error"), shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer) {
                        Text(message, Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite })
                    }
                }
            }
            if (directory != null) {
                item {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (path.isNotEmpty()) {
                            IconButton(up, Modifier.testTag("file-up"), enabled = canGoUp) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.files_parent))
                            }
                        }
                        val title = if (path.isEmpty()) stringResource(R.string.files_root) else "/$path"
                        Text(title, Modifier.weight(1f).testTag("file-path"), style = MaterialTheme.typography.titleMedium)
                    }
                }
                itemsIndexed(directory.entries, key = { _, entry -> entry.name }) { index, entry ->
                    val enabled = !state.busy && (entry.directory || state.transfer == null)
                    val top = if (index == 0) 24.dp else 8.dp
                    val bottom = if (index == directory.entries.lastIndex) 24.dp else 8.dp
                    Surface(onClick = {
                        if (entry.directory) files.list(directory.child(entry.name)) else files.download(entry)
                    }, enabled = enabled, shape = RoundedCornerShape(top, top, bottom, bottom),
                        modifier = Modifier.fillMaxWidth().testTag(if (entry.directory) "file-folder" else "file-entry")) {
                        FileRow(entry, enabled)
                    }
                }
                if (directory.cursor.hasMore && !state.loading) item {
                    Link(stringResource(R.string.files_more), "file-more", !state.busy) {
                        files.list(path, append = true)
                    }
                }
                if (!state.loading && directory.entries.isEmpty() && !directory.cursor.hasMore) item {
                    Hint(stringResource(R.string.files_empty), Modifier.padding(vertical = 24.dp))
                }
            }
            if (state.loading) item {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                Hint(stringResource(R.string.files_reading))
            }
        }
    }
}

@Composable
private fun FileRow(entry: DeviceFile, enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    val icon = if (entry.directory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile
    Row(Modifier.heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, tint = if (entry.directory) colors.primary else colors.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(entry.name, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            Hint(entryDetail(entry))
        }
        if (enabled) {
            if (entry.directory) Icon(Icons.Rounded.ChevronRight, null, tint = colors.onSurfaceVariant)
            else Icon(Icons.Rounded.Download, stringResource(R.string.files_download_name, entry.name), tint = colors.primary)
        }
    }
}

@Composable
private fun Capacity(directory: DeviceDirectory) {
    if (directory.total == 0L) {
        Hint(stringResource(R.string.files_capacity_unknown))
        return
    }
    Hint(stringResource(R.string.files_capacity, fileSize(directory.free), fileSize(directory.total)))
    LinearProgressIndicator(progress = { 1f - directory.free.toFloat() / directory.total },
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferPanel(status: TransferStatus, files: FileActions) {
    var confirm by rememberSaveable(status.name, status.direction) { mutableStateOf(false) }
    val phase = status.phase
    val label = when (phase) {
        TransferPhase.PREPARING -> R.string.files_preparing
        TransferPhase.RUNNING -> if (status.direction == FileDirection.UPLOAD) R.string.files_uploading
            else R.string.files_downloading
        TransferPhase.VERIFYING -> R.string.files_verifying
        TransferPhase.PAUSING -> R.string.files_pausing
        TransferPhase.PAUSED -> R.string.files_paused
        TransferPhase.CANCELLING -> R.string.files_cancelling
        TransferPhase.CANCEL_PENDING -> R.string.files_cancel_pending
    }
    Panel {
        Column(Modifier.fillMaxWidth().padding(16.dp).testTag("file-task"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            if (status.name.isNotEmpty()) Text(status.name, style = MaterialTheme.typography.bodyLarge)
            if (phase == TransferPhase.PREPARING) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                val ratio = if (status.size > 0) status.position.toDouble() / status.size else 1.0
                LinearProgressIndicator(progress = { ratio.toFloat() }, modifier = Modifier.fillMaxWidth())
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Hint(stringResource(R.string.files_progress, (ratio * 100).toInt(), fileSize(status.position), fileSize(status.size)))
                    if (status.bytesPerSecond > 0 && phase == TransferPhase.RUNNING) {
                        Hint(stringResource(R.string.files_speed, fileSize(status.bytesPerSecond)))
                    }
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                when (phase) {
                    TransferPhase.RUNNING -> Link(stringResource(R.string.files_pause), "file-pause", onClick = files::pause)
                    TransferPhase.PAUSED -> FilledTonalButton(files::resume, Modifier.testTag("file-resume").heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.files_continue))
                    }
                    else -> Unit
                }
                if (phase == TransferPhase.CANCEL_PENDING) {
                    Link(stringResource(R.string.files_retry_cancel), "file-cancel", onClick = files::cancel)
                } else if (phase != TransferPhase.CANCELLING && phase != TransferPhase.PAUSING) {
                    TextButton({ confirm = true }, Modifier.testTag("file-cancel").heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.files_cancel), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    if (confirm) ConfirmDialog(stringResource(R.string.files_cancel), stringResource(R.string.files_cancel_message),
        stringResource(R.string.files_cancel), { confirm = false }, onConfirm = files::cancel)
}

private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

@Composable
private fun entryDetail(file: DeviceFile): String {
    val extension = file.name.substringAfterLast('.', "").takeIf { it.length in 1..8 && it.all(Char::isLetterOrDigit) }
    val type = when {
        file.directory -> stringResource(R.string.files_folder)
        extension != null -> stringResource(R.string.files_type, extension.uppercase(Locale.ROOT))
        else -> stringResource(R.string.files_generic)
    }
    val time = if (file.modifiedSeconds == 0L) null
        else timestamp.format(Instant.ofEpochSecond(file.modifiedSeconds).atZone(ZoneId.systemDefault()))
    val primary = if (file.directory) type else "$type · ${fileSize(file.size)}"
    return if (time == null) primary else "$primary\n$time"
}

internal fun fileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var value = bytes.toDouble()
    for (unit in listOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")) {
        value /= 1024.0
        if (value < 1024) return String.format(Locale.ROOT, "%.1f %s", value, unit)
    }
    return "$bytes B"
}
