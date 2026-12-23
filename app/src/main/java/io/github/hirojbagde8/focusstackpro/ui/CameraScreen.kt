package io.github.hirojbagde8.focusstackpro.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.provider.MediaStore
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hirojbagde8.focusstackpro.AppViewModel
import io.github.hirojbagde8.focusstackpro.BracketUi
import io.github.hirojbagde8.focusstackpro.PhoneCameraUi
import io.github.hirojbagde8.focusstackpro.camera.Lens
import io.github.hirojbagde8.focusstackpro.camera.Optics
import io.github.hirojbagde8.focusstackpro.camera.ProSettings
import io.github.hirojbagde8.focusstackpro.camera.Readout
import io.github.hirojbagde8.focusstackpro.camera.Shooting
import io.github.hirojbagde8.focusstackpro.camera.ViewfinderFrame
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

private enum class Control(val title: String) {
    Focus("Focus"), Iso("ISO"), Shutter("Shutter"), White("WB"), Ev("EV")
}

@Composable
fun CameraScreen(model: AppViewModel) {
    var allowed by remember { mutableStateOf(model.hasCameraPermission()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { model.import(it) }
    val import = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }

    if (allowed) {
        LiveCamera(model, import)
    } else {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        ) {
            Text("Focus Stack Pro needs the camera", style = Type.Title)
            Text(
                "It takes a series of photos at different focus distances and merges the sharp parts. " +
                    "If Android no longer asks, turn the camera on in Settings › Apps › Focus Stack Pro › Permissions.",
                style = Type.Body, color = Ink.Muted,
            )
            PillButton("Allow camera", filled = true) { ask.launch(Manifest.permission.CAMERA) }
            PillButton("Stack existing pictures instead", icon = Icons.Import) { import() }
        }
    }
}

@Composable
private fun LiveCamera(model: AppViewModel, import: () -> Unit) {
    val ui by model.bracket.collectAsStateWithLifecycle()
    val pro by model.camera.settings.collectAsStateWithLifecycle()
    val readout by model.camera.readout.collectAsStateWithLifecycle()
    var control by rememberSaveable { mutableStateOf<Control?>(null) }
    var loupe by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var choosingFrames by remember { mutableStateOf(false) }
    val working = ui.capture != null || ui.scan != null || ui.importing != null
    val view = LocalView.current

    LifecycleResumeEffect(Unit) {
        view.keepScreenOn = true
        model.onResumed(true)
        model.collectPhonePhotos()
        onPauseOrDispose {
            view.keepScreenOn = false
            model.onResumed(false)
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopBar(model, ui, pro, loupe, enabled = !working, onLoupe = { loupe = !loupe }, onMore = { options = true })
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val ratio = ui.lens?.photoSize(ui.pixels)?.let { it.height.toFloat() / it.width } ?: 0.75f
            Viewfinder(model, ui, loupe, Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = false).clipToBounds())
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Note(model, ui, pro, readout)
                if (!working) LensStrip(model, ui, pro)
            }
            val countdown = ui.capture?.countdown ?: 0
            if (countdown > 0) Text("$countdown", style = Type.Huge)
        }
        Segments(
            listOf("Handheld", "Tripod", "Phone camera"), ui.shooting.ordinal,
            Modifier.padding(horizontal = 14.dp).padding(top = 8.dp), enabled = !working,
        ) { if (it == 2) model.showPhoneCamera(true) else model.setShooting(Shooting.entries[it]) }
        val lens = ui.lens
        if (lens != null) {
            if (lens.manualFocus) {
                FocusRail(model, ui, lens, pro, readout, !working)
            } else {
                Text(
                    "This lens cannot change focus. Pick another one, or use Phone camera.",
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    style = Type.Small, textAlign = TextAlign.Center,
                )
            }
            control?.let { ControlDial(model, it, lens, pro, readout, !working) }
            ControlChips(control, lens, pro, readout) { control = if (control == it) null else it }
        }
        ShutterRow(model, ui, working, import) { choosingFrames = true }
    }
    if (options) OptionsPanel(model, ui, pro) { options = false }
    if (choosingFrames) FramesPanel(model, ui, pro) { choosingFrames = false }
    ui.phoneCamera?.let { PhoneCameraPanel(model, it, import) }
}

