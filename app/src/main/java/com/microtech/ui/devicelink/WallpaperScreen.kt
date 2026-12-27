package com.microtech.ui.devicelink

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.withScale
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.microtech.R
import com.microtech.link.file.WallpaperInfo
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.FileActions
import com.microtech.session.FileSessionState
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WallpaperScreen(
    files: FileActions?,
    session: DeviceLinkSessionState,
    onPicker: (String?) -> Unit,
    reconnect: () -> Unit,
) {
    val state by files?.state?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(FileSessionState()) }
    var pickingFor by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedFor by rememberSaveable { mutableStateOf<String?>(null) }
    var photo by rememberSaveable { mutableStateOf<Uri?>(null) }
    var pickerError by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        onPicker(null)
        if (uri != null) {
            selectedFor = pickingFor
            photo = uri
        }
        pickingFor = null
    }
    if (!session.canControlDevice || !state.connected || files == null || session.streamInfo?.supportsWallpaper != true) {
        Page("wallpaper-offline", scene = Scene.TROUBLE, hero = true) {
            if (session.canControlDevice) Hint(stringResource(R.string.wallpaper_unsupported))
            else {
                Hint(stringResource(R.string.files_reconnect), centered = true)
                Primary(stringResource(R.string.files_reconnect_button), "wallpaper-connect", !session.busy, reconnect)
            }
        }
        return
    }
    val info = state.wallpaper
    LaunchedEffect(files, session.pairing.authorizationId) {
        files.state.first { !it.busy }
        files.readWallpaper()
    }
    if (info == null) {
        val transfer = state.transfer
        Page("wallpaper-loading", hero = true) {
            if (transfer != null) {
                TransferPanel(transfer, files, enabled = !state.loading)
            } else if (state.loading || state.error == null) {
                CircularProgressIndicator()
                Hint(stringResource(R.string.wallpaper_reading))
            }
            if (state.error != null || state.transfer != null) {
                state.error?.let { Hint(it, centered = true) }
                Primary(stringResource(R.string.wallpaper_refresh), "wallpaper-refresh", !state.busy, files::readWallpaper)
            }
        }
        return
    }
    val binding = info.bindingId.toString()
    key(binding) {
        WallpaperEditor(info, state, files, photo?.takeIf { selectedFor == binding }, pickerError,
            choose = {
                if (pickingFor == null) {
                    pickingFor = binding
                    onPicker(binding)
                    pickerError = false
                    try {
                        picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                    } catch (_: ActivityNotFoundException) {
                        pickingFor = null
                        onPicker(null)
                        pickerError = true
                    }
                }
            },
            clear = { photo = null },
        )
    }
}

private val cropSaver = listSaver<WallpaperCrop, Float>(
    save = { listOf(it.zoom, it.x, it.y) },
    restore = { WallpaperCrop(it[0], it[1], it[2]) },
)

