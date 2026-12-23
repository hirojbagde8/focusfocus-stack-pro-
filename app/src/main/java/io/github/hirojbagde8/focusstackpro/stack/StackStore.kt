package io.github.hirojbagde8.focusstackpro.stack

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One bracket on disk: its frames, how they were taken, and the latest result. */
data class Stack(
    val dir: File,
    val createdAt: Long,
    val imported: Boolean,
    val notes: String,
    val frames: List<File>,
) {
    val id: String get() = dir.name
    /** The merged picture before any editing. */
    val result: File get() = File(dir, "result.jpg")
    val edited: File get() = File(dir, "edited.jpg")
    val editFile: File get() = File(dir, "edit.json")
    val depth: File get() = File(dir, "depth.png")
    /** The picture to show and share: the edited one if there is one. */
    val picture: File get() = if (edited.exists()) edited else result
    val megabytes: Long get() = dir.listFiles().orEmpty().sumOf { it.length() } / 1_000_000
    val title: String get() = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(createdAt))
}

class StackStore(private val context: Context) {
    private val root = File(context.filesDir, "stacks").apply { mkdirs() }

    /** Creates an empty stack directory. It shows up in [list] once [finish] has run. */
    fun begin(): File {
        val base = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var dir = File(root, base)
        var k = 2
        while (dir.exists()) dir = File(root, "${base}_${k++}")
        dir.mkdirs()
        return dir
    }

    fun frameFile(dir: File, index: Int, extension: String = "jpg") =
        File(dir, String.format(Locale.US, "frame_%03d.%s", index + 1, extension))

    fun finish(dir: File, imported: Boolean, notes: String): Stack {
        val json = JSONObject()
            .put("createdAt", System.currentTimeMillis())
            .put("imported", imported)
            .put("notes", notes)
        File(dir, META).writeText(json.toString())
        return requireNotNull(read(dir))
    }

    fun list(): List<Stack> =
        root.listFiles().orEmpty().mapNotNull(::read).sortedByDescending { it.createdAt }

    fun find(id: String): Stack? = read(File(root, id))

    fun delete(stack: Stack) {
        stack.dir.deleteRecursively()
    }

    /** Removes brackets that were interrupted before they were complete. */
    fun removeUnfinished() {
        root.listFiles().orEmpty().filter { !File(it, META).exists() }.forEach { it.deleteRecursively() }
    }

    private fun read(dir: File): Stack? {
        val meta = File(dir, META)
        if (!meta.exists()) return null
        val json = runCatching { JSONObject(meta.readText()) }.getOrNull() ?: return null
        val frames = dir.listFiles().orEmpty().filter { it.name.startsWith("frame_") }.sortedBy { it.name }
        return Stack(dir, json.optLong("createdAt"), json.optBoolean("imported"), json.optString("notes"), frames)
    }

    /** A stack made from pictures, and how many of them did not match the rest in size. */
    class Imported(val stack: Stack, val skipped: Int)

    /** Copies pictures into a new stack, in the order they were taken. */
    suspend fun import(uris: List<Uri>, onProgress: (Int) -> Unit): Imported = withContext(Dispatchers.IO) {
        val dir = begin()
        try {
            val copied = uris.mapIndexedNotNull { i, uri ->
                val file = File(dir, "import_$i")
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "One of the pictures could not be opened" }
                    file.outputStream().use { input.copyTo(it) }
                }
                onProgress(i + 1)
                describe(file)
            }
            // Keep the most common size; a picture turned the other way is brought upright with the rest.
            val upright = copied.map { if (it.rotation % 180 == 0) it.width to it.height else it.height to it.width }
            val common = upright.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            val chosen = copied.filterIndexed { i, _ -> upright[i] == common }
            require(chosen.size >= 2) { "Pick at least two pictures of the same size and orientation" }
            if (chosen.any { it.width != chosen[0].width || it.rotation != chosen[0].rotation }) {
                chosen.filter { it.rotation != 0 }.forEach(::makeUpright)
            }
            val times = chosen.map { takenAt(it.file) }
            val order = if (times.all { it != null } && times.toSet().size > 1) chosen.indices.sortedBy { times[it] }
            else chosen.indices.toList()
            order.forEachIndexed { position, source ->
                val extension = describe(chosen[source].file)?.type?.substringAfter('/')?.replace("jpeg", "jpg") ?: "jpg"
                check(chosen[source].file.renameTo(frameFile(dir, position, extension)))
            }
            dir.listFiles().orEmpty().filter { it.name.startsWith("import_") }.forEach { it.delete() }
            Imported(finish(dir, imported = true, notes = "${chosen.size} pictures"), uris.size - chosen.size)
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    private class Picture(val file: File, val width: Int, val height: Int, val rotation: Int, val type: String?)

