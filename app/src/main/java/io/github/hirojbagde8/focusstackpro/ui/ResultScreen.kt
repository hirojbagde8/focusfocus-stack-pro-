package io.github.hirojbagde8.focusstackpro.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hirojbagde8.focusstackpro.AppViewModel
import io.github.hirojbagde8.focusstackpro.ResultUi
import io.github.hirojbagde8.focusstackpro.ResultView
import io.github.hirojbagde8.focusstackpro.stack.Alignment as FrameAlignment
import io.github.hirojbagde8.focusstackpro.stack.StackMethod
import io.github.hirojbagde8.focusstackpro.stack.StackProgress
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ResultScreen(model: AppViewModel) {
    val state by model.result.collectAsStateWithLifecycle()
    val ui = state ?: return
    val context = LocalContext.current
    val view = LocalView.current
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    val stacking = ui.progress != null
    DisposableEffect(stacking) {
        view.keepScreenOn = stacking
        onDispose { view.keepScreenOn = false }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(Icons.Back, "Back to camera") { model.showCamera() }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(ui.stack.title, style = Type.Value, maxLines = 1)
                Text(ui.stack.notes, style = Type.Small, maxLines = 1)
            }
            val done = ui.final != null && !stacking
            IconButton(Icons.Share, "Share", enabled = done && !ui.saving) {
                model.saveJpeg { uri ->
                    val send = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, null))
                }
            }
            Box {
                IconButton(Icons.More, "More") { menu = true }
                DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = Ink.Raised) {
                    MenuItem("Save as PNG (lossless)", done) { menu = false; model.savePng() }
                    MenuItem("Save all ${ui.stack.frames.size} frames", done) { menu = false; model.saveFrames() }
                    MenuItem("Delete stack", true, Ink.Danger) { menu = false; confirmDelete = true }
                }
            }
        }

        val shown: Bitmap? = when (ui.view) {
            ResultView.Edited -> ui.edited ?: ui.stacked
            ResultView.Stacked -> ui.stacked
            ResultView.Frame -> ui.frame
            ResultView.Single -> ui.single
            ResultView.Depth -> ui.depth
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black).clipToBounds(), contentAlignment = Alignment.Center) {
            val picture = remember(shown) { shown?.toDisplay() }
            // One zoom state for all three views, so switching compares the same spot.
            ZoomableImage(picture, ui.stack.id, ui.view.name)
            if (ui.view == ResultView.Frame && !stacking) {
                Text(
                    "Frame ${ui.frameIndex + 1}" + if (ui.frameIndex == ui.options.anchor) ", the anchor" else "",
                    Modifier.align(Alignment.TopCenter).padding(12.dp).clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 14.dp, vertical = 8.dp),
                    style = Type.Value,
                )
            }
            ui.progress?.let { Working(it) { model.cancelStacking() } }
            ui.error?.let {
                Text(it, Modifier.padding(32.dp), style = Type.Body, textAlign = TextAlign.Center)
            }
            if (picture == null && !stacking && ui.error == null) {
                Text("Preparing", style = Type.Small)
            }
        }
        Panel(model, ui, stacking)
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this stack?") },
            text = { Text("This removes its ${ui.stack.frames.size} frames and the result from the app. Pictures you saved to the gallery stay.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; model.delete(ui.stack) }) { Text("Delete", color = Ink.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Keep") } },
            containerColor = Ink.Panel,
        )
    }
}

@Composable
private fun MenuItem(text: String, enabled: Boolean, colour: Color = Ink.Text, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(text, style = Type.Body, color = if (enabled) colour else Ink.Muted) }, onClick = onClick, enabled = enabled,
)

@Composable
private fun Working(progress: StackProgress, onCancel: () -> Unit) = Column(
    Modifier.padding(28.dp).clip(RoundedCornerShape(18.dp)).background(Ink.Panel).padding(20.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(progress.stage, style = Type.Value)
        if (progress.done > 0) Text("${progress.done} of ${progress.total}", style = Type.Value, color = Ink.Muted)
    }
    LinearProgressIndicator(
        progress = { progress.fraction }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
        color = Ink.Accent, trackColor = Ink.Raised, drawStopIndicator = {},
    )
    PillButton("Cancel", Modifier.align(Alignment.End), onClick = onCancel)
}

