package com.byd.extend

internal enum class RecordingWidgetMode(val stored: Int, val title: Int) {
    Off(0, R.string.motion_record_mode_off),
    Once(1, R.string.motion_record_mode_once),
    Always(2, R.string.motion_record_mode_always);

    companion object {
        fun read(value: Int?): RecordingWidgetMode =
            entries.firstOrNull { it.stored == value }
                ?: Off
    }
}

/** The fractions locate the circle, never the expanded menu. */
internal data class MotionRecordingWidgetSettings(
    val enabled: Boolean = false,
    val hidden: Boolean = false,
    val size: Int = 32,
    val transparency: Int = 40,
    val background: Int = 0xFF253548.toInt(),
    val alwaysColor: Int = 0xFFED4141.toInt(),
    val onceColor: Int = 0xFFF2B544.toInt(),
    val borderWidth: Int = 3,
    val borderColor: Int = 0xFFFFFFFF.toInt(),
    val x: Float = .025f,
    val y: Float = .12f,
) {
    fun normalized() = copy(size = size.coerceIn(24, 160), transparency = transparency.coerceIn(0, 100),
        borderWidth = borderWidth.coerceIn(0, 16),
        x = if (x.isFinite()) x.coerceIn(0f, 1f) else .025f,
        y = if (y.isFinite()) y.coerceIn(0f, 1f) else .12f)

    fun drag(dx: Float, dy: Float, width: Float, height: Float) = copy(
        x = if (width > 0) (x + dx / width).coerceIn(0f, 1f) else 0f,
        y = if (height > 0) (y + dy / height).coerceIn(0f, 1f) else 0f)

    fun color(mode: RecordingWidgetMode): Int? = when (mode) {
        RecordingWidgetMode.Off -> null
        RecordingWidgetMode.Once -> onceColor
        RecordingWidgetMode.Always -> alwaysColor
    }

    fun encode(): Map<String, Any> = normalized().let {
        mapOf("record_widget_enabled" to it.enabled, "record_widget_hidden" to it.hidden,
            "record_widget_size" to it.size, "record_widget_transparency" to it.transparency,
            "record_widget_background" to it.background, "record_widget_always" to it.alwaysColor,
            "record_widget_once" to it.onceColor, "record_widget_border_width" to it.borderWidth,
            "record_widget_border_color" to it.borderColor, "record_widget_x" to it.x, "record_widget_y" to it.y)
    }

    companion object {
        fun read(values: Map<String, *>): MotionRecordingWidgetSettings {
            val defaults = MotionRecordingWidgetSettings()
            return defaults.copy(enabled = values["record_widget_enabled"] as? Boolean ?: defaults.enabled,
                hidden = values["record_widget_hidden"] as? Boolean ?: defaults.hidden,
                size = values["record_widget_size"] as? Int ?: defaults.size,
                transparency = values["record_widget_transparency"] as? Int ?: defaults.transparency,
                background = values["record_widget_background"] as? Int ?: defaults.background,
                alwaysColor = values["record_widget_always"] as? Int ?: defaults.alwaysColor,
                onceColor = values["record_widget_once"] as? Int ?: defaults.onceColor,
                borderWidth = values["record_widget_border_width"] as? Int ?: defaults.borderWidth,
                borderColor = values["record_widget_border_color"] as? Int ?: defaults.borderColor,
                x = values["record_widget_x"] as? Float ?: defaults.x,
                y = values["record_widget_y"] as? Float ?: defaults.y).normalized()
        }
    }
}

internal data class MotionRecordingWidgetLayout(val anchorX: Float, val anchorY: Float, val anchorSize: Float,
    val labelX: Float, val labelWidth: Float,
    val menuX: Float, val menuY: Float, val menuWidth: Float, val menuHeight: Float,
    val labelsFirst: Boolean, val upward: Boolean,
    val currentY: Float, val currentHeight: Float, val rowHeight: Float, val contentInset: Float) {
    private val rowStep get() = maxOf(rowHeight, (currentHeight + rowHeight) / 2)
    fun alternativeY(index: Int) = currentY + currentHeight / 2 - rowHeight / 2 +
        if (upward) -(2 - index) * rowStep else (index + 1) * rowStep
}

