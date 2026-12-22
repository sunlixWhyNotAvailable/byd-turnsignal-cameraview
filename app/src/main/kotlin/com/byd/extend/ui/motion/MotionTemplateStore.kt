package com.byd.extend.ui.motion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.byd.extend.R
import com.byd.extend.remote.CameraViewingDiagnostics
import com.byd.extend.OptionalFonts
import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal class MotionTemplateStore(private val context: Context, forTablet: Boolean = false) {
    val preferences = context.getSharedPreferences(if (forTablet) "tablet_access" else "motion_screen", Context.MODE_PRIVATE)
    private val images = File(context.filesDir, if (forTablet) "tablet_backgrounds" else "motion_backgrounds").apply { mkdirs() }
    private var previewBackground: String? = null
    private var previewImage: Bitmap? = null
    private val fontResolver = OptionalFonts(context)
    fun font(index: Int, style: Int = Typeface.NORMAL): Typeface = fontResolver.get(index, style)

    private var loaded: String? = null
    private var writable = false

    fun read(): MotionTemplates = try {
        loaded = preferences.getString("templates", null)
        MotionTemplateCodec.read(loaded, ::report).also { writable = !it.readOnly }
    } catch (error: Exception) {
        writable = false
        report("read_library", error)
        MotionTemplates(readOnly = true)
    }

    fun write(state: MotionTemplates) {
        check(writable && loaded == preferences.getString("templates", null)) { "Library changed or unreadable" }
        val json = MotionTemplateCodec.write(state, loaded)
        val committed = preferences.edit().putString("templates", json).commit()
        // A failed commit can still change the in-process preference. Permit a retry of this draft.
        if (committed || preferences.getString("templates", null) == json) loaded = json
        check(committed) { "Template preference commit failed" }
    }

    fun report(stage: String, failure: Exception) {
        val diagnostic = if (stage == "save_library" && failure is IllegalStateException)
            CameraViewingDiagnostics.describe(failure) else CameraViewingDiagnostics.describePrivateDocument(failure)
        com.byd.extend.CameraHelperService.logTemplateError(context, stage, diagnostic)
    }

    class ImageTooLarge : java.io.IOException("Image exceeds 32 MiB")
    class ImageDecodeFailure(cause: Exception) : java.io.IOException("Invalid or unsupported image", cause)

    fun import(uri: Uri): String {
        val file = File(images, UUID.randomUUID().toString() + ".image")
        try {
            (context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Image stream unavailable")).use { input -> file.outputStream().use { output ->
                val buffer = ByteArray(16384)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 32L * 1024 * 1024) throw ImageTooLarge()
                    output.write(buffer, 0, count)
                }
            } }
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, bounds)
                require(bounds.outWidth > 0 && bounds.outHeight > 0 &&
                    bounds.outMimeType in setOf("image/png", "image/jpeg", "image/webp"))
                requireNotNull(bitmap(file.name)).recycle()
            } catch (error: Exception) {
                throw ImageDecodeFailure(error)
            }
            return file.name
        } catch (failure: Exception) {
            if (file.exists() && !file.delete()) failure.addSuppressed(java.io.IOException("Import cleanup failed"))
            throw failure
        }
    }

    fun bitmap(background: String): Bitmap? {
        val resource = when (background) {
            "lens" -> R.drawable.motion_tesla_lens
            "iris" -> R.drawable.motion_tesla_iris
            "owl" -> R.drawable.motion_tesla_owl
            else -> null
        }
        if (resource != null) return BitmapFactory.decodeResource(context.resources, resource)
        if (!background.matches(Regex("[a-f0-9-]+\\.image"))) return null
        val file = File(images, background)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(file.path, options)
    }

    @Synchronized
    fun previewBitmap(background: String): Bitmap? {
        if (previewBackground != background || previewImage == null) {
            previewImage = bitmap(background)?.also { it.prepareToDraw() }
            previewBackground = background
        }
        return previewImage
    }

    fun discardUnused(background: String, state: MotionTemplates) {
        if (writable && !state.readOnly && background.matches(Regex("[a-f0-9-]+\\.image")) && state.saved.none { it.background == background }) {
            File(images, background).delete()
        }
    }
}