/** Frame count and shutter side by side: the two things that matter most for every stack. */
@Composable
private fun ShutterRow(model: AppViewModel, ui: BracketUi, working: Boolean, import: () -> Unit, onFrames: () -> Unit) {
    val library by model.library.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        Labelled("Import") { IconButton(Icons.Import, "Import pictures", enabled = !working) { import() } }
        StepButton(Icons.Minus, "One frame fewer", !working) { model.setFrames(model.bracket.value.frames - 1) }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            ShutterButton(ui) { model.shutter() }
            Text(
                "${ui.frames} frames",
                Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = !working, role = Role.Button, onClickLabel = "Choose how many frames") { onFrames() }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                style = Type.Value, color = if (working) Ink.Muted else Ink.Accent,
            )
        }
        StepButton(Icons.Plus, "One frame more", !working) { model.setFrames(model.bracket.value.frames + 1) }
        Labelled("Library") {
            val thumb = rememberThumbnail(library.firstOrNull(), 160)
            if (thumb == null) {
                IconButton(Icons.Layers, "Open library", enabled = !working) { model.showLibrary() }
            } else {
                Image(
                    thumb, contentDescription = "Open library", contentScale = ContentScale.Crop,
                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !working, role = Role.Button) { model.showLibrary() },
                )
            }
        }
    }
}

@Composable
private fun StepButton(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) =
    IconButton(icon, label, Modifier.clip(CircleShape).background(Ink.Raised), enabled = enabled, onClick = onClick)

@Composable
private fun Labelled(text: String, content: @Composable () -> Unit) =
    Column(Modifier.width(60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        content()
        Text(text, style = Type.Small)
    }

@Composable
private fun TopBar(
    model: AppViewModel, ui: BracketUi, pro: ProSettings, loupe: Boolean, enabled: Boolean, onLoupe: () -> Unit, onMore: () -> Unit,
) {
    val peaking by model.camera.peaking.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(Icons.Torch, "Light", active = pro.torch, enabled = enabled && ui.lens?.torch == true) {
            model.camera.settings.update { it.copy(torch = !it.torch) }
        }
        Box {
            IconButton(Icons.Timer, "Self-timer", active = ui.timerSeconds > 0, enabled = enabled) {
                val next = AppViewModel.TIMERS[(AppViewModel.TIMERS.indexOf(ui.timerSeconds) + 1) % AppViewModel.TIMERS.size]
                model.setTimer(next)
                model.message.value = if (next == 0) "Timer off" else "Starts $next s after you press the shutter"
            }
            if (ui.timerSeconds > 0) Text("${ui.timerSeconds}s", Modifier.align(Alignment.BottomCenter), style = Type.Small, color = Ink.Accent)
        }
        IconButton(Icons.Peaking, "Focus peaking", active = peaking.enabled) {
            model.camera.peaking.update { it.copy(enabled = !it.enabled) }
        }
        IconButton(Icons.Loupe, "Magnify", active = loupe, onClick = onLoupe)
        IconButton(Icons.Grid, "Grid and level", active = ui.grid) { model.toggleGrid() }
        IconButton(Icons.More, "More settings", enabled = enabled, onClick = onMore)
    }
}

/** One line of help over the viewfinder: progress first, then whatever would spoil the picture. */
@Composable
private fun Note(model: AppViewModel, ui: BracketUi, pro: ProSettings, readout: Readout) {
    val capture = ui.capture
    val suggested = model.suggestedFrames(ui, pro.zoom)
    var action: (() -> Unit)? = null
    val text = when {
        ui.importing != null -> ui.importing
        ui.scan != null -> "Measuring your subject · ${(ui.scan * 100).roundToInt()}%"
        capture != null -> if (capture.countdown > 0) null else "Hold still · ${capture.taken} of ${capture.total}"
        ui.shooting == Shooting.Handheld && !pro.manualExposure && !pro.torch && readout.dim ->
            "Too dim for a clean picture. Add light, or use a tripod."
        suggested != null && ui.frames < suggested * 0.75f -> {
            action = { model.setFrames(suggested) }
            "Soft gaps are likely. Tap for $suggested frames."
        }
        else -> null
    } ?: return
    val tap = action
    Text(
        text,
        Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.7f))
            .then(if (tap != null) Modifier.clickable(role = Role.Button) { tap() } else Modifier)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        style = Type.Value, color = if (tap != null) Ink.Accent else Ink.Text, textAlign = TextAlign.Center,
    )
}