internal fun motionRecordingAlternatives(current: RecordingWidgetMode) = RecordingWidgetMode.entries.filter { it != current }

internal data class MotionRecordingFlowBounds(val left: Float, val top: Float,
    val right: Float, val bottom: Float, val radius: Float)

internal fun motionRecordingFlowBounds(layout: MotionRecordingWidgetLayout, progress: Float): MotionRecordingFlowBounds {
    val p = progress.coerceIn(0f, 1f)
    fun interpolate(from: Float, to: Float) = from + (to - from) * p
    return MotionRecordingFlowBounds(interpolate(layout.anchorX, layout.menuX),
        interpolate(layout.anchorY, layout.menuY),
        interpolate(layout.anchorX + layout.anchorSize, layout.menuX + layout.menuWidth),
        interpolate(layout.anchorY + layout.anchorSize, layout.menuY + layout.menuHeight),
        interpolate(layout.anchorSize / 2, minOf(12f, layout.anchorSize / 2)))
}

internal fun motionRecordingWidgetLayout(settings: MotionRecordingWidgetSettings,
    width: Float, height: Float, textWidth: Float = 0f, textHeight: Float = 0f): MotionRecordingWidgetLayout {
    val safe = settings.normalized()
    val size = minOf(safe.size.toFloat(), width, height).coerceAtLeast(1f)
    val border = minOf(safe.borderWidth.toFloat(), size * .375f)
    val inset = minOf(8f + border, (width - size).coerceAtLeast(0f) / 2)
    val currentHeight = maxOf(size, textHeight + 8f).coerceAtMost(height)
    val verticalInset = minOf(2f + border, (height - currentHeight).coerceAtLeast(0f) / 2)
    val verticalMargin = verticalInset + (currentHeight - size) / 2
    val x = (safe.x * (width - size)).coerceIn(inset, width - size - inset)
    val y = (safe.y * (height - size)).coerceIn(verticalMargin, height - size - verticalMargin)
    val labelsFirst = x + size / 2 > width / 2
    val rowHeight = maxOf(48f, textHeight + 8f)
    val currentY = y + (size - currentHeight) / 2
    val below = (height - currentY - currentHeight - verticalInset).coerceAtLeast(0f)
    val above = (currentY - verticalInset).coerceAtLeast(0f)
    val rowStep = maxOf(rowHeight, (currentHeight + rowHeight) / 2)
    val requiredSpace = rowStep * 2 + (rowHeight - currentHeight) / 2
    val upward = below < requiredSpace && above > below
    val available = if (upward) above else below
    // Fit equally spaced row centres without moving the anchor or overlapping its row.
    val actualRowHeight = minOf(rowHeight, (available + currentHeight / 2) / 2.5f,
        (available - currentHeight / 2) / 1.5f).coerceAtLeast(0f)
    val actualStep = maxOf(actualRowHeight, (currentHeight + actualRowHeight) / 2)
    val extent = actualStep * 2 + (actualRowHeight - currentHeight) / 2
    val firstY = if (upward) currentY - extent else currentY
    val lastY = if (upward) currentY + currentHeight else currentY + currentHeight + extent
    val panelY = (firstY - verticalInset).coerceAtLeast(0f)
    val panelBottom = (lastY + verticalInset).coerceAtMost(height)
    val gap = 8f
    val labelStart = if (labelsFirst) (x - gap - textWidth).coerceAtLeast(inset) else x + size + gap
    val labelEnd = if (labelsFirst) x - gap else (labelStart + textWidth).coerceAtMost(width - inset)
    val labelWidth = (labelEnd - labelStart).coerceAtLeast(0f)
    val panelX = (minOf(x, labelStart) - inset).coerceAtLeast(0f)
    val panelRight = (maxOf(x + size, labelStart + labelWidth) + inset).coerceAtMost(width)
    return MotionRecordingWidgetLayout(x, y, size,
        labelStart, labelWidth, panelX, panelY, panelRight - panelX, panelBottom - panelY,
        labelsFirst, upward, currentY, currentHeight, actualRowHeight, inset)
}
