package io.github.hirojbagde8.focusstackpro.ui

import android.Manifest
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hirojbagde8.focusstackpro.AppViewModel
import io.github.hirojbagde8.focusstackpro.BracketUi
import io.github.hirojbagde8.focusstackpro.camera.Lens
import io.github.hirojbagde8.focusstackpro.camera.Optics
import io.github.hirojbagde8.focusstackpro.camera.ProSettings
import io.github.hirojbagde8.focusstackpro.camera.Readout
import io.github.hirojbagde8.focusstackpro.camera.ViewfinderFrame
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update

private enum class Control(val title: String) {
    Frames("Frames"), Focus("Focus"), Iso("ISO"), Shutter("Shutter"), White("WB"), Ev("EV")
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
            PillButton("Import pictures instead", icon = Icons.Import) { import() }
        }
    }
}

@Composable
private fun LiveCamera(model: AppViewModel, import: () -> Unit) {
    val ui by model.bracket.collectAsStateWithLifecycle()
    val pro by model.camera.settings.collectAsStateWithLifecycle()
    val readout by model.camera.readout.collectAsStateWithLifecycle()
    val library by model.library.collectAsStateWithLifecycle()
    var control by rememberSaveable { mutableStateOf(Control.Frames) }
    var loupe by remember { mutableStateOf(false) }
    val working = ui.capture != null || ui.scan != null
    val view = LocalView.current

    LifecycleResumeEffect(Unit) {
        view.keepScreenOn = true
        model.onResumed(true)
        onPauseOrDispose {
            view.keepScreenOn = false
            model.onResumed(false)
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopBar(model, ui, pro, loupe, enabled = !working, onLoupe = { loupe = !loupe })
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val lens = ui.lens
            val ratio = lens?.let { it.photoSize.height.toFloat() / it.photoSize.width } ?: 0.75f
            Viewfinder(model, ui, loupe, Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = false).clipToBounds())
            CaptureOverlay(ui)
        }
        val lens = ui.lens
        if (lens != null) {
            if (lens.manualFocus) {
                FocusRail(model, ui, lens, pro, readout, !working)
            } else {
                Text(
                    "This camera has a fixed lens. Switch camera, or import a bracket taken elsewhere.",
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    style = Type.Small, textAlign = TextAlign.Center,
                )
            }
            ControlDial(model, control, ui, lens, pro, readout, !working)
            ControlChips(control, ui, lens, pro, readout) { control = it }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Labelled("Import") { IconButton(Icons.Import, "Import pictures", enabled = !working) { import() } }
            ShutterButton(ui) { model.shutter() }
            Labelled("Library") {
                val latest = library.firstOrNull()
                val thumb = rememberThumbnail(latest, 160)
                if (thumb == null) {
                    IconButton(Icons.Layers, "Open library", enabled = !working) { model.showLibrary() }
                } else {
                    androidx.compose.foundation.Image(
                        thumb, contentDescription = "Open library",
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier
                            .size(48.dp).clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !working, role = Role.Button) { model.showLibrary() },
                    )
                }
            }
        }
    }
}

@Composable
private fun Labelled(text: String, content: @Composable () -> Unit) =
    Column(Modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        content()
        Text(text, style = Type.Small)
    }

@Composable
private fun TopBar(
    model: AppViewModel, ui: BracketUi, pro: ProSettings, loupe: Boolean, enabled: Boolean, onLoupe: () -> Unit,
) {
    val peaking by model.camera.peaking.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (ui.lens?.torch == true) {
            IconButton(Icons.Torch, "Light", active = pro.torch, enabled = enabled) {
                model.camera.settings.update { it.copy(torch = !it.torch) }
            }
        }
        IconWithValue(Icons.Timer, "Self-timer", if (ui.timerSeconds > 0) "${ui.timerSeconds}s" else null, enabled) {
            model.cycleTimer()
            val next = model.bracket.value.timerSeconds
            model.message.value = if (next == 0) "Timer off" else "Starts $next s after you press the shutter"
        }
        IconWithValue(Icons.Settle, "Pause before each frame", if (ui.settleMs > 150) "${ui.settleMs / 1000f}s" else null, enabled) {
            model.cycleSettle()
            model.message.value = "Waits ${model.bracket.value.settleMs / 1000f} s for vibration to fade before each frame"
        }
        IconButton(Icons.Peaking, "Focus peaking", active = peaking.enabled) {
            model.camera.peaking.update { it.copy(enabled = !it.enabled) }
        }
        IconButton(Icons.Loupe, "Magnify", active = loupe, onClick = onLoupe)
        IconButton(Icons.Grid, "Grid", active = ui.grid) { model.toggleGrid() }
        if (ui.lenses.size > 1) IconButton(Icons.Lens, "Switch camera", enabled = enabled) {
            model.nextLens()
            model.message.value = model.bracket.value.lens?.label
        }
    }
}