@Composable
private fun LensStrip(model: AppViewModel, ui: BracketUi, pro: ProSettings) {
    if (ui.lenses.size < 2 && pro.zoom == ui.lens?.zoom) return
    Row(
        Modifier.clip(RoundedCornerShape(24.dp)).background(Color.Black.copy(alpha = 0.55f)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for (lens in ui.lenses) {
            val on = lens.key == ui.lens?.key
            val extra = pro.zoom / lens.zoom
            val base = lens.label.removeSuffix("×").toFloatOrNull()
            val label = if (on && base != null && abs(extra - 1) > 0.04f) Lens.ratio(base * extra) else lens.label
            Box(
                Modifier.widthIn(min = 44.dp).height(40.dp).clip(CircleShape).background(if (on) Ink.Raised else Color.Transparent)
                    .clickable(role = Role.RadioButton, onClickLabel = "Use the ${lens.equivalent} mm lens") {
                        if (on) model.camera.settings.update { it.copy(zoom = lens.zoom) } else model.setLens(lens)
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) { Text(label, style = Type.Value, color = if (on) Ink.Accent else Ink.Text, maxLines = 1) }
        }
    }
}

// ---------------------------------------------------------------------- panels

@Composable
private fun FramesPanel(model: AppViewModel, ui: BracketUi, pro: ProSettings, onDismiss: () -> Unit) = BottomPanel("How many frames?", onDismiss) {
    var typed by remember { mutableStateOf("${ui.frames}") }
    OutlinedTextField(
        typed, { typed = it.filter(Char::isDigit).take(3) }, Modifier.fillMaxWidth(), textStyle = Type.Title, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { typed.toIntOrNull()?.let(model::setFrames); onDismiss() }),
        supportingText = { Text("Any number from ${Optics.MIN_FRAMES} to ${Optics.MAX_FRAMES}", style = Type.Small) },
    )
    for (row in listOf(listOf(5, 10, 15, 20), listOf(30, 40, 60, 100))) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (n in row) PillButton("$n", Modifier.weight(1f), filled = n == ui.frames) { model.setFrames(n); onDismiss() }
        }
    }
    val suggested = model.suggestedFrames(ui, pro.zoom)
    if (suggested != null) {
        PillButton("$suggested frames cover this range", Modifier.fillMaxWidth(), icon = Icons.Scan) { model.setFrames(suggested); onDismiss() }
    }
    Text(
        "More frames give smoother focus and less noise. Up close, 15 to 30 suits most subjects.",
        style = Type.Small,
    )
    PillButton("Use ${typed.ifEmpty { "${ui.frames}" }} frames", Modifier.fillMaxWidth(), filled = true) {
        typed.toIntOrNull()?.let(model::setFrames)
        onDismiss()
    }
}

@Composable
private fun OptionsPanel(model: AppViewModel, ui: BracketUi, pro: ProSettings, onDismiss: () -> Unit) = BottomPanel("Camera settings", onDismiss) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    Text("Fine detail", style = Type.Body)
    Segments(listOf("Natural", "Phone's own"), if (pro.natural) 0 else 1) { model.setNatural(it == 0) }
    Text(
        if (pro.natural) "Filters noise lightly, so texture stays real. Stacking cleans up the rest."
        else "Uses the phone's full noise filter and sharpening. In dim light this can smear fine texture.",
        style = Type.Small,
    )
    val sizes = ui.lens?.photoSizes.orEmpty().groupBy { megapixels(it) }.values.map { it.last() }.takeLast(4)
    if (sizes.size > 1) {
        val current = ui.lens?.photoSize(ui.pixels)
        Text("Photo size", style = Type.Body)
        Segments(sizes.map { "${megapixels(it)} MP" }, sizes.indexOfFirst { current != null && megapixels(it) == megapixels(current) }) {
            model.setPixels(sizes[it].width.toLong() * sizes[it].height)
        }
        Text("The smaller size is usually cleanest. Large sizes need bright light and stack slowly.", style = Type.Small)
    }
    Text("After the last frame", style = Type.Body)
    Segments(listOf("Stack at once", "Choose anchor first"), if (ui.chooseAnchor) 1 else 0) { model.setChooseAnchor(it == 1) }
    Text("Stripes where the picture burns out to white", style = Type.Body)
    val peaking by model.camera.peaking.collectAsStateWithLifecycle()
    Segments(listOf("Off", "On"), if (peaking.zebra) 1 else 0) { model.setZebra(it == 1) }
    Text("Tripod: pause before each frame", style = Type.Body)
    Segments(AppViewModel.SETTLE.map { "${it / 1000f} s" }, AppViewModel.SETTLE.indexOf(ui.settleMs)) { model.setSettle(AppViewModel.SETTLE[it]) }
    PillButton("Copy camera report", Modifier.fillMaxWidth()) {
        clipboard.setPrimaryClip(ClipData.newPlainText("Camera report", model.cameraReport()))
        model.message.value = "Copied. Paste it in a message to get help with your phone."
    }
}

private fun megapixels(size: android.util.Size) = (size.width * size.height / 1_000_000f).roundToInt()