@Composable
internal fun WallpaperEditor(
    info: WallpaperInfo,
    state: FileSessionState,
    files: FileActions,
    source: Uri?,
    pickerError: Boolean,
    choose: () -> Unit,
    clear: () -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val displayUri = source ?: state.wallpaperPreview?.toUri()
    var bitmap by remember(displayUri, info.width, info.height) { mutableStateOf<Bitmap?>(null) }
    var crop by rememberSaveable(source, info.width, info.height, stateSaver = cropSaver) {
        mutableStateOf(WallpaperCrop())
    }
    var error by remember(source) { mutableIntStateOf(0) }
    var encoding by remember { mutableStateOf(false) }
    var restoring by rememberSaveable { mutableStateOf(false) }
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var submittedFrom by rememberSaveable(source) { mutableStateOf<String?>(null) }
    val applied = submittedFrom != null && submittedFrom != info.filename && info.active && info.filename.isNotEmpty()
    LaunchedEffect(displayUri, info.width, info.height) {
        if (displayUri == null) return@LaunchedEffect
        bitmap = try {
            withContext(Dispatchers.IO) { decodeWallpaper(resolver, displayUri, info) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        if (bitmap == null && source != null) {
            // A restored editor can outlive the system picker's URI grant.
            if (applied && state.wallpaperPreview != null) clear()
            else error = R.string.wallpaper_decode
        }
    }
    LaunchedEffect(state.busy, state.notice, state.error) {
        if (restoring && !state.busy) {
            if (state.error == null && info.filename.isEmpty()) clear()
            restoring = false
        }
    }
    val image = bitmap
    val frame = remember(image, info.width, info.height) {
        image?.let { WallpaperFrame(it.width, it.height, info) }
    }
    val loading = source != null && image == null && error == 0
    val enabled = !encoding && !state.busy && state.transfer == null
    val ratio = info.width.toFloat() / info.height
    val controls: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val message = when {
                pickerError -> stringResource(R.string.files_picker_unavailable)
                error != 0 -> stringResource(error)
                state.error != null -> state.error
                !info.sdReady -> stringResource(R.string.wallpaper_no_card)
                state.transfer?.wallpaper == false -> stringResource(R.string.wallpaper_other_task)
                !applied && (submittedFrom != null || source == null) -> state.notice
                else -> null
            }
            if (message != null) {
                val failure = pickerError || error != 0 || state.error != null || !info.sdReady
                Text(message, Modifier.testTag("wallpaper-message").semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (failure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
            if (state.transfer != null) {
                TransferPanel(state.transfer, files, enabled = !state.loading)
            } else if (encoding || loading || state.loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(stringResource(if (state.loading) R.string.wallpaper_reading else R.string.wallpaper_processing))
            } else {
                if (source != null && info.sdReady && image != null && frame != null) {
                    Hint(stringResource(R.string.wallpaper_adjust_hint), centered = true)
                    Primary(stringResource(if (applied) R.string.wallpaper_applied else R.string.wallpaper_set),
                        "wallpaper-set", enabled && !applied) {
                        encoding = true
                        error = 0
                        submittedFrom = info.filename
                        val selectedCrop = crop
                        scope.launch {
                            try {
                                val jpeg = withContext(Dispatchers.Default) { frame.encode(image, selectedCrop) }
                                files.setWallpaper(info, jpeg)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                error = R.string.wallpaper_encode
                            } catch (_: OutOfMemoryError) {
                                error = R.string.wallpaper_encode
                            } finally {
                                encoding = false
                            }
                        }
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Link(stringResource(R.string.wallpaper_change), "wallpaper-choose", enabled, choose)
                        Link(stringResource(R.string.wallpaper_recenter), "wallpaper-recenter",
                            enabled && crop != WallpaperCrop()) {
                            crop = WallpaperCrop()
                            submittedFrom = null
                        }
                    }
                } else if (info.sdReady) {
                    Hint(stringResource(if (info.active) R.string.wallpaper_auto_crop else R.string.wallpaper_set_hint),
                        centered = true)
                    Primary(stringResource(R.string.wallpaper_choose), "wallpaper-choose", enabled, choose)
                }
                if (!info.sdReady || state.error != null) {
                    Link(stringResource(R.string.wallpaper_refresh), "wallpaper-refresh", enabled, files::readWallpaper)
                }
                if (info.filename.isNotEmpty() || !info.active) {
                    Link(stringResource(if (info.filename.isEmpty()) R.string.wallpaper_use_default
                        else R.string.wallpaper_restore), "wallpaper-restore", enabled) { confirmReset = true }
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().testTag("wallpaper-screen"), contentAlignment = Alignment.TopCenter) {
        val wide = maxWidth >= 680.dp
        val availableHeight = if (wide) maxHeight - 36.dp else maxHeight * 0.56f
        val previewWidth = minOf(320.dp, (availableHeight * ratio).coerceAtLeast(168.dp),
            if (wide) maxWidth * 0.4f else maxWidth - 64.dp)
        val preview: @Composable () -> Unit = {
            WallpaperPreview(info, image, frame, crop, enabled && source != null, previewWidth) { focus, pan, zoom ->
                if (frame != null) {
                    val next = frame.transform(crop, focus.x, focus.y, pan.x, pan.y, zoom)
                    if (crop != next) {
                        crop = next
                        submittedFrom = null
                    }
                }
            }
        }
        val header: @Composable () -> Unit = {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.wallpaper_clock), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() })
                Hint(stringResource(R.string.wallpaper_native, info.width, info.height))
            }
        }
        val scroll = rememberScrollState()
        if (wide) {
            Row(Modifier.widthIn(max = 960.dp).fillMaxSize().padding(horizontal = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.CenterVertically) {
                preview()
                Column(Modifier.weight(1f).verticalScroll(scroll).padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    header()
                    controls()
                }
            }
        } else {
            Column(Modifier.widthIn(max = 500.dp).fillMaxWidth().verticalScroll(scroll)
                .padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                header()
                preview()
                controls()
            }
        }
    }
    if (confirmReset) {
        ConfirmDialog(stringResource(R.string.wallpaper_restore), stringResource(R.string.wallpaper_restore_hint),
            stringResource(R.string.wallpaper_restore), { confirmReset = false }, destructive = false) {
            restoring = true
            files.resetWallpaper(info.bindingId)
        }
    }
}

@Composable
private fun WallpaperPreview(
    info: WallpaperInfo,
    image: Bitmap?,
    frame: WallpaperFrame?,
    crop: WallpaperCrop,
    enabled: Boolean,
    width: Dp,
    onTransform: (Offset, Offset, Float) -> Unit,
) {
    val description = stringResource(R.string.wallpaper_preview)
    val now = remember { LocalDateTime.now() }
    val time = remember(now) { now.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)) }
    val date = remember(now) { now.format(DateTimeFormatter.ofPattern("M月d日  E", Locale.SIMPLIFIED_CHINESE)) }
    val update by rememberUpdatedState(onTransform)
    val gestures = if (enabled && frame != null) {
        Modifier.pointerInput(frame) {
            detectTransformGestures { focus, pan, zoom, _ ->
                val sx = frame.width.toFloat() / size.width
                val sy = frame.height.toFloat() / size.height
                update(Offset(focus.x * sx, focus.y * sy), Offset(pan.x * sx, pan.y * sy), zoom)
            }
        }
    } else Modifier
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.width(width).background(Color(0xff202724), RoundedCornerShape(32.dp)).padding(5.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(info.width.toFloat() / info.height)
                .clip(RoundedCornerShape(27.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .testTag("wallpaper-preview").semantics { contentDescription = description }.then(gestures),
                contentAlignment = Alignment.Center) {
                val custom = image != null && frame != null
                if (!custom && info.filename.isNotEmpty()) {
                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Rounded.Photo, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.wallpaper_saved), style = MaterialTheme.typography.titleSmall)
                        Text(info.filename, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                } else {
                    if (!custom) {
                        Image(painterResource(R.drawable.wallpaper_lighthouse), null,
                            Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                    }
                    val layer = if (custom) Modifier.testTag("wallpaper-photo") else Modifier
                    Canvas(layer.matchParentSize()) {
                        drawIntoCanvas { target ->
                            target.nativeCanvas.withScale(size.width / info.width, size.height / info.height) {
                                if (image != null && frame != null) frame.draw(this, image, crop)
                                drawClock(this, info, time, date, custom)
                            }
                        }
                    }
                }
            }
        }
        if (image == null && info.filename.isEmpty()) {
            Hint(stringResource(R.string.wallpaper_default), centered = true)
        }
    }
}

private fun drawClock(canvas: Canvas, info: WallpaperInfo, time: String, date: String, shade: Boolean) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val width = info.width.toFloat()
    if (shade) {
        paint.color = 0x9906091A.toInt()
        canvas.drawRect(0f, 0f, width, info.height * 0.33f, paint)
    }
    paint.color = 0xFFFFF7DF.toInt()
    paint.textSize = 62f
    canvas.drawText(time, 22f, 16f - paint.ascent(), paint)
    paint.color = 0xFFFFE8CF.toInt()
    paint.textSize = 24f
    canvas.drawText(date, 25f, 94f - paint.ascent(), paint)
    paint.textSize = 20f
    paint.textAlign = Paint.Align.RIGHT
    canvas.drawText("82%", width - 55f, 27f - paint.ascent(), paint)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 2f
    canvas.drawRoundRect(width - 47f, 34f, width - 28f, 43f, 1f, 1f, paint)
    paint.style = Paint.Style.FILL
    canvas.drawRect(width - 45f, 36f, width - 33f, 41f, paint)
    canvas.drawRect(width - 27f, 36f, width - 25f, 41f, paint)
    paint.color = AndroidColor.WHITE
    canvas.drawCircle(width / 2 - 6f, info.height - 9f, 3f, paint)
    paint.color = 0xFF57738A.toInt()
    canvas.drawCircle(width / 2 + 6f, info.height - 9f, 3f, paint)
}
