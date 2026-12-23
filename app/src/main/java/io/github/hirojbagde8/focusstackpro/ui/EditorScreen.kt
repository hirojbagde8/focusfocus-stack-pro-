package io.github.hirojbagde8.focusstackpro.ui

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hirojbagde8.focusstackpro.AppViewModel
import io.github.hirojbagde8.focusstackpro.edit.Edit
import io.github.hirojbagde8.focusstackpro.edit.Editor
import io.github.hirojbagde8.focusstackpro.edit.EditorUi
import io.github.hirojbagde8.focusstackpro.edit.Frame
import io.github.hirojbagde8.focusstackpro.edit.Look
import io.github.hirojbagde8.focusstackpro.edit.Panel
import io.github.hirojbagde8.focusstackpro.edit.Ratio
import io.github.hirojbagde8.focusstackpro.edit.Tool
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What a finger does on the picture. */
private enum class Touch { Look, Heal, Paint, Crop }

@Composable
fun EditorScreen(model: AppViewModel) {
    val open by model.editor.collectAsStateWithLifecycle()
    val result by model.result.collectAsStateWithLifecycle()
    val editor = open ?: return
    val ui by editor.state.collectAsStateWithLifecycle()
    var comparing by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var fromFrame by remember { mutableStateOf(false) }
    var brush by remember { mutableFloatStateOf(0.03f) }
    val saving = result?.saving == true
    val start = remember(editor) { ui.edit }
    // Repairs belong to the stack itself, so they are always kept and any saved edit is made again on top of them.
    val drop = {
        if (ui.repairs > 0) editor.change("discard") { start }
        model.closeEditor(keep = ui.repairs > 0)
    }
    val leave = { if (ui.edit == start) drop() else leaving = true }
    BackHandler { leave() }

    val touch = when (ui.panel) {
        Panel.Crop -> Touch.Crop
        Panel.Retouch -> if (!fromFrame) Touch.Heal else if (ui.repairFrame != null) Touch.Paint else Touch.Look
        else -> Touch.Look
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(Icons.Close, "Leave the editor", enabled = !saving) { leave() }
            IconButton(Icons.Undo, "Undo", enabled = ui.canUndo) { editor.undo() }
            IconButton(Icons.Redo, "Redo", enabled = ui.canRedo) { editor.redo() }
            HoldButton(Icons.Compare, "Hold to see the unedited picture") { comparing = it }
            Box(Modifier.weight(1f))
            PillButton("Auto", icon = Icons.Wand) { editor.automatic() }
            Box(Modifier.width(8.dp))
            PillButton(if (saving) "Saving" else "Done", filled = true, enabled = !saving) { model.closeEditor(keep = true) }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black).clipToBounds(), contentAlignment = Alignment.Center) {
            Stage(editor, ui, touch, comparing, brush)
            val note = when {
                ui.busy != null -> ui.busy
                comparing -> "Before"
                else -> null
            }
            if (note != null) {
                Text(
                    note,
                    Modifier.align(Alignment.TopCenter).padding(12.dp).clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 14.dp, vertical = 8.dp),
                    style = Type.Value,
                )
            }
        }
        Column(Modifier.fillMaxWidth().background(Ink.Panel)) {
            Box(Modifier.fillMaxWidth().height(150.dp), contentAlignment = Alignment.Center) {
                when (ui.panel) {
                    Panel.Looks -> Looks(editor, ui)
                    Panel.Light -> Tools(editor, ui, Tool.light)
                    Panel.Colour -> Colours(editor, ui)
                    Panel.Detail -> Tools(editor, ui, Tool.detail)
                    Panel.Background -> Background(editor, ui)
                    Panel.Crop -> CropTools(editor, ui)
                    Panel.Retouch -> Retouch(editor, ui, fromFrame, brush, { fromFrame = it }, { brush = it })
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(bottom = 6.dp)) {
                Panel.entries.forEach { panel ->
                    val on = panel == ui.panel
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Tab) { editor.show(panel) }.padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(panel.icon, null, Modifier.size(24.dp), tint = if (on) Ink.Accent else Ink.Muted)
                        Text(panel.title, style = Type.Small, color = if (on) Ink.Accent else Ink.Muted, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
    if (leaving) {
        BottomPanel("Leave without your changes?", { leaving = false }) {
            PillButton("Keep changes", Modifier.fillMaxWidth(), filled = true) { leaving = false; model.closeEditor(keep = true) }
            PillButton("Discard changes", Modifier.fillMaxWidth()) { leaving = false; drop() }
        }
    }
}

private val Panel.icon: ImageVector
    get() = when (this) {
        Panel.Looks -> Icons.Looks
        Panel.Light -> Icons.Sun
        Panel.Colour -> Icons.Drop
        Panel.Detail -> Icons.Peaking
        Panel.Background -> Icons.Layers
        Panel.Crop -> Icons.Crop
        Panel.Retouch -> Icons.Brush
    }

@Composable
private fun HoldButton(icon: ImageVector, label: String, onHold: (Boolean) -> Unit) = Box(
    Modifier.size(48.dp).clip(CircleShape).semantics { contentDescription = label }.pointerInput(Unit) {
        detectTapGestures(onPress = {
            onHold(true)
            tryAwaitRelease()
            onHold(false)
        })
    },
    contentAlignment = Alignment.Center,
) { Icon(icon, null, Modifier.size(24.dp), tint = Ink.Text) }

// ---------------------------------------------------------------------- picture

/** Where the picture sits on screen, for drawing and for finding out what a finger touches. */
private class Placement(val editor: Editor, val frame: Frame, val whole: Boolean, view: IntSize, zoom: Float, pan: Offset, margin: Float) {
    private val w = editor.width
    private val h = editor.height
    private val tw = frame.turnedWidth(w, h).toFloat()
    private val th = frame.turnedHeight(w, h).toFloat()
    private val left = if (whole) 0f else frame.left * tw
    private val top = if (whole) 0f else frame.top * th
    private val cw = if (whole) tw else (frame.right - frame.left) * tw
    private val ch = if (whole) th else (frame.bottom - frame.top) * th
    val scale = min((view.width - 2 * margin) / cw, (view.height - 2 * margin) / ch) * zoom
    val area = Offset((view.width - cw * scale) / 2 + pan.x, (view.height - ch * scale) / 2 + pan.y).let {
        Rect(it, Size(cw * scale, ch * scale))
    }

    /** Pixels of a copy that is [width] wide to screen pixels. */
    fun matrix(width: Int): Matrix = Matrix(frame.matrix(w, h)).apply {
        val k = w.toFloat() / width
        preScale(k, k)
        postTranslate(-left, -top)
        postScale(scale, scale)
        postTranslate(area.left, area.top)
    }

    /** A point on screen as shares of the unturned picture, or null outside it. */
    fun toPicture(p: Offset): Offset? {
        val inverse = Matrix()
        matrix(w).invert(inverse)
        val xy = floatArrayOf(p.x, p.y).also(inverse::mapPoints)
        return Offset(xy[0] / w, xy[1] / h).takeIf { it.x in 0f..1f && it.y in 0f..1f && area.contains(p) }
    }

    /** Converts a radius on screen to a share of the picture's shorter side, and back. */
    private val side = min(w, h) * frame.zoom(w, h) * scale
    fun toShare(radius: Float) = radius / side
    fun toScreen(share: Float) = share * side
}

@Composable
private fun Stage(editor: Editor, ui: EditorUi, touch: Touch, comparing: Boolean, brush: Float) {
    var zoom by remember(editor) { mutableFloatStateOf(1f) }
    var pan by remember(editor) { mutableStateOf(Offset.Zero) }
    var stroke by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var tapped by remember { mutableStateOf<Offset?>(null) }
    var lastTap by remember { mutableLongStateOf(0L) }
    val now by rememberUpdatedState(ui)
    val brushNow by rememberUpdatedState(brush)
    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG) }
    val cropping = touch == Touch.Crop

    LaunchedEffect(cropping) { if (cropping) { zoom = 1f; pan = Offset.Zero } }
    LaunchedEffect(tapped) { if (tapped != null) { kotlinx.coroutines.delay(500); tapped = null } }

    fun limit(p: Offset, z: Float, size: IntSize) =
        Offset(p.x.coerceIn(-size.width * (z - 1) / 2, size.width * (z - 1) / 2), p.y.coerceIn(-size.height * (z - 1) / 2, size.height * (z - 1) / 2))

    Canvas(
        Modifier
            .fillMaxSize()
            .semantics { contentDescription = "Picture being edited" }
            // A drag that starts near the side of the screen is meant for the picture, not for going back.
            .then(if (touch == Touch.Look) Modifier else Modifier.systemGestureExclusion())
            .pointerInput(editor, touch) {
                val margin = if (cropping) CROP_MARGIN.toPx() else 0f
                fun place() = Placement(editor, now.edit.frame, cropping, size, zoom, pan, margin)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    var several = false
                    var moved = false
                    val path = arrayListOf(down.position)
                    val begin = now.edit.frame
                    val handle = if (cropping) handleAt(begin, place().area, down.position, 34.dp.toPx()) else 0
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers >= 2 && !cropping) {
                            several = true
                            stroke = emptyList()
                            val next = (zoom * event.calculateZoom()).coerceIn(1f, 16f)
                            val touchPoint = event.calculateCentroid(useCurrent = false)
                            if (touchPoint != Offset.Unspecified) {
                                val from = touchPoint - Offset(size.width / 2f, size.height / 2f)
                                pan = limit((pan - from) * (next / zoom) + from + event.calculatePan(), next, size)
                                zoom = next
                            }
                        } else if (!several) {
                            val at = event.changes.first().position
                            if ((at - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                            when (touch) {
                                Touch.Paint -> { path += at; stroke = path.toList() }
                                Touch.Crop -> if (moved) {
                                    val area = place().area
                                    val dx = (at.x - down.position.x) / area.width
                                    val dy = (at.y - down.position.y) / area.height
                                    val shape = editor.shape(begin)
                                    editor.change("crop") { it.copy(frame = begin.dragged(handle, dx, dy, shape)) }
                                }
                                else -> if (moved) pan = limit(pan + event.calculatePan(), zoom, size)
                            }
                        }
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })

                    if (several || now.busy != null) {
                        stroke = emptyList()
                    } else if (touch == Touch.Paint) {
                        val spot = place()
                        val points = path.mapNotNull(spot::toPicture).flatMap { listOf(it.x, it.y) }
                        if (points.isNotEmpty()) editor.paint(points.toFloatArray(), brushNow)
                        stroke = emptyList()
                    } else if (touch == Touch.Heal && !moved) {
                        place().toPicture(down.position)?.let { editor.heal(it.x, it.y, brushNow); tapped = down.position }
                    } else if (touch == Touch.Look && !moved) {
                        val time = System.currentTimeMillis()
                        if (time - lastTap < 320) {
                            if (zoom > 1.05f) { zoom = 1f; pan = Offset.Zero } else {
                                val from = down.position - Offset(size.width / 2f, size.height / 2f)
                                zoom = 4f
                                pan = limit(from * -3f, 4f, size)
                            }
                        }
                        lastTap = time
                    }
                }
            },
    ) {
        val margin = if (cropping) CROP_MARGIN.toPx() else 0f
        val view = IntSize(size.width.roundToInt(), size.height.roundToInt())
        val spot = Placement(editor, ui.edit.frame, cropping, view, zoom, pan, margin)
        val bitmap = if (comparing) editor.original else ui.picture?.bitmap ?: editor.original
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.save()
            canvas.nativeCanvas.clipRect(RectF(spot.area.left, spot.area.top, spot.area.right, spot.area.bottom))
            canvas.nativeCanvas.drawBitmap(bitmap, spot.matrix(bitmap.width), paint)
            canvas.nativeCanvas.restore()
        }
        if (cropping) drawCrop(ui.edit.frame, spot.area)
        tapped?.let { drawCircle(Ink.Accent, spot.toScreen(brush), it, style = Stroke(2.dp.toPx())) }
        if (stroke.isNotEmpty()) {
            val line = Path().apply {
                moveTo(stroke[0].x, stroke[0].y)
                stroke.forEach { lineTo(it.x, it.y) }
            }
            drawPath(line, Ink.Accent.copy(alpha = 0.45f), style = Stroke(2 * spot.toScreen(brush), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** Width over height that a crop must keep, in shares of the picture, or null when it is free. */
private fun Editor.shape(frame: Frame): Float? {
    val tw = frame.turnedWidth(width, height).toFloat()
    val th = frame.turnedHeight(width, height).toFloat()
    return when (frame.ratio) {
        Ratio.Free -> null
        Ratio.Original -> 1f
        else -> frame.ratio.value!! * th / tw
    }
}

/** Keeps the crop handles clear of the strip where Android listens for its back swipe. */
private val CROP_MARGIN = 38.dp

private const val LEFT = 1
private const val TOP = 2
private const val RIGHT = 4
private const val BOTTOM = 8

/** Which edges of the crop box a finger grabs; zero moves the whole box. */
private fun handleAt(f: Frame, area: Rect, at: Offset, reach: Float): Int {
    val x0 = area.left + f.left * area.width
    val x1 = area.left + f.right * area.width
    val y0 = area.top + f.top * area.height
    val y1 = area.top + f.bottom * area.height
    var h = 0
    if (at.y in y0 - reach..y1 + reach) if (abs(at.x - x0) < reach) h = h or LEFT else if (abs(at.x - x1) < reach) h = h or RIGHT
    if (at.x in x0 - reach..x1 + reach) if (abs(at.y - y0) < reach) h = h or TOP else if (abs(at.y - y1) < reach) h = h or BOTTOM
    return h
}

private fun Frame.dragged(handle: Int, dx: Float, dy: Float, shape: Float?): Frame {
    val least = 0.08f
    if (handle == 0) {
        val x = dx.coerceIn(-left, 1 - right)
        val y = dy.coerceIn(-top, 1 - bottom)
        return copy(left = left + x, right = right + x, top = top + y, bottom = bottom + y)
    }
    var l = left
    var t = top
    var r = right
    var b = bottom
    if (handle and LEFT != 0) l = (left + dx).coerceIn(0f, r - least)
    if (handle and RIGHT != 0) r = (right + dx).coerceIn(l + least, 1f)
    if (handle and TOP != 0) t = (top + dy).coerceIn(0f, b - least)
    if (handle and BOTTOM != 0) b = (bottom + dy).coerceIn(t + least, 1f)
    if (shape != null) {  // keep the shape, growing from the opposite side
        val sideways = handle and (LEFT or RIGHT) != 0
        var w = if (sideways) r - l else (b - t) * shape
        w = min(w, min(if (handle and LEFT != 0) r else 1 - l, (if (handle and TOP != 0) b else 1 - t) * shape))
        val h = w / shape
        if (handle and LEFT != 0) l = r - w else r = l + w
        if (handle and TOP != 0) t = b - h else b = t + h
    }
    return copy(left = l, top = t, right = r, bottom = b)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCrop(f: Frame, area: Rect) {
    val box = Rect(area.left + f.left * area.width, area.top + f.top * area.height, area.left + f.right * area.width, area.top + f.bottom * area.height)
    val shade = Color.Black.copy(alpha = 0.6f)
    drawRect(shade, Offset(area.left, area.top), Size(area.width, box.top - area.top))
    drawRect(shade, Offset(area.left, box.bottom), Size(area.width, area.bottom - box.bottom))
    drawRect(shade, Offset(area.left, box.top), Size(box.left - area.left, box.height))
    drawRect(shade, Offset(box.right, box.top), Size(area.right - box.right, box.height))
    for (k in 1..2) {
        val x = box.left + box.width * k / 3
        val y = box.top + box.height * k / 3
        drawLine(Color.White.copy(alpha = 0.4f), Offset(x, box.top), Offset(x, box.bottom), 1.dp.toPx())
        drawLine(Color.White.copy(alpha = 0.4f), Offset(box.left, y), Offset(box.right, y), 1.dp.toPx())
    }
    drawRect(Ink.Text, box.topLeft, box.size, style = Stroke(1.5.dp.toPx()))
    val arm = 20.dp.toPx()
    val thick = 4.dp.toPx()
    for ((x, sx) in listOf(box.left to 1, box.right to -1)) for ((y, sy) in listOf(box.top to 1, box.bottom to -1)) {
        drawLine(Ink.Accent, Offset(x, y), Offset(x + sx * arm, y), thick, StrokeCap.Round)
        drawLine(Ink.Accent, Offset(x, y), Offset(x, y + sy * arm), thick, StrokeCap.Round)
    }
}

// ---------------------------------------------------------------------- panels

@Composable
private fun Chip(title: String, value: String, on: Boolean, changed: Boolean, onReset: () -> Unit, onClick: () -> Unit) {
    var last by remember { mutableLongStateOf(0L) }
    Column(
        Modifier.width(84.dp).clip(RoundedCornerShape(12.dp)).background(if (on) Ink.Raised else Color.Transparent)
            .clickable(role = Role.RadioButton) {  // a second tap right after the first sets the value back
                val time = System.currentTimeMillis()
                if (on && time - last < 350) onReset() else onClick()
                last = time
            }
            .semantics { contentDescription = "$title $value" }
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = Type.Small, color = if (on) Ink.Text else Ink.Muted, maxLines = 1, softWrap = false)
        Text(value, style = Type.Value, color = if (changed) Ink.Accent else Ink.Text)
    }
}

private fun signed(v: Int, from: Int = -100) = if (from < 0 && v > 0) "+$v" else "$v"

@Composable
private fun Tools(editor: Editor, ui: EditorUi, tools: List<Tool>, onSelect: (Tool) -> Unit = {}) {
    var tool by remember(tools) { mutableStateOf(tools.first()) }
    LaunchedEffect(tool) { onSelect(tool) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LazyRow(contentPadding = PaddingValues(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(tools, key = { it.name }) { t ->
                val value = ui.edit[t]
                Chip(t.title, signed(value, t.from), t == tool, value != t.start, { editor.change(t to "reset") { it.with(t, t.start) } }) { tool = t }
            }
        }
        val t = tool
        Dial(t.title, 100 - t.from + 1, ui.edit[t] - t.from, { signed(it + t.from, t.from) }, 10, tick = 7f) { step ->
            editor.change(t) { it.with(t, step + t.from) }
        }
    }
}

@Composable
private fun Looks(editor: Editor, ui: EditorUi) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(listOf<Look?>(null) + Look.entries.filter { !it.needsDepth || editor.hasDepth }) { look ->
            val on = look == ui.edit.look
            Column(
                Modifier.width(68.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.RadioButton) { editor.change("look $look") { it.copy(look = look, lookStrength = 100) } },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)).background(Ink.Raised)
                        .border(2.dp, if (on) Ink.Accent else Color.Transparent, RoundedCornerShape(12.dp)),
                ) {
                    ui.looks[look]?.let { Image(remember(it) { it.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                }
                Text(look?.title ?: "None", style = Type.Small, color = if (on) Ink.Accent else Ink.Muted, maxLines = 1)
            }
        }
    }
    if (ui.edit.look != null) {
        Dial("Strength", 101, ui.edit.lookStrength, { "$it" }, 10, tick = 7f) { v -> editor.change("strength") { it.copy(lookStrength = v) } }
    } else {
        Text("Pick a look, then fine-tune it with the other tools.", Modifier.fillMaxWidth().padding(top = 14.dp), style = Type.Small, textAlign = TextAlign.Center)
    }
}

private val MIXER = listOf(0xFFE5484D, 0xFFF08C3A, 0xFFEBCB3D, 0xFF4CB860, 0xFF3FC1C9, 0xFF4A7DF0, 0xFF9A5FE0, 0xFFE560A8).map { Color(it) }

@Composable
private fun Colours(editor: Editor, ui: EditorUi) {
    var band by remember { mutableIntStateOf(-1) }
    var part by remember { mutableIntStateOf(1) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                "All", Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.RadioButton) { band = -1 }.padding(horizontal = 10.dp, vertical = 8.dp),
                style = Type.Value, color = if (band < 0) Ink.Accent else Ink.Muted,
            )
            MIXER.forEachIndexed { i, colour ->
                val used = (0..2).any { ui.edit.mixer[it * 8 + i] != 0 }
                Box(
                    Modifier.size(36.dp).clip(CircleShape).border(2.dp, if (band == i) Ink.Text else Color.Transparent, CircleShape)
                        .clickable(role = Role.RadioButton) { band = i }.semantics { contentDescription = Edit.MIXER_COLOURS[i] },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(24.dp).clip(CircleShape).background(colour), contentAlignment = Alignment.Center) {
                        if (used) Box(Modifier.size(7.dp).clip(CircleShape).background(Color.White))
                    }
                }
            }
        }
        if (band < 0) {
            Tools(editor, ui, Tool.colour)
        } else {
            val names = listOf("Hue", "Saturation", "Lightness")
            Row(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                names.forEachIndexed { i, name ->
                    val slot = i * 8 + band
                    Chip(name, signed(ui.edit.mixer[slot]), part == i, ui.edit.mixer[slot] != 0, { editor.change("mix reset $slot") { it.mixed(slot, 0) } }) { part = i }
                }
            }
            val slot = part * 8 + band
            Dial("${Edit.MIXER_COLOURS[band]} ${names[part]}", 201, ui.edit.mixer[slot] + 100, { signed(it - 100) }, 10, tick = 7f) { v ->
                editor.change("mix $slot") { it.mixed(slot, v - 100) }
            }
        }
    }
}

