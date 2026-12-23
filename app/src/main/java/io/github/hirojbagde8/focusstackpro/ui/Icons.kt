package io.github.hirojbagde8.focusstackpro.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Line icons drawn on a 24-unit grid. */
object Icons {
    val Back = line("M15 5l-7 7 7 7")
    val Close = line("M6 6l12 12M18 6L6 18")
    val Share = line("M12 15V4M8 8l4-4 4 4M5 13v7h14v-7")
    val Save = line("M12 4v11M8 11l4 4 4-4M5 20h14")
    val Delete = line("M5 7h14M10 7V4h4v3M7 7l1 13h8l1-13")
    val Torch = line("M13 3L6 13h5l-1 8 8-11h-6z")
    val Timer = line("M12 7a7 7 0 1 0 0.01 0zM12 11v3.5M10 3.5h4")
    val Grid = line("M4 4h16v16H4zM9.3 4v16M14.7 4v16M4 9.3h16M4 14.7h16")
    val Peaking = line("M3 18l6-10 4 6 3-4 5 8z")
    val Loupe = line("M10.5 4a6.5 6.5 0 1 0 0.01 0zM15.5 15.5L20 20M10.5 8v5M8 10.5h5")
    val Import = line("M4 8h12v12H4zM8 8V4h12v12h-4M10 11v6M7 14h6")
    val More = line("M12 5.5v0.01M12 12v0.01M12 18.5v0.01", 3f)
    val Undo = line("M9 7L4 12l5 5M4 12h10a5 5 0 0 1 0 10h-3")
    val Redo = line("M15 7l5 5-5 5M20 12H10a5 5 0 0 0 0 10h3")
    val Compare = line("M12 3v18M4 6h5v12H4zM15 6h5v12h-5")
    val Wand = line("M5 19L15 9M13 7l4 4M18 3v3M16.500 4.500h3M20 11v2M7 4v2")
    val Looks = line("M12 4a5 5 0 1 0 0.01 0zM8 11a5 5 0 1 0 0.01 0zM16 11a5 5 0 1 0 0.01 0z")
    val Sun = line("M12 8a4 4 0 1 0 0.01 0zM12 2v2.500M12 19.500V22M2 12h2.500M19.500 12H22M5 5l1.800 1.800M17.200 17.200L19 19M19 5l-1.800 1.800M6.800 17.200L5 19")
    val Drop = line("M12 3c4 5 6 8 6 11a6 6 0 0 1-12 0c0-3 2-6 6-11z")
    val Crop = line("M7 2v15h15M2 7h15v15")
    val Brush = line("M20 4L10 14M10 14c-3 0-4 2-4 4 0 1-1 2-3 2 3 2 9 1 9-3 0-1.500-1-3-2-3z")
    val Turn = line("M4 13a8 8 0 1 0 3-6.200M7 2v5h5")
    val Mirror = line("M12 3v18M9 7L3 18h6zM15 7l6 11h-6z")
    val Anchor = line("M12 5a2 2 0 1 0 0.01 0zM12 9v12M8 12h8M4 14c0 4 4 7 8 7s8-3 8-7")
    val Minus = line("M6 12h12")
    val Plus = line("M6 12h12M12 6v12")
    val Phone = line("M4 8h3l2-3h6l2 3h3v11H4zM12 10a3.2 3.2 0 1 0 0.01 0z")
    val Scan = line("M4 8V4h4M16 4h4v4M20 16v4h-4M8 20H4v-4M7 12h10")
    val Layers = line("M12 3l9 5-9 5-9-5zM3 12l9 5 9-5M3 16l9 5 9-5")

    private fun line(path: String, width: Float = 1.75f): ImageVector =
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(
                pathData = addPathNodes(path),
                stroke = SolidColor(Color.White),
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
}