@Composable
private fun Panel(model: AppViewModel, ui: ResultUi, stacking: Boolean) = Column(
    Modifier.fillMaxWidth().background(Ink.Panel),
) {
    if (stacking) return@Column
    val inMemory = model.canAdjust
    var tab by rememberSaveable(ui.stack.id) { mutableIntStateOf(if (ui.stacked == null && !ui.stack.result.exists()) 1 else 0) }
    var anchoring by rememberSaveable(ui.stack.id) { mutableStateOf(tab == 1) }
    Column(Modifier.padding(horizontal = 16.dp).padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val views = buildList {
            if (ui.edited != null) add(ResultView.Edited to "Edited")
            if (ui.stacked != null) add(ResultView.Stacked to "Stacked")
            if (inMemory) { add(ResultView.Single to "Best single"); add(ResultView.Depth to "Depth") }
        }
        if (views.size > 1) Segments(views.map { it.second }, views.indexOfFirst { it.first == ui.view }) { model.setView(views[it].first) }
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            listOf("Method", "Frames and anchor").forEachIndexed { i, name ->
                Text(
                    name, Modifier.clickable(role = Role.Tab) { tab = i }.padding(vertical = 8.dp),
                    style = Type.Value, color = if (tab == i) Ink.Accent else Ink.Muted,
                )
            }
        }
    }
    Column(
        Modifier.height(196.dp).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val options = ui.options
        if (tab == 0) {
            Segments(StackMethod.entries.map { it.title }, options.method.ordinal) {
                model.setOptions(options.copy(method = StackMethod.entries[it]))
            }
            Text(options.method.summary, style = Type.Small)
            Text("Alignment", style = Type.Body)
            Segments(FrameAlignment.entries.map { it.title }, options.alignment.ordinal) {
                model.setOptions(options.copy(alignment = FrameAlignment.entries[it]))
            }
            Setting("Radius", options.radius.toFloat(), 1f..16f, "${options.radius}", steps = 14) {
                model.setOptions(options.copy(radius = it.roundToInt()))
            }
            Setting("Smoothing", options.smoothing.toFloat(), 0f..10f, "${options.smoothing}", steps = 9) {
                model.setOptions(options.copy(smoothing = it.roundToInt()))
            }
            Text("Starting look", style = Type.Body)
            Segments(listOf("Balanced", "Plain"), if (ui.polish) 0 else 1) { model.setPolish(it == 0) }
            Text("Balanced evens out light and noise for you. Plain shows the merged frames untouched.", style = Type.Small)
        } else {
            Segments(listOf("Anchor", "Leave out"), if (anchoring) 0 else 1) { anchoring = it == 0 }
            Text(
                if (anchoring) "The anchor sets the framing, and the other frames line up with it. Tap the one where your subject is clearest."
                else "Tap a frame to leave it out, then stack again.",
                style = Type.Small,
            )
            Filmstrip(model, ui, anchoring)
            if (ui.leftOut.isNotEmpty()) {
                Text(
                    if (ui.leftOut.size == 1) "1 frame did not match the others and was left out."
                    else "${ui.leftOut.size} frames did not match the others and were left out.",
                    style = Type.Small, color = Ink.Accent,
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val enough = ui.stack.frames.size - ui.excluded.size >= 2
        val fresh = ui.stacked == null || ui.needsRestack
        PillButton(if (ui.stacked == null) "Stack" else "Restack", Modifier.weight(1f), filled = fresh, enabled = enough, icon = Icons.Layers) { model.restack() }
        if (ui.stacked != null) {
            PillButton("Edit", Modifier.weight(1f), filled = !fresh, enabled = !ui.saving, icon = Icons.Brush) { model.edit() }
            PillButton(if (ui.saving) "Saving" else "Save", Modifier.weight(1f), enabled = !ui.saving, icon = Icons.Save) { model.saveJpeg() }
        }
    }
}

@Composable
internal fun Setting(
    name: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String = "${(value * 100).roundToInt()}", steps: Int = 0,
    onChange: (Float) -> Unit,
) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(name, Modifier.weight(0.27f), style = Type.Body, maxLines = 1)
    Slider(
        value, onChange, Modifier.weight(0.6f).height(34.dp).semantics { contentDescription = name },
        valueRange = range, steps = steps,
        colors = SliderDefaults.colors(
            thumbColor = Ink.Accent, activeTrackColor = Ink.Accent, inactiveTrackColor = Ink.Raised,
            activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent,
        ),
    )
    Text(shown, Modifier.weight(0.13f), style = Type.Value, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
}

@Composable
private fun Filmstrip(model: AppViewModel, ui: ResultUi, anchoring: Boolean) = LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    itemsIndexed(ui.stack.frames, key = { _, f -> f.name }) { i, file ->
        val left = i in ui.excluded
        val anchor = i == ui.options.anchor
        val thumb by produceState<ImageBitmap?>(null, file) {
            value = withContext(Dispatchers.IO) { loadThumbnail(file, 160)?.asImageBitmap() }
        }
        Box(
            Modifier
                .size(66.dp).clip(RoundedCornerShape(8.dp)).background(Ink.Raised)
                .border(2.dp, if (left) Ink.Danger else if (anchor) Ink.Accent else Color.Transparent, RoundedCornerShape(8.dp))
                .clickable(role = Role.Checkbox) {
                    model.showFrame(i)
                    if (anchoring) model.setAnchor(i) else model.toggleFrame(i)
                }
                .semantics { contentDescription = "Frame ${i + 1}, ${if (left) "left out" else if (anchor) "anchor" else "used"}" },
        ) {
            thumb?.let { Image(it, null, Modifier.fillMaxSize().alpha(if (left) 0.3f else 1f), contentScale = ContentScale.Crop) }
            Text(
                "${i + 1}", Modifier.align(Alignment.BottomEnd).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 4.dp),
                style = Type.Small, color = Ink.Text,
            )
            if (anchor) Icon(Icons.Anchor, null, Modifier.align(Alignment.TopStart).padding(3.dp).size(18.dp), tint = Ink.Accent)
        }
    }
}