private fun Edit.mixed(slot: Int, value: Int) = copy(mixer = mixer.toMutableList().also { it[slot] = value })

@Composable
private fun Background(editor: Editor, ui: EditorUi) {
    if (!editor.hasDepth) {
        Text(
            "This picture has no depth map yet. Leave the editor, press Stack again, and the background tools will work here.",
            Modifier.padding(horizontal = 32.dp), style = Type.Body, color = Ink.Muted, textAlign = TextAlign.Center,
        )
        return
    }
    // While choosing where the background starts, tint it so the edge is easy to place.
    Tools(editor, ui, Tool.background) { editor.showBackground(it == Tool.BackStart) }
}

@Composable
private fun CropTools(editor: Editor, ui: EditorUi) {
    val frame = ui.edit.frame
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            item {
                IconButton(Icons.Turn, "Turn a quarter") {
                    editor.change("turn ${System.nanoTime()}") { e ->
                        val f = e.frame.copy(quarterTurns = (e.frame.quarterTurns + 1) % 4)
                        e.copy(frame = if (f.ratio == Ratio.Free) f.copy(left = 0f, top = 0f, right = 1f, bottom = 1f) else f.shaped(f.ratio, editor.width, editor.height))
                    }
                }
            }
            item {
                IconButton(Icons.Mirror, "Mirror", active = frame.mirrored) {
                    editor.change("mirror ${System.nanoTime()}") { it.copy(frame = it.frame.copy(mirrored = !it.frame.mirrored)) }
                }
            }
            items(Ratio.entries) { ratio ->
                val on = ratio == frame.ratio
                Text(
                    ratio.title,
                    Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) Ink.Raised else Color.Transparent)
                        .clickable(role = Role.RadioButton) { editor.change("ratio $ratio") { it.copy(frame = it.frame.shaped(ratio, editor.width, editor.height)) } }
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    style = Type.Value, color = if (on) Ink.Accent else Ink.Text,
                )
            }
        }
        Dial("Straighten", 181, ((frame.angle + 45) * 2).roundToInt(), { "${(it - 90) / 2}°" }, 10, tick = 8f) { step ->
            editor.change("angle") { it.copy(frame = it.frame.copy(angle = step / 2f - 45)) }
        }
    }
}