internal object MotionTemplateCodec {
    fun read(raw: String?, report: (String, Exception) -> Unit): MotionTemplates {
        if (raw == null) return MotionTemplates()
        val recovered = mutableListOf<MotionTemplate>()
        var damaged = false
        return try {
            val root = JSONObject(raw)
            val rows = root.getJSONArray("saved")
            for (i in 0 until rows.length()) {
                try {
                    val template = decode(rows.getJSONObject(i))
                    require(template.id.isNotBlank() && !template.isBase && recovered.none { it.id == template.id })
                    recovered.add(template)
                } catch (error: Exception) {
                    damaged = true
                    report("decode_row_$i", error)
                }
            }
            MotionTemplates(recovered, root.getString("active"), damaged)
        } catch (error: Exception) {
            report("decode_library", error)
            MotionTemplates(recovered, readOnly = true)
        }
    }

    fun write(state: MotionTemplates, original: String?): String {
        check(!state.readOnly) { "Cannot replace an unreadable Motion library" }
        val root = original?.let(::JSONObject) ?: JSONObject()
        val oldRows = root.optJSONArray("saved")
        val saved = JSONArray()
        for (template in state.saved) {
            val next = encode(template)
            val previous = oldRows?.byId(template.id)
            if (previous != null) {
                val texts = next.getJSONArray("texts")
                for (i in 0 until texts.length()) {
                    val text = texts.getJSONObject(i)
                    text.keepUnknown(previous.getJSONArray("texts").byId(text.getString("id")))
                }
                next.keepUnknown(previous)
            }
            saved.put(next)
        }
        return root.put("active", state.activeId).put("saved", saved).toString()
    }

    private fun JSONArray.byId(id: String): JSONObject? =
        (0 until length()).firstOrNull { getJSONObject(it).getString("id") == id }?.let { getJSONObject(it) }

    private fun JSONObject.keepUnknown(previous: JSONObject?) {
        previous?.keys()?.forEach { if (!has(it)) put(it, previous.get(it)) }
    }

    private fun encode(template: MotionTemplate) = JSONObject().put("id", template.id).put("name", template.name)
        .put("background", template.background).put("fill", template.fill)
        .put("texts", JSONArray(template.texts.map { t -> JSONObject()
            .put("id", t.id).put("default", t.defaultCaption).put("text", t.text)
            .put("x", t.x).put("y", t.y).put("width", t.width).put("size", t.size).put("color", t.color)
            .put("font", t.font).put("bold", t.bold).put("italic", t.italic)
            .put("alignment", t.alignment).put("effect", t.effect) }))

    private fun decode(json: JSONObject): MotionTemplate {
        val blocks = json.getJSONArray("texts")
        return MotionTemplate(json.getString("id"), json.getString("name"), json.getString("background"),
            json.getBoolean("fill"), (0 until blocks.length()).map { i ->
                val t = blocks.getJSONObject(i)
                MotionText(t.getString("id"), t.getInt("default").coerceIn(0, 2), t.getString("text"),
                    t.getDouble("x").toFloat().coerceIn(0f, 1f), t.getDouble("y").toFloat().coerceIn(0f, 1f),
                    t.getDouble("width").toFloat().coerceIn(.2f, 1f), t.getInt("size").coerceIn(16, 96),
                    t.getInt("color"), t.getInt("font").coerceIn(0, 7), t.getBoolean("bold"), t.getBoolean("italic"),
                    t.getInt("alignment").coerceIn(0, 3), t.getInt("effect").coerceIn(0, 2)).let { it.placed(it.x, it.y) }
            })
    }
}