@Composable
private fun IconWithValue(
    icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, value: String?, enabled: Boolean, onClick: () -> Unit,
) = Box {
    IconButton(icon, label, active = value != null, enabled = enabled, onClick = onClick)
    if (value != null) Text(value, Modifier.align(Alignment.BottomCenter), style = Type.Small, color = Ink.Accent)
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
    val zoom by animateFloatAsState(if (loupe) 3f else 1f, label = "loupe")
    val magnified by rememberUpdatedState(loupe)

    LaunchedEffect(taps) {
        if (taps > 0) {
            delay(1600)
            target = null
        }
    }
    Box(modifier.background(Color.Black)) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = zoom
                    scaleY = zoom
                    transformOrigin = TransformOrigin(centre.x, centre.y)
                },
        ) {
            AndroidView(
                factory = { context ->
                    TextureView(context).apply {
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
                        val shown = Offset(at.x / size.width, at.y / size.height)
                        // Undo the magnifier so the tap lands on the same spot of the scene.
                        val scene = if (magnified) centre + (shown - centre) / 3f else shown
                        if (!magnified) centre = scene
                        target = at
                        taps++
                        model.focusAt(scene.x, scene.y)
                    }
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

@Composable
private fun BoxScope.CaptureOverlay(ui: BracketUi) {
    val capture = ui.capture
    val note = when {
        ui.importing != null -> ui.importing
        ui.scan != null -> "Finding the nearest and farthest detail"
        capture != null && capture.countdown == 0 -> "Hold still · ${capture.taken} of ${capture.total}"
        else -> null
    }
    if (capture != null && capture.countdown > 0) Text("${capture.countdown}", Modifier.align(Alignment.Center), style = Type.Huge)
    if (note != null) {
        Text(
            note,
            Modifier.align(Alignment.BottomCenter).padding(14.dp).clip(RoundedCornerShape(12.dp))
                .background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 14.dp, vertical = 8.dp),
            style = Type.Value,
        )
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
                        "to ${Optics.distance(lens, ui.range.far)}, ${ui.frameCount} frames"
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
            drawRoundRect(
                Brush.horizontalGradient(Ink.Ramp, startX = a, endX = max(b, a + 1f)),
                Offset(a, mid - tall / 2), Size(max(b - a, 3.dp.toPx()), tall), CornerRadius(3.dp.toPx()),
                alpha = if (ui.capture != null) 0.4f else 1f,
            )
            val positions = ui.range.positions(ui.frameCount)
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
            for (edge in listOf(a, b)) {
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
            RangeButton("Set near", Optics.distance(lens, ui.range.near), Ink.Near, enabled) { model.setNear(here) }
            Row(
                Modifier.clip(RoundedCornerShape(12.dp)).clickable(enabled = enabled, role = Role.Button) { model.scanRange() }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Scan, null, Modifier.size(18.dp), tint = Ink.Accent)
                Text(ui.scan?.let { "${(it * 100).roundToInt()}%" } ?: "Find range", style = Type.Value, color = Ink.Accent)
            }
            RangeButton("Set far", Optics.distance(lens, ui.range.far), Color(0xFFD98BCB), enabled) { model.setFar(here) }
        }
    }
}

@Composable
private fun RangeButton(title: String, value: String, colour: Color, enabled: Boolean, onClick: () -> Unit) = Column(
    Modifier.widthIn(min = 84.dp).clip(RoundedCornerShape(12.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 8.dp, vertical = 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(title, style = Type.Small, color = colour)
    Text(value, style = Type.Value)
}

// ---------------------------------------------------------------------- pro controls

private const val FOCUS_STEPS = 300

@Composable
private fun ControlDial(
    model: AppViewModel, control: Control, ui: BracketUi, lens: Lens, pro: ProSettings, readout: Readout, enabled: Boolean,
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
        Control.Frames -> { auto = ui.frames == null; onAuto = { model.setFrames(null) } }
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
                else "This phone does not let apps set ${control.title.lowercase(Locale.US)} on this camera",
                dial.padding(horizontal = 20.dp), style = Type.Small, textAlign = TextAlign.Center,
            )
        } else if (!enabled) {
            Spacer(dial)
        } else when (control) {
            Control.Frames -> Dial(
                "Number of frames", Optics.MAX_FRAMES - Optics.MIN_FRAMES + 1,
                (ui.frameCount - Optics.MIN_FRAMES).coerceIn(0, Optics.MAX_FRAMES - Optics.MIN_FRAMES),
                { "${it + Optics.MIN_FRAMES}" }, 8, dial,
            ) { model.setFrames(it + Optics.MIN_FRAMES) }

            Control.Focus -> Dial(
                "Focus distance", FOCUS_STEPS + 1,
                ((1 - (pro.focus ?: readout.focus ?: 0f) / lens.closest) * FOCUS_STEPS).roundToInt().coerceIn(0, FOCUS_STEPS),
                { Optics.distance(lens, lens.closest * (1 - it / FOCUS_STEPS.toFloat())) }, 12, dial, tick = 7f,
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
    selected: Control, ui: BracketUi, lens: Lens, pro: ProSettings, readout: Readout, onSelect: (Control) -> Unit,
) = Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
    for (control in Control.entries) {
        val value = when (control) {
            Control.Frames -> "${ui.frameCount}"
            Control.Focus -> if (lens.manualFocus) Optics.distance(lens, pro.focus ?: readout.focus ?: 0f) else "Fixed"
            Control.Iso -> (pro.iso ?: readout.iso)?.toString() ?: "Auto"
            Control.Shutter -> (pro.shutterNs ?: readout.shutterNs)?.let(Optics::shutter) ?: "Auto"
            Control.White -> pro.kelvin?.let { "${it}K" } ?: "Auto"
            Control.Ev -> ev(pro.ev, lens)
        }
        val manual = when (control) {
            Control.Frames -> ui.frames != null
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
            .size(80.dp)
            .clip(CircleShape)
            .border(4.dp, if (capture == null) Ink.Text else Ink.Line, CircleShape)
            .clickable(enabled = ui.scan == null && ui.importing == null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (capture == null) "Take ${ui.frameCount} frames" else "Stop" },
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
        if (capture == null) Text("${ui.frameCount}", style = Type.Title, color = Ink.OnAccent)
    }
}