/** Very large results are scaled for the screen only; saving always uses the full picture. */
private fun Bitmap.toDisplay(): ImageBitmap {
    val scale = min(1f, min(6000f / max(width, height), kotlin.math.sqrt(22_000_000f / (width.toFloat() * height))))
    val small = if (scale < 1f) Bitmap.createScaledBitmap(this, (width * scale).toInt(), (height * scale).toInt(), true) else this
    small.setHasMipMap(true)
    return small.asImageBitmap()
}

/** Pinch and double-tap to zoom. Keeps its place while the picture changes underneath. */
@Composable
private fun ZoomableImage(image: ImageBitmap?, id: String, description: String) {
    var scale by remember(id) { mutableFloatStateOf(1f) }
    var offset by remember(id) { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()

    fun limit(o: Offset, s: Float, size: IntSize): Offset {
        val mx = size.width * (s - 1) / 2
        val my = size.height * (s - 1) / 2
        return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
    }

    Canvas(
        Modifier
            .fillMaxSize()
            .semantics { contentDescription = "$description picture. Pinch to zoom." }
            .pointerInput(id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val zoom = event.calculateZoom()
                        val pan = event.calculatePan()
                        val touch = event.calculateCentroid(useCurrent = false)
                        if (touch != Offset.Unspecified && (zoom != 1f || pan != Offset.Zero)) {
                            val next = (scale * zoom).coerceIn(1f, 16f)
                            val from = touch - Offset(size.width / 2f, size.height / 2f)
                            offset = limit((offset - from) * (next / scale) + from + pan, next, size)
                            scale = next
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(id, image) {
                detectTapGestures(onDoubleTap = { at ->
                    val from = at - Offset(size.width / 2f, size.height / 2f)
                    val fit = if (image == null) 1f else min(size.width.toFloat() / image.width, size.height.toFloat() / image.height)
                    // Double tap goes to actual pixels, or at least three times.
                    val target = if (scale > 1.05f) 1f else max(3f, 1f / fit).coerceAtMost(16f)
                    val startScale = scale
                    val startOffset = offset
                    val endOffset = if (target == 1f) Offset.Zero else limit((offset - from) * (target / scale) + from, target, size)
                    scope.launch {
                        Animatable(0f).animateTo(1f) {
                            scale = startScale + (target - startScale) * value
                            offset = startOffset + (endOffset - startOffset) * value
                        }
                    }
                })
            },
    ) {
        if (image == null) return@Canvas
        val fit = min(size.width / image.width, size.height / image.height) * scale
        val drawn = Size(image.width * fit, image.height * fit)
        val corner = Offset((size.width - drawn.width) / 2, (size.height - drawn.height) / 2) + offset
        drawImage(
            image,
            dstOffset = IntOffset(corner.x.roundToInt(), corner.y.roundToInt()),
            dstSize = IntSize(drawn.width.roundToInt(), drawn.height.roundToInt()),
            filterQuality = if (fit > 2.5f) FilterQuality.None else FilterQuality.Medium,
        )
    }
}
