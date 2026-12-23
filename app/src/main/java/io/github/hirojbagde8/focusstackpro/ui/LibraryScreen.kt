package io.github.hirojbagde8.focusstackpro.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hirojbagde8.focusstackpro.AppViewModel
import io.github.hirojbagde8.focusstackpro.stack.Stack
import io.github.hirojbagde8.focusstackpro.stack.StackEngine
import java.io.File
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun LibraryScreen(model: AppViewModel) {
    val stacks by model.library.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(Icons.Back, "Back to camera") { model.showCamera() }
            Text("Library", style = Type.Title)
        }
        if (stacks.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
            ) {
                Text("No stacks yet", style = Type.Title)
                Text(
                    "Take a bracket with the shutter button, or import a series of pictures taken at different focus distances.",
                    style = Type.Body, color = Ink.Muted,
                )
                PillButton("Open camera", filled = true) { model.showCamera() }
            }
        } else {
            LazyVerticalGrid(
                GridCells.Adaptive(150.dp),
                contentPadding = PaddingValues(14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(stacks, key = { it.id }) { stack ->
                    Column(
                        Modifier.clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button) { model.open(stack) },
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp)).background(Ink.Raised)) {
                            rememberThumbnail(stack, 480)?.let {
                                Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            }
                        }
                        Text(stack.title, Modifier.padding(horizontal = 4.dp).padding(top = 6.dp), style = Type.Value, maxLines = 1)
                        val details = remember(stack) {
                            listOfNotNull(
                                "${stack.frames.size} frames", "${stack.megabytes} MB",
                                "not stacked".takeIf { !stack.result.exists() },
                            ).joinToString(" · ")
                        }
                        Text(
                            details,
                            Modifier.padding(horizontal = 4.dp).padding(bottom = 6.dp), style = Type.Small,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun rememberThumbnail(stack: Stack?, size: Int): ImageBitmap? {
    val file = stack?.let { if (it.picture.exists()) it.picture else it.frames.getOrNull(it.frames.size / 2) }
    val image by produceState<ImageBitmap?>(null, file, file?.lastModified()) {
        value = file?.let { withContext(Dispatchers.IO) { loadThumbnail(it, size)?.asImageBitmap() } }
    }
    return image
}

/** Small upright copy of a picture, at least [size] pixels on its long side where possible. */
fun loadThumbnail(file: File, size: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val rotation = StackEngine.rotationOf(file, bounds.outMimeType)
    if (rotation == 0) return bitmap
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
}
