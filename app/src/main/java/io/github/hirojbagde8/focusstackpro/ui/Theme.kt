package io.github.hirojbagde8.focusstackpro.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hirojbagde8.focusstackpro.AppViewModel
import kotlinx.coroutines.delay

/** Colours. The near-to-far ramp is the one the engine uses to paint depth maps. */
object Ink {
    val Background = Color(0xFF0B0A10)
    val Panel = Color(0xFF16141D)
    val Raised = Color(0xFF25222E)
    val Line = Color(0xFF383442)
    val Text = Color(0xFFF4F0E8)
    val Muted = Color(0xFFA8A2B2)
    val Accent = Color(0xFFFAA454)
    val OnAccent = Color(0xFF23130A)
    val Peak = Color(0xFF5CFFB0)
    val Danger = Color(0xFFFF8A80)
    val Near = Color(0xFFFCECA4)
    val Far = Color(0xFF8E327E)
    val Ramp = listOf(Near, Accent, Color(0xFFE2545C), Far, Color(0xFF422270))
    val Depth: Brush = Brush.horizontalGradient(Ramp)
}

object Type {
    private const val TABULAR = "tnum"
    val Title = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Ink.Text)
    val Body = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, color = Ink.Text)
    val Small = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, color = Ink.Muted)
    val Value = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Ink.Text, fontFeatureSettings = TABULAR)
    val Huge = TextStyle(fontSize = 96.sp, fontWeight = FontWeight.Light, color = Ink.Text, fontFeatureSettings = TABULAR)
}

@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Ink.Accent, onPrimary = Ink.OnAccent, background = Ink.Background, onBackground = Ink.Text,
        surface = Ink.Panel, onSurface = Ink.Text, surfaceContainer = Ink.Raised, onSurfaceVariant = Ink.Muted,
        outline = Ink.Line, error = Ink.Danger,
    ),
    content = content,
)

@Composable
fun IconButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(), enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon, contentDescription = label, modifier = Modifier.size(24.dp),
            tint = when {
                !enabled -> Ink.Line
                active -> Ink.Accent
                else -> Ink.Text
            },
        )
    }
}

@Composable
fun PillButton(
    text: String,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    val content = when {
        !enabled -> Ink.Muted
        filled -> Ink.OnAccent
        else -> Ink.Text
    }
    Row(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (filled && enabled) Ink.Accent else Ink.Raised)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .defaultMinSize(minHeight = 48.dp)
            .padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = content)
        Text(text, style = Type.Value, color = content, maxLines = 1)
    }
}

/** A row of choices with one picked. */
@Composable
fun Segments(labels: List<String>, selected: Int, modifier: Modifier = Modifier, enabled: Boolean = true, onSelect: (Int) -> Unit) = Row(
    modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Ink.Background).padding(3.dp),
) {
    labels.forEachIndexed { i, label ->
        val on = i == selected
        Box(
            Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) Ink.Raised else Color.Transparent)
                .clickable(enabled = enabled, role = Role.Tab) { onSelect(i) }.padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) { Text(label, style = Type.Value, color = if (on) Ink.Accent else Ink.Muted, maxLines = 1) }
    }
}

/** A panel that rises from the bottom over a dimmed screen. */
@Composable
fun BottomPanel(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss)) {
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(Ink.Panel)
                .clickable(remember { MutableInteractionSource() }, null) {}
                .navigationBarsPadding().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = Type.Title)
                IconButton(Icons.Close, "Close", onClick = onDismiss)
            }
            content()
        }
    }
}

/** Short messages shown over any screen for a few seconds. */
@Composable
fun BoxScope.MessageHost(model: AppViewModel) {
    val message by model.message.collectAsStateWithLifecycle()
    val text = message ?: return
    LaunchedEffect(text) {
        delay(1800L + 45L * text.length)
        model.message.compareAndSet(text, null)
    }
    Text(
        text,
        Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Ink.Text)
            .clickable { model.message.value = null }
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = Type.Body, color = Ink.Background, textAlign = TextAlign.Center,
    )
}