/** Shooting with the phone's own camera app, then stacking what it took. */
@Composable
private fun PhoneCameraPanel(model: AppViewModel, phone: PhoneCameraUi, import: () -> Unit) {
    val context = LocalContext.current
    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
    fun openCamera() {
        model.leaveForPhoneCamera()
        runCatching { context.startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) }
            .onFailure { model.message.value = "Open your camera app from the home screen, then come back here" }
    }
    // Without permission the photos can still be picked by hand, so the camera opens either way.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { openCamera() }
    val chosen = phone.photos.filter { it !in phone.excluded }

    BottomPanel(if (phone.photos.isEmpty()) "Shoot with your phone's camera" else "${phone.photos.size} new photos", { model.showPhoneCamera(false) }) {
        if (phone.photos.isEmpty()) {
            Text(
                if (phone.waiting) "No new photos yet. Take at least two, or pick them yourself."
                else "Your camera app has every lens and all of the phone's processing. Take the series there and it is stacked here.",
                style = Type.Body, color = Ink.Muted,
            )
            for ((i, step) in listOf(
                "Choose Macro or Pro, and set focus to manual (MF) if it offers that.",
                "Focus on the nearest part and take a photo.",
                "Move focus slightly farther and take the next. Repeat to the far edge, 8 to 20 photos.",
                "Come back here. Your new photos will be waiting.",
            ).withIndex()) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${i + 1}", style = Type.Value, color = Ink.Accent)
                    Text(step, style = Type.Body)
                }
            }
        } else {
            Text("Tap a photo to leave it out.", style = Type.Small)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(phone.photos, key = { it.toString() }) { uri ->
                    val out = uri in phone.excluded
                    val thumb by produceState<ImageBitmap?>(null, uri) {
                        value = withContext(Dispatchers.IO) {
                            runCatching { context.contentResolver.loadThumbnail(uri, android.util.Size(256, 256), null).asImageBitmap() }.getOrNull()
                        }
                    }
                    Box(
                        Modifier.size(84.dp).clip(RoundedCornerShape(10.dp)).background(Ink.Raised)
                            .border(2.dp, if (out) Ink.Danger else Color.Transparent, RoundedCornerShape(10.dp))
                            .clickable(role = Role.Checkbox) { model.togglePhonePhoto(uri) },
                    ) {
                        thumb?.let { Image(it, if (out) "Left out" else "Used", Modifier.fillMaxSize().alpha(if (out) 0.3f else 1f), contentScale = ContentScale.Crop) }
                    }
                }
            }
            PillButton("Stack ${chosen.size} photos", Modifier.fillMaxWidth(), filled = true, enabled = chosen.size >= 2, icon = Icons.Layers) {
                model.stackPhonePhotos()
            }
        }
        PillButton(
            if (phone.waiting) "Take more photos" else "Open phone camera", Modifier.fillMaxWidth(),
            filled = phone.photos.isEmpty(), icon = Icons.Phone,
        ) {
            if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) openCamera() else ask.launch(permission)
        }
        PillButton("Pick photos myself", Modifier.fillMaxWidth(), icon = Icons.Import) {
            model.showPhoneCamera(false)
            import()
        }
    }
}

// ---------------------------------------------------------------------- viewfinder