@Composable
private fun Retouch(editor: Editor, ui: EditorUi, fromFrame: Boolean, brush: Float, onMode: (Boolean) -> Unit, onBrush: (Float) -> Unit) =
    Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Segments(listOf("Heal spots", "Repair from a frame"), if (fromFrame) 1 else 0) { onMode(it == 1) }
        if (!fromFrame) {
            Text("Tap dust, a scratch or a stray hair to remove it. Pinch to zoom in first.", style = Type.Small)
        } else if (editor.repairFrames.isEmpty()) {
            Text("Leave the editor and press Stack again to repair from single frames.", style = Type.Small)
        } else if (ui.repairFrame == null) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(editor.repairFrames, key = { it.name }) { file ->
                    val thumb by produceState<ImageBitmap?>(null, file) {
                        value = withContext(Dispatchers.IO) { loadThumbnail(file, 160)?.asImageBitmap() }
                    }
                    Box(
                        Modifier.size(58.dp).clip(RoundedCornerShape(10.dp)).background(Ink.Raised)
                            .clickable(enabled = ui.busy == null, role = Role.Button) { editor.chooseRepairFrame(file) },
                    ) {
                        thumb?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        Text(
                            file.nameWithoutExtension.takeLast(3).trimStart('0'),
                            Modifier.align(Alignment.BottomEnd).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 4.dp),
                            style = Type.Small, color = Ink.Text,
                        )
                    }
                }
            }
            Text("Pick a frame where the damaged part looks right.", style = Type.Small)
            return@Column
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val name = ui.repairFrame.nameWithoutExtension.takeLast(3).trimStart('0')
                Text("Paint over the damage to copy it from frame $name.", Modifier.weight(1f), style = Type.Small)
                Text(
                    "Undo stroke", Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = ui.repairs > 0) { editor.undoRepair() }.padding(8.dp),
                    style = Type.Value, color = if (ui.repairs > 0) Ink.Accent else Ink.Line,
                )
                Text(
                    "Other frame", Modifier.clip(RoundedCornerShape(10.dp)).clickable { editor.releaseRepairFrame() }.padding(8.dp),
                    style = Type.Value, color = Ink.Accent,
                )
            }
        }
        Setting("Size", brush, 0.006f..0.12f, "${(brush * 100).roundToInt().coerceAtLeast(1)}") { onBrush(it) }
    }