    private fun describe(file: File): Picture? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        return if (o.outWidth <= 0) null
        else Picture(file, o.outWidth, o.outHeight, StackEngine.rotationOf(file, o.outMimeType), o.outMimeType)
    }

    private fun makeUpright(picture: Picture) {
        val source = checkNotNull(BitmapFactory.decodeFile(picture.file.path)) { "One of the pictures could not be read" }
        val turned = Bitmap.createBitmap(
            source, 0, 0, source.width, source.height, Matrix().apply { postRotate(picture.rotation.toFloat()) }, true,
        )
        val exif = runCatching { ExifInterface(picture.file) }.getOrNull()
        val kept = KEPT_TAGS.mapNotNull { tag -> exif?.getAttribute(tag)?.let { tag to it } }
        picture.file.outputStream().use { turned.compress(Bitmap.CompressFormat.JPEG, 100, it) }
        source.recycle()
        turned.recycle()
        ExifInterface(picture.file).apply {
            kept.forEach { (tag, value) -> setAttribute(tag, value) }
            saveAttributes()
        }
    }

    /** Pictures other apps have added to the camera folder since [since], oldest first. */
    suspend fun newPhotos(since: Long): List<Uri> = withContext(Dispatchers.IO) {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val columns = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.RELATIVE_PATH)
        context.contentResolver.query(
            collection, columns, "${MediaStore.Images.Media.DATE_ADDED} >= ?", arrayOf("${since / 1000}"),
            "${MediaStore.Images.Media.DATE_ADDED} ASC, ${MediaStore.Images.Media._ID} ASC",
        )?.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    if (rows.getString(1).orEmpty().startsWith("${Environment.DIRECTORY_DCIM}/")) {
                        add(ContentUris.withAppendedId(collection, rows.getLong(0)))
                    }
                }
            }
        }.orEmpty()
    }

    private fun takenAt(file: File): String? = runCatching {
        val exif = ExifInterface(file)
        val time = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
        val fraction = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL).orEmpty()
        time?.let { "$it.${fraction.padEnd(6, '0')}" }
    }.getOrNull()

    suspend fun saveResult(stack: Stack, bitmap: Bitmap) = saveJpeg(stack, bitmap, stack.result)

    /** Stores an edited picture with its settings, or removes both when [settings] is null. */
    suspend fun saveEdited(stack: Stack, bitmap: Bitmap?, settings: String?) {
        if (bitmap == null || settings == null) {
            withContext(Dispatchers.IO) { stack.edited.delete(); stack.editFile.delete() }
        } else {
            saveJpeg(stack, bitmap, stack.edited)
            withContext(Dispatchers.IO) { stack.editFile.writeText(settings) }
        }
    }

    suspend fun saveDepth(stack: Stack, grey: Bitmap) = withContext(Dispatchers.IO) {
        stack.depth.outputStream().use { grey.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private suspend fun saveJpeg(stack: Stack, bitmap: Bitmap, target: File) = withContext(Dispatchers.IO) {
        val temp = File(stack.dir, "${target.name}.tmp")
        temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it) }
        copyExif(stack, temp)
        temp.renameTo(target)
    }

    private fun copyExif(stack: Stack, target: File) = runCatching {
        val from = ExifInterface(stack.frames[stack.frames.size / 2])
        val to = ExifInterface(target)
        for (tag in KEPT_TAGS) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
        to.setAttribute(ExifInterface.TAG_SOFTWARE, "Focus Stack Pro")
        to.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "Focus stack of ${stack.frames.size} frames")
        to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        to.saveAttributes()
    }

    /** Puts a finished picture in the phone's gallery and returns its address there. */
    suspend fun exportJpeg(stack: Stack): Uri = export("stack_${stack.id}.jpg", "image/jpeg") { out ->
        stack.picture.inputStream().use { it.copyTo(out) }
    }

    suspend fun exportPng(stack: Stack, bitmap: Bitmap): Uri = export("stack_${stack.id}.png", "image/png") { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }

    suspend fun exportFrames(stack: Stack, onProgress: (Int) -> Unit) {
        stack.frames.forEachIndexed { i, frame ->
            val type = if (frame.extension == "jpg") "image/jpeg" else "image/${frame.extension}"
            export("${stack.id}_${frame.name}", type, "/${stack.id}") { out -> frame.inputStream().use { it.copyTo(out) } }
            onProgress(i + 1)
        }
    }

    private suspend fun export(
        name: String,
        type: String,
        folder: String = "",
        write: (java.io.OutputStream) -> Unit,
    ): Uri = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, type)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Focus Stack Pro$folder")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = checkNotNull(resolver.insert(collection, values)) { "The gallery refused the picture" }
        try {
            checkNotNull(resolver.openOutputStream(uri)).use(write)
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    private companion object {
        const val META = "stack.json"
        val KEPT_TAGS = listOf(
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_LENS_MODEL,
        )
    }
}
