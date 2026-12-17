package com.byd.extend

import com.byd.extend.sr.SrWire
import org.json.JSONObject

enum class SrTheme(val label: Int) {
    Automatic(R.string.distance_sr_auto),
    Morning(R.string.distance_sr_morning),
    Day(R.string.distance_sr_day),
    Dusk(R.string.distance_sr_dusk),
    Night(R.string.distance_sr_night),
}

enum class SrBackground(val label: Int) {
    Dark(R.string.distance_sr_background_dark),
    Light(R.string.distance_sr_background_light),
}

enum class SrPaint(val label: Int) {
    White(R.string.distance_car_color_white),
    Beige(R.string.distance_car_color_beige),
    StoneGrey(R.string.distance_car_color_stone_grey),
    BlueGrey(R.string.distance_car_color_blue_grey),
    Black(R.string.distance_car_color_black),
    Purple(R.string.distance_car_color_purple),
    Original(R.string.distance_sr_original),
}

enum class SrCar(val paints: List<SrPaint>) {
    UKED(listOf(SrPaint.White, SrPaint.Beige, SrPaint.BlueGrey, SrPaint.Black, SrPaint.Purple, SrPaint.Original)),
    UKE(UKED.paints),
    SK24(listOf(SrPaint.White, SrPaint.StoneGrey, SrPaint.BlueGrey, SrPaint.Black, SrPaint.Original));

    fun supportedPaint(value: SrPaint?) = value?.takeIf { it in paints } ?: SrPaint.White
}

data class SrSceneSettings(
    val model: SrCar = SrCar.UKED,
    val paint: SrPaint = SrPaint.White,
    val width: Int = 40, val height: Int = 45,
    val zoom: Int = 140, val panX: Int = 0, val panY: Int = -30,
    val offset: Int = 0, val strokeDp: Int = 18,
    val theme: SrTheme = SrTheme.Automatic,
    val background: SrBackground = SrBackground.Dark,
) {
    fun withModel(car: SrCar) = copy(model = car, paint = car.supportedPaint(paint))
    val verticalPan get() = -panY
    fun withVerticalPan(value: Int) = copy(panY = -value)

    // PARK only detaches the Surface. A renderer that entered driving mode has no known
    // inverse command; only a fresh private engine can restore the unset OEM status.
    internal fun restartReasonFrom(previous: SrSceneSettings?): String? = when {
        previous == null -> "cold"
        model != previous.model -> "model"
        paint != previous.paint -> "paint"
        previous.background == SrBackground.Light && background == SrBackground.Dark -> "restore_unset_status"
        else -> null
    }

    internal fun viewportRequest(w: Int, h: Int) = SrWire.Viewport(w, h, width, height, zoom, panX, panY)

    internal fun projectionDiffers(other: SrSceneSettings) =
        width != other.width || height != other.height || zoom != other.zoom ||
            panX != other.panX || panY != other.panY

    /** The editor uses the full frame. The floating window already has the cropped dimensions. */
    internal fun viewport(w: Float, h: Float, editing: Boolean): DistanceWidgetFrame {
        val fullW = if (editing) w else w * 100f / width
        val fullH = if (editing) h else h * 100f / height
        val image = scene(fullW, fullH)
        if (editing) return image
        val bounds = crop(fullW, fullH)
        return image.copy(x = image.x - bounds.x, y = image.y - bounds.y)
    }

    // Clip the fixed scene AFTER zoom and pan. Changing either edge must not move the car.
    fun crop(viewWidth: Float, viewHeight: Float): DistanceWidgetFrame {
        val w = viewWidth * width / 100f
        val h = viewHeight * height / 100f
        return DistanceWidgetFrame((viewWidth - w) / 2f, (viewHeight - h) / 2f, w, h)
    }

    fun scene(viewWidth: Float, viewHeight: Float): DistanceWidgetFrame {
        val w = viewWidth * zoom / 100f
        val h = viewHeight * zoom / 100f
        return DistanceWidgetFrame((viewWidth - w) / 2f + viewWidth * panX / 200f,
            (viewHeight - h) / 2f + viewHeight * panY / 200f, w, h)
    }

    fun encode() = JSONObject().put("model", model.name).put("paint", paint.name)
        .put("width", width).put("height", height).put("zoom", zoom)
        .put("panX", panX).put("panY", panY).put("offset", offset).put("strokeDp", strokeDp)
        .put("theme", theme.name).put("background", background.name)

    companion object {
        const val ASPECT = 1920f / 1080f
        val STROKE_DP = 1..SrWire.MAX_STROKE_DP
        fun decode(data: JSONObject): SrSceneSettings {
            // Missing fields in a saved scene retain the original full-frame projection.
            val defaults = SrSceneSettings(width = 100, height = 100, zoom = 100, panY = 0,
                offset = 30, strokeDp = 3)
            val model = SrCar.entries.firstOrNull { it.name == data.optString("model") } ?: defaults.model
            val paint = if (data.has("paint")) SrPaint.entries.firstOrNull { it.name == data.optString("paint") }
                else if (data.optBoolean("white", true)) SrPaint.White else SrPaint.Original
            return SrSceneSettings(
                model = model,
                paint = model.supportedPaint(paint),
                width = data.optInt("width", defaults.width).coerceIn(1, 100),
                height = data.optInt("height", defaults.height).coerceIn(1, 100),
                zoom = data.optInt("zoom", defaults.zoom).coerceIn(20, 200),
                panX = data.optInt("panX", defaults.panX).coerceIn(-100, 100),
                panY = data.optInt("panY", defaults.panY).coerceIn(-100, 100),
                offset = data.optInt("offset", defaults.offset).coerceIn(0, 100),
                strokeDp = data.optInt("strokeDp", defaults.strokeDp).coerceIn(STROKE_DP),
                theme = SrTheme.entries.firstOrNull { it.name == data.optString("theme") } ?: defaults.theme,
                background = SrBackground.entries.firstOrNull { it.name == data.optString("background") }
                    ?: defaults.background)
        }
    }
}
