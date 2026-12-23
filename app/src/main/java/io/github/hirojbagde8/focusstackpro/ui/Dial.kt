package io.github.hirojbagde8.focusstackpro.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** A camera-style ruler that turns under a fixed needle. Values are positions in a list. */
@Composable
fun Dial(
    name: String,
    size: Int,
    index: Int,
    label: (Int) -> String,
    labelEvery: Int,
    modifier: Modifier = Modifier,
    tick: Float = 11f,
    onIndex: (Int) -> Unit,
) {
    if (size < 1) return
    val spacing = with(LocalDensity.current) { tick.dp.toPx() }
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val measurer = rememberTextMeasurer()
    val position = remember(name, size) { Animatable(index.toFloat()).apply { updateBounds(0f, size - 1f) } }
    var touching by remember(name, size) { mutableStateOf(false) }
    var sent by remember(name, size) { mutableStateOf(index) }
    val send by rememberUpdatedState(onIndex)

    fun settle(value: Float) {
        val next = value.roundToInt().coerceIn(0, size - 1)
        if (next != sent) {
            sent = next
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            send(next)
        }
    }
    LaunchedEffect(index, name, size) {
        if (!touching && index != sent) {
            sent = index
            position.animateTo(index.toFloat())
        }
    }
    val drag = rememberDraggableState { delta ->
        val next = (position.value - delta / spacing).coerceIn(0f, size - 1f)
        scope.launch { position.snapTo(next) }
        settle(next)
    }
    Canvas(
        modifier
            .fillMaxWidth()
            .height(52.dp)
            .draggable(
                drag, Orientation.Horizontal,
                onDragStarted = { touching = true },
                onDragStopped = { velocity ->
                    position.animateDecay(-velocity / spacing, exponentialDecay(3f)) { settle(value) }
                    position.animateTo(position.value.roundToInt().toFloat())
                    touching = false
                },
            )
            .semantics {
                contentDescription = name
                stateDescription = label(index.coerceIn(0, size - 1))
                progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..(size - 1f), size)
                setProgress { settle(it); true }
            },
    ) {
        val centre = this.size.width / 2
        val visible = (centre / spacing).toInt() + 2
        val base = floor(position.value).toInt()
        val bottom = this.size.height - 8.dp.toPx()
        for (i in (base - visible).coerceAtLeast(0)..(base + visible).coerceAtMost(size - 1)) {
            val x = centre + (i - position.value) * spacing
            val fade = (1f - abs(x - centre) / centre).coerceIn(0f, 1f)
            val major = i % labelEvery == 0
            drawLine(
                (if (major) Ink.Text else Ink.Muted).copy(alpha = fade * if (major) 0.9f else 0.55f),
                Offset(x, bottom - (if (major) 14.dp else 8.dp).toPx()), Offset(x, bottom), 1.5.dp.toPx(),
            )
            if (major && fade > 0.08f) {
                val text = measurer.measure(label(i), Type.Small)
                drawText(text, Ink.Muted, Offset(x - text.size.width / 2, 2.dp.toPx()), alpha = fade)
            }
        }
        drawLine(Ink.Accent, Offset(centre, bottom - 22.dp.toPx()), Offset(centre, bottom + 4.dp.toPx()), 2.5.dp.toPx())
    }
}