@Composable
private fun Viewfinder(model: AppViewModel, ui: BracketUi, loupe: Boolean, modifier: Modifier) {
    val frame by model.camera.frame.collectAsStateWithLifecycle()
    val ready by model.camera.ready.collectAsStateWithLifecycle()
    val error by model.camera.error.collectAsStateWithLifecycle()
    var target by remember { mutableStateOf<Offset?>(null) }
    var centre by remember { mutableStateOf(Offset(0.5f, 0.5f)) }
    var taps by remember { mutableIntStateOf(0) }
    var live by remember { mutableStateOf<TextureView?>(null) }

    LaunchedEffect(taps) {
        if (taps > 0) {
            delay(1600)
            target = null
        }
    }
    Box(modifier.background(Color.Black)) {
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { context ->
                    TextureView(context).apply {
                        live = this
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = model.onSurface(s)
                            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = Unit
                            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                                model.onSurface(null)
                                return true
                            }
                            override fun onSurfaceTextureUpdated(s: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            Canvas(Modifier.fillMaxSize()) {
                frame?.overlay?.let { overlay ->
                    drawImage(
                        overlay.asImageBitmap(),
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                        filterQuality = FilterQuality.Low,
                    )
                }
            }
        }
        Canvas(
            Modifier
                .fillMaxSize()
                .semantics { contentDescription = "Viewfinder. Tap to focus." }
                .pointerInput(Unit) {
                    detectTapGestures { at ->
                        centre = Offset(at.x / size.width, at.y / size.height)
                        target = at
                        taps++
                        model.focusAt(centre.x, centre.y)
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, change, _ -> if (change != 1f) model.zoomBy(change) }
                },
        ) {
            if (ui.grid) {
                for (k in 1..2) {
                    val x = size.width * k / 3
                    val y = size.height * k / 3
                    drawLine(Color.White.copy(alpha = 0.35f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                    drawLine(Color.White.copy(alpha = 0.35f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                }
            }
            target?.let {
                drawCircle(Ink.Accent, 30.dp.toPx(), it, style = Stroke(2.dp.toPx()))
                drawCircle(Ink.Accent, 2.5.dp.toPx(), it)
            }
        }
        Histogram(frame, Modifier.align(Alignment.TopStart).padding(10.dp))
        if (ui.grid) Level(Modifier.fillMaxSize())
        val view = live
        if (loupe && view != null && ready) {
            Loupe(view, centre, { centre = it }, Modifier.align(Alignment.TopEnd).padding(10.dp))
        }
        error?.let {
            Text(
                it, Modifier.align(Alignment.Center).padding(32.dp).clip(RoundedCornerShape(14.dp))
                    .background(Ink.Panel).padding(18.dp),
                style = Type.Body, textAlign = TextAlign.Center,
            )
        }
        if (!ready && error == null) {
            Text("Starting camera", Modifier.align(Alignment.Center), style = Type.Small)
        }
    }
}

/** A magnified inset of the area around [centre]. Drag inside it to look around without refocusing. */
@Composable
private fun Loupe(view: TextureView, centre: Offset, onMove: (Offset) -> Unit, modifier: Modifier) {
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    val at by rememberUpdatedState(centre)
    val move by rememberUpdatedState(onMove)
    LaunchedEffect(view) {
        val buffers = arrayOfNulls<android.graphics.Bitmap>(3)
        var i = 0
        while (true) {
            if (view.isAvailable && view.width > 0) {
                i = (i + 1) % buffers.size
                val b = buffers[i]?.takeIf { it.width == view.width && it.height == view.height }
                    ?: android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888).also { buffers[i] = it }
                view.getBitmap(b)
                image = b.asImageBitmap()
            }
            delay(70)
        }
    }
    Canvas(
        modifier.size(136.dp).clip(RoundedCornerShape(18.dp)).background(Color.Black).border(1.5.dp, Ink.Accent, RoundedCornerShape(18.dp))
            .semantics { contentDescription = "Magnifier. Drag to look around." }
            .pointerInput(Unit) {
                detectDragGestures { change, drag ->
                    change.consume()
                    val shown = image ?: return@detectDragGestures
                    move(Offset((at.x - drag.x / LOUPE / shown.width).coerceIn(0f, 1f), (at.y - drag.y / LOUPE / shown.height).coerceIn(0f, 1f)))
                }
            },
    ) {
        val shown = image ?: return@Canvas
        val part = (size.width / LOUPE).roundToInt()
        val x = (at.x * shown.width - part / 2f).roundToInt().coerceIn(0, max(0, shown.width - part))
        val y = (at.y * shown.height - part / 2f).roundToInt().coerceIn(0, max(0, shown.height - part))
        drawImage(shown, IntOffset(x, y), IntSize(part, part), IntOffset.Zero, IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
        val mid = Offset(size.width / 2, size.height / 2)
        val arm = 7.dp.toPx()
        drawLine(Ink.Accent, mid - Offset(arm, 0f), mid + Offset(arm, 0f), 1.dp.toPx())
        drawLine(Ink.Accent, mid - Offset(0f, arm), mid + Offset(0f, arm), 1.dp.toPx())
    }
}

private const val LOUPE = 4f

/** Shows whether the phone is straight: a horizon when it is upright, a bubble when it looks down. */
@Composable
private fun Level(modifier: Modifier) {
    val context = LocalContext.current
    var gravity by remember { mutableStateOf(Offset.Zero to 0f) }
    DisposableEffect(context) {
        val sensors = context.getSystemService(SensorManager::class.java)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { gravity = Offset(e.values[0], e.values[1]) to e.values[2] }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensor != null) sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        onDispose { sensors.unregisterListener(listener) }
    }
    Canvas(modifier) {
        val (flat, up) = gravity
        val mid = Offset(size.width / 2, size.height / 2)
        if (flat == Offset.Zero && up == 0f) return@Canvas
        if (abs(up) > 7.5f) {  // looking down at the subject, or up from below
            val bubble = mid + Offset(flat.x, -flat.y) * 14.dp.toPx()
            val level = flat.getDistance() < 0.2f
            drawCircle(Ink.Text.copy(alpha = 0.7f), 14.dp.toPx(), mid, style = Stroke(1.5.dp.toPx()))
            drawCircle(if (level) Ink.Peak else Ink.Accent, 6.dp.toPx(), bubble)
        } else {
            var lean = Math.toDegrees(kotlin.math.atan2(flat.x.toDouble(), flat.y.toDouble())).toFloat()
            lean -= (lean / 90).roundToInt() * 90
            val level = abs(lean) < 0.7f
            rotate(lean, mid) {
                val arm = 56.dp.toPx()
                val gap = 12.dp.toPx()
                val colour = if (level) Ink.Peak else Ink.Accent
                drawLine(colour, mid - Offset(arm, 0f), mid - Offset(gap, 0f), 2.dp.toPx())
                drawLine(colour, mid + Offset(gap, 0f), mid + Offset(arm, 0f), 2.dp.toPx())
            }
        }
    }
}

@Composable
private fun Histogram(frame: ViewfinderFrame?, modifier: Modifier) {
    val bins = frame?.histogram ?: return
    Canvas(
        modifier.size(84.dp, 40.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.45f)).padding(4.dp),
    ) {
        // The two end bins only show clipping; letting them set the scale would flatten the rest.
        val top = max(1, bins.copyOfRange(1, bins.size - 1).max()).toFloat()
        val step = size.width / bins.size
        bins.forEachIndexed { i, n ->
            val h = (n / top).coerceAtMost(1f) * size.height
            val edge = (i == 0 || i == bins.size - 1) && n > top
            drawRect(if (edge) Ink.Danger else Ink.Text.copy(alpha = 0.85f), Offset(i * step, size.height - h), Size(step, h))
        }
    }
}

// ---------------------------------------------------------------------- focus range

/**
 * The bracket at a glance: the lens travel from closest (left) to infinity (right), one tick per
 * frame between near and far, filling up as frames are taken.
 */
@Composable
private fun FocusRail(
    model: AppViewModel, ui: BracketUi, lens: Lens, pro: ProSettings, readout: Readout, enabled: Boolean,
) {
    val here = pro.focus ?: readout.focus ?: 0f
    val current by rememberUpdatedState(ui)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp)) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(36.dp)
                .semantics {
                    contentDescription = "Focus range from ${Optics.distance(lens, ui.range.near)} " +
                        "to ${Optics.distance(lens, ui.range.far)}, ${ui.frames} frames"
                }
                .pointerInput(lens, enabled) {
                    if (!enabled) return@pointerInput
                    var moving = 0
                    fun toDioptres(x: Float) = lens.closest * (1 - (x / size.width).coerceIn(0f, 1f))
                    detectHorizontalDragGestures(
                        onDragStart = { start ->
                            val at = toDioptres(start.x)
                            val r = current.range
                            moving = if (abs(at - r.near) <= abs(at - r.far)) 1 else 2
                        },
                    ) { change, _ ->
                        val at = toDioptres(change.position.x)
                        val r = current.range
                        val value = if (moving == 1) at.coerceAtLeast(r.far) else at.coerceAtMost(r.near)
                        if (moving == 1) model.setNear(value) else model.setFar(value)
                        model.camera.settings.update { it.copy(focus = value) }
                    }
                },
        ) {
            fun x(d: Float) = size.width * (1 - d / lens.closest)
            val mid = size.height / 2
            val a = x(ui.range.near)
            val b = x(ui.range.far)
            drawLine(Ink.Line, Offset(0f, mid), Offset(size.width, mid), 2.dp.toPx())
            val tall = 11.dp.toPx()
            // Faint while the range is still to be measured.
            val known = ui.chosenRange != null || ui.lastRange != null
            drawRoundRect(
                Brush.horizontalGradient(Ink.Ramp, startX = a, endX = max(b, a + 1f)),
                Offset(a, mid - tall / 2), Size(max(b - a, 3.dp.toPx()), tall), CornerRadius(3.dp.toPx()),
                alpha = if (ui.capture != null) 0.4f else if (known) 1f else 0.3f,
            )
            val positions = if (known) ui.range.positions(ui.frames) else emptyList()
            val taken = ui.capture?.taken ?: 0
            if (positions.size <= 80 || ui.capture != null) {
                positions.forEachIndexed { i, d ->
                    val done = i < taken
                    val reach = (if (done) 15.dp else 8.dp).toPx()
                    drawLine(
                        if (done) Ink.Text else Ink.Background.copy(alpha = 0.55f),
                        Offset(x(d), mid - reach / 2), Offset(x(d), mid + reach / 2), 1.5.dp.toPx(),
                    )
                }
            }
            if (known) for (edge in listOf(a, b)) {
                drawRoundRect(
                    Ink.Text, Offset(edge - 2.dp.toPx(), mid - 12.dp.toPx()), Size(4.dp.toPx(), 24.dp.toPx()),
                    CornerRadius(2.dp.toPx()),
                )
            }
            drawCircle(Ink.Background, 7.dp.toPx(), Offset(x(here), mid))
            drawCircle(Ink.Peak, 5.dp.toPx(), Offset(x(here), mid))
        }
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val auto = ui.chosenRange == null
            RangeButton("Set near", if (auto) "Auto" else Optics.position(lens, ui.range.near), nearText(lens, ui.range.near, auto), Ink.Near, enabled) { model.setNear(here) }
            Row(
                Modifier.clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = enabled, role = Role.Button) { if (auto) model.scanRange() else model.automaticRange() }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Scan, null, Modifier.size(18.dp), tint = Ink.Accent)
                Text(if (auto) "Measure now" else "Back to auto", style = Type.Value, color = Ink.Accent)
            }
            RangeButton("Set far", if (auto) "Auto" else Optics.position(lens, ui.range.far), nearText(lens, ui.range.far, auto), Color(0xFFD98BCB), enabled) { model.setFar(here) }
        }
    }
}

