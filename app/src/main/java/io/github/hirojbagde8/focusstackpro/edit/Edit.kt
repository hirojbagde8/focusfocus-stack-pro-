package io.github.hirojbagde8.focusstackpro.edit

import android.graphics.Matrix
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject

/** One slider of the editor. [slot] is its place in the native settings array. */
enum class Tool(val title: String, val slot: Int, val from: Int = -100, val start: Int = 0) {
    Exposure("Exposure", 0), Contrast("Contrast", 1), Highlights("Highlights", 2), Shadows("Shadows", 3),
    Whites("Whites", 4), Blacks("Blacks", 5), Vignette("Vignette", 15), Fade("Fade", 16, from = 0),
    Warmth("Warmth", 6), Tint("Tint", 7), Saturation("Saturation", 8), Vibrance("Vibrance", 9),
    Sharpness("Sharpness", 10), Texture("Texture", 11), Clarity("Clarity", 12), Dehaze("Dehaze", 13),
    Noise("Noise", 14, from = 0),
    BackStart("Starts at", 27, from = 0, start = 50), BackLight("Light", 24), BackBlur("Blur", 25, from = 0),
    BackColour("Colour", 26);

    companion object {
        val light = listOf(Exposure, Contrast, Highlights, Shadows, Whites, Blacks, Vignette, Fade)
        val colour = listOf(Warmth, Tint, Vibrance, Saturation)
        val detail = listOf(Sharpness, Texture, Clarity, Dehaze, Noise)
        val background = listOf(BackStart, BackLight, BackBlur, BackColour)
        /** The order in which the native Auto function returns its suggestions. */
        val automatic = listOf(Exposure, Contrast, Highlights, Shadows, Whites, Blacks, Warmth, Tint, Vibrance)
    }
}

/** Ready-made looks: native settings by slot, blended in by strength. */
enum class Look(val title: String, vararg settings: Pair<Int, Float>, val needsDepth: Boolean = false) {
    Crisp("Crisp", 1 to 0.2f, 12 to 0.35f, 11 to 0.35f, 10 to 0.3f, 9 to 0.15f),
    Vivid("Vivid", 1 to 0.22f, 9 to 0.55f, 8 to 0.08f, 12 to 0.2f, 4 to 0.15f),
    Studio("Studio", 24 to -0.75f, 25 to 0.25f, 1 to 0.12f, 12 to 0.2f, needsDepth = true),
    Soft("Soft", 1 to -0.2f, 12 to -0.3f, 3 to 0.3f, 2 to -0.2f, 16 to 0.25f, 0 to 0.05f),
    Amber("Amber", 6 to 0.38f, 1 to 0.1f, 9 to 0.2f, 18 to 0.02f, 20 to -0.03f, 21 to 0.03f, 23 to -0.03f, 15 to -0.15f),
    Frost("Frost", 6 to -0.35f, 1 to 0.12f, 8 to -0.12f, 20 to 0.04f, 18 to -0.02f, 4 to 0.15f),
    Film("Film", 16 to 0.45f, 1 to 0.12f, 8 to -0.12f, 18 to -0.02f, 19 to 0.01f, 20 to 0.035f, 21 to 0.03f, 22 to 0.012f, 23 to -0.03f),
    Night("Night", 0 to -0.18f, 1 to 0.35f, 5 to -0.35f, 15 to -0.6f, 9 to 0.25f, 12 to 0.25f),
    Mono("Mono", 17 to 1f, 1 to 0.25f, 12 to 0.25f),
    Ink("Ink", 17 to 1f, 1 to 0.55f, 5 to -0.4f, 12 to 0.4f, 15 to -0.35f);

    val settings: Map<Int, Float> = settings.toMap()
}

enum class Ratio(val title: String, val value: Float?) {
    Free("Free", null), Original("Original", 0f), Square("1:1", 1f), Portrait("4:5", 0.8f), Tall("3:4", 0.75f),
    Wide("4:3", 4 / 3f), Screen("16:9", 16 / 9f), Story("9:16", 9 / 16f),
}

/** Turn, mirror, straighten and crop. The crop box is in shares of the straightened picture. */
data class Frame(
    val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f,
    val quarterTurns: Int = 0, val mirrored: Boolean = false, val angle: Float = 0f, val ratio: Ratio = Ratio.Free,
) {
    fun turnedWidth(w: Int, h: Int) = if (quarterTurns % 2 == 0) w else h
    fun turnedHeight(w: Int, h: Int) = if (quarterTurns % 2 == 0) h else w

    /** How much a straightened picture is enlarged so that no empty corners show. */
    fun zoom(w: Int, h: Int): Float {
        val t = Math.toRadians(abs(angle).toDouble())
        return (cos(t) + sin(t) * max(w.toDouble() / h, h.toDouble() / w)).toFloat()
    }

    /** Picture pixels to pixels of the turned and straightened picture, before cropping. */
    fun matrix(w: Int, h: Int): Matrix = Matrix().apply {
        postTranslate(-w / 2f, -h / 2f)
        if (mirrored) postScale(-1f, 1f)
        postRotate(90f * quarterTurns + angle)
        val z = zoom(w, h)
        postScale(z, z)
        postTranslate(turnedWidth(w, h) / 2f, turnedHeight(w, h) / 2f)
    }

    fun outputSize(w: Int, h: Int): Pair<Int, Int> {
        val z = zoom(w, h)
        return max(1, (turnedWidth(w, h) * (right - left) / z).roundToInt()) to
            max(1, (turnedHeight(w, h) * (bottom - top) / z).roundToInt())
    }

    /** The largest centred box of a given shape. */
    fun shaped(ratio: Ratio, w: Int, h: Int): Frame {
        val tw = turnedWidth(w, h).toFloat()
        val th = turnedHeight(w, h).toFloat()
        val shape = when (ratio) {
            Ratio.Free -> return copy(ratio = ratio)
            Ratio.Original -> tw / th
            else -> ratio.value!!
        }
        val bw = minOf(1f, shape * th / tw)
        val bh = minOf(1f, tw / th / shape)
        return copy(left = (1 - bw) / 2, right = (1 + bw) / 2, top = (1 - bh) / 2, bottom = (1 + bh) / 2, ratio = ratio)
    }
}

/** A healed spot. Positions are shares of the picture, the radius is a share of its shorter side. */
data class Spot(val x: Float, val y: Float, val radius: Float, val fromX: Float, val fromY: Float)

/** Everything done to a picture. The picture itself is never changed, so any of it can be undone later. */
data class Edit(
    val tools: Map<Tool, Int> = emptyMap(),
    /** Hue, then saturation, then lightness, for the eight colours in [MIXER_COLOURS]. */
    val mixer: List<Int> = List(24) { 0 },
    val look: Look? = null,
    val lookStrength: Int = 100,
    val frame: Frame = Frame(),
    val spots: List<Spot> = emptyList(),
) {
    val isNeutral: Boolean get() = this == Edit() || (copy(tools = tools.filter { it.key != Tool.BackStart && it.value != it.key.start }) == Edit())

    operator fun get(tool: Tool): Int = tools[tool] ?: tool.start
    fun with(tool: Tool, value: Int) = copy(tools = if (value == tool.start) tools - tool else tools + (tool to value))

    fun settings(w: Int, h: Int, showBackground: Boolean = false): FloatArray {
        val out = FloatArray(SLOTS)
        look?.settings?.forEach { (slot, value) -> out[slot] = value * lookStrength / 100f }
        for (tool in Tool.entries) out[tool.slot] = (out[tool.slot] + this[tool] / 100f).coerceIn(-1f, 1f)
        mixer.forEachIndexed { i, v -> out[MIXER_SLOT + i] = v / 100f }
        // Vignettes follow the crop: map the picture's corners into the cropped picture.
        val m = frame.matrix(w, h)
        val p = floatArrayOf(0f, 0f, w.toFloat(), 0f, 0f, h.toFloat())
        m.mapPoints(p)
        val tw = frame.turnedWidth(w, h)
        val th = frame.turnedHeight(w, h)
        fun u(i: Int) = (p[i] / tw - frame.left) / (frame.right - frame.left)
        fun v(i: Int) = (p[i + 1] / th - frame.top) / (frame.bottom - frame.top)
        out[FRAME_SLOT] = u(2) - u(0)
        out[FRAME_SLOT + 1] = u(4) - u(0)
        out[FRAME_SLOT + 2] = u(0)
        out[FRAME_SLOT + 3] = v(2) - v(0)
        out[FRAME_SLOT + 4] = v(4) - v(0)
        out[FRAME_SLOT + 5] = v(0)
        out[GUIDE_SLOT] = if (showBackground) 1f else 0f
        return out
    }

    fun toJson(): String = JSONObject().apply {
        put("tools", JSONObject().apply { tools.forEach { (t, v) -> put(t.name, v) } })
        put("mixer", JSONArray(mixer))
        look?.let { put("look", it.name) }
        put("lookStrength", lookStrength)
        put("frame", JSONObject().apply {
            put("box", JSONArray(listOf(frame.left, frame.top, frame.right, frame.bottom).map { it.toDouble() }))
            put("turns", frame.quarterTurns); put("mirrored", frame.mirrored); put("angle", frame.angle.toDouble()); put("ratio", frame.ratio.name)
        })
        put("spots", JSONArray(spots.map { s -> JSONArray(listOf(s.x, s.y, s.radius, s.fromX, s.fromY).map { it.toDouble() }) }))
    }.toString()

    companion object {
        const val SLOTS = 59
        private const val MIXER_SLOT = 28
        private const val FRAME_SLOT = 52
        private const val GUIDE_SLOT = 58
        val MIXER_COLOURS = listOf("Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Pink")

        fun fromJson(text: String): Edit = runCatching {
            val o = JSONObject(text)
            val t = o.getJSONObject("tools")
            val f = o.getJSONObject("frame")
            val box = f.getJSONArray("box")
            fun JSONArray.f(i: Int) = getDouble(i).toFloat()
            Edit(
                tools = Tool.entries.filter { t.has(it.name) }.associateWith { t.getInt(it.name) },
                mixer = o.getJSONArray("mixer").let { m -> List(24) { m.getInt(it) } },
                look = Look.entries.firstOrNull { it.name == o.optString("look") },
                lookStrength = o.getInt("lookStrength"),
                frame = Frame(
                    box.f(0), box.f(1), box.f(2), box.f(3), f.getInt("turns"), f.getBoolean("mirrored"),
                    f.getDouble("angle").toFloat(), Ratio.valueOf(f.getString("ratio")),
                ),
                spots = o.getJSONArray("spots").let { a ->
                    List(a.length()) { i -> a.getJSONArray(i).let { Spot(it.f(0), it.f(1), it.f(2), it.f(3), it.f(4)) } }
                },
            )
        }.getOrDefault(Edit())
    }
}