@Composable
private fun RangeButton(title: String, value: String, distance: String?, colour: Color, enabled: Boolean, onClick: () -> Unit) = Column(
    Modifier.widthIn(min = 84.dp).clip(RoundedCornerShape(12.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 8.dp, vertical = 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(title, style = Type.Small, color = colour)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(value, style = Type.Value)
        if (distance != null) Text(distance, style = Type.Small)
    }
}

private fun nearText(lens: Lens, dioptres: Float, auto: Boolean) = if (auto || !lens.calibrated) null else Optics.distance(lens, dioptres)

// ---------------------------------------------------------------------- pro controls

private const val FOCUS_STEPS = 200

@Composable
private fun ControlDial(
    model: AppViewModel, control: Control, lens: Lens, pro: ProSettings, readout: Readout, enabled: Boolean,
) {
    val isoStops = remember(lens) { Optics.isoStops(lens) }
    val shutterStops = remember(lens) { Optics.shutterStops(lens) }
    fun set(change: (ProSettings) -> ProSettings) = model.camera.settings.update(change)
    fun <T : Comparable<T>> nearest(list: List<T>, distance: (T) -> Double) = list.indices.minByOrNull { distance(list[it]) } ?: 0
    val isoNow = pro.iso ?: readout.iso ?: isoStops.firstOrNull() ?: 100
    val shutterNow = pro.shutterNs ?: readout.shutterNs ?: shutterStops.firstOrNull() ?: 10_000_000L

    val auto: Boolean
    val onAuto: () -> Unit
    when (control) {
        Control.Focus -> { auto = pro.focus == null; onAuto = { set { it.copy(focus = null) } } }
        Control.Iso, Control.Shutter -> { auto = !pro.manualExposure; onAuto = { set { it.copy(iso = null, shutterNs = null) } } }
        Control.White -> { auto = pro.kelvin == null; onAuto = { set { it.copy(kelvin = null) } } }
        Control.Ev -> { auto = pro.ev == 0; onAuto = { set { it.copy(ev = 0) } } }
    }
    val supported = when (control) {
        Control.Focus -> lens.manualFocus
        Control.Iso, Control.Shutter -> lens.manualExposure
        Control.Ev -> lens.evRange.upper > lens.evRange.lower && !pro.manualExposure
        else -> true
    }
    Row(Modifier.fillMaxWidth().height(56.dp).padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        val dial = Modifier.weight(1f)
        if (!supported) {
            Text(
                if (control == Control.Ev && pro.manualExposure) "EV works when ISO and shutter are on Auto"
                else "This phone does not let apps set ${control.title.lowercase(Locale.US)} on this lens",
                dial.padding(horizontal = 20.dp), style = Type.Small, textAlign = TextAlign.Center,
            )
        } else if (!enabled) {
            Spacer(dial)
        } else when (control) {
            Control.Focus -> Dial(
                "Focus distance", FOCUS_STEPS + 1,
                ((1 - (pro.focus ?: readout.focus ?: 0f) / lens.closest) * FOCUS_STEPS).roundToInt().coerceIn(0, FOCUS_STEPS),
                { Optics.position(lens, lens.closest * (1 - it / FOCUS_STEPS.toFloat())) }, 10, dial, tick = 8f,
            ) { step -> set { it.copy(focus = lens.closest * (1 - step / FOCUS_STEPS.toFloat())) } }

            Control.Iso -> Dial(
                "ISO", isoStops.size, nearest(isoStops) { abs(Math.log(it.toDouble() / isoNow)) },
                { "${isoStops[it]}" }, 3, dial, tick = 18f,
            ) { step -> set { it.copy(iso = isoStops[step], shutterNs = it.shutterNs ?: shutterNow) } }

            Control.Shutter -> Dial(
                "Shutter speed", shutterStops.size, nearest(shutterStops) { abs(Math.log(it.toDouble() / shutterNow)) },
                { Optics.shutter(shutterStops[it]) }, 3, dial, tick = 18f,
            ) { step -> set { it.copy(shutterNs = shutterStops[step], iso = it.iso ?: isoNow) } }

            Control.White -> Dial(
                "White balance", Optics.kelvinStops.size, nearest(Optics.kelvinStops) { abs((it - (pro.kelvin ?: 5500)).toDouble()) },
                { "${Optics.kelvinStops[it]}K" }, 7, dial,
            ) { step -> set { it.copy(kelvin = Optics.kelvinStops[step]) } }

            Control.Ev -> Dial(
                "Exposure compensation", lens.evRange.upper - lens.evRange.lower + 1, pro.ev - lens.evRange.lower,
                { ev(it + lens.evRange.lower, lens) }, 3, dial, tick = 18f,
            ) { step -> set { it.copy(ev = step + lens.evRange.lower) } }
        }
        Text(
            "Auto",
            Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(if (auto) Ink.Accent else Ink.Raised)
                .clickable(enabled = enabled, role = Role.Button) { onAuto() }
                .padding(horizontal = 14.dp, vertical = 13.dp),
            style = Type.Value, color = if (auto) Ink.OnAccent else Ink.Text,
        )
    }
}

private fun ev(steps: Int, lens: Lens): String {
    val value = steps * lens.evStep
    return if (abs(value) < 0.05f) "0" else String.format(Locale.US, "%+.1f", value)
}

@Composable
private fun ControlChips(
    selected: Control?, lens: Lens, pro: ProSettings, readout: Readout, onSelect: (Control) -> Unit,
) = Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
    for (control in Control.entries) {
        val value = when (control) {
            Control.Focus -> if (lens.manualFocus) Optics.position(lens, pro.focus ?: readout.focus ?: 0f) else "Fixed"
            Control.Iso -> (pro.iso ?: readout.iso)?.toString() ?: "Auto"
            Control.Shutter -> (pro.shutterNs ?: readout.shutterNs)?.let(Optics::shutter) ?: "Auto"
            Control.White -> pro.kelvin?.let { "${it}K" } ?: "Auto"
            Control.Ev -> ev(pro.ev, lens)
        }
        val manual = when (control) {
            Control.Focus -> pro.focus != null
            Control.Iso, Control.Shutter -> pro.manualExposure
            Control.White -> pro.kelvin != null
            Control.Ev -> pro.ev != 0
        }
        val on = control == selected
        Column(
            Modifier
                .weight(if (control == Control.Shutter || control == Control.Focus) 1.2f else 1f)
                .clip(RoundedCornerShape(12.dp))
                .background(if (on) Ink.Raised else Color.Transparent)
                .clickable(role = Role.Tab) { onSelect(control) }
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(control.title, style = Type.Small, color = if (on) Ink.Text else Ink.Muted, maxLines = 1)
            Text(value, style = Type.Value, color = if (manual) Ink.Accent else Ink.Text, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun ShutterButton(ui: BracketUi, onClick: () -> Unit) {
    val capture = ui.capture
    val progress by animateFloatAsState(
        if (capture == null || capture.total == 0) 0f else capture.taken.toFloat() / capture.total, label = "progress",
    )
    Box(
        Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(4.dp, if (capture == null) Ink.Text else Ink.Line, CircleShape)
            .clickable(enabled = ui.scan == null && ui.importing == null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (capture == null) "Take ${ui.frames} frames" else "Stop" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            if (capture == null) {
                drawCircle(Ink.Accent, size.minDimension / 2 - 9.dp.toPx())
            } else {
                val w = 4.dp.toPx()
                drawArc(
                    Ink.Accent, -90f, 360f * progress, false,
                    Offset(w / 2, w / 2), Size(size.width - w, size.height - w), style = Stroke(w),
                )
                val s = 26.dp.toPx()
                drawRoundRect(
                    Ink.Text, Offset((size.width - s) / 2, (size.height - s) / 2), Size(s, s), CornerRadius(5.dp.toPx()),
                )
            }
        }
        if (capture == null) Text("${ui.frames}", style = Type.Title, color = Ink.OnAccent)
    }
}
