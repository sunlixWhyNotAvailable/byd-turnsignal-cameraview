package com.byd.extend

import org.json.JSONArray
import org.json.JSONObject

data class DistanceZone(val id: Int, val endCm: Int, val color: Int)

enum class DistanceDisplayFormat { Always, Obstacles }

data class DistanceWidgetFrame(val x: Float, val y: Float, val width: Float, val height: Float)

data class DistanceWidgetProfile(
    val sizePercent: Int = 100,
    val transparency: Int = 0,
    val borderDp: Int = 2,
    val borderColor: Int = 0xFFF2C34E.toInt(),
    val x: Float = 50f,
    val y: Float = 50f,
    val backgroundPercent: Int = 100,
    val format: DistanceDisplayFormat = DistanceDisplayFormat.Obstacles,
) {
    fun frame(displayWidth: Float, displayHeight: Float): DistanceWidgetFrame {
        val width = minOf(500f * sizePercent / 100f, displayWidth, displayHeight * 500f / 620f)
        val height = width * 620f / 500f
        return DistanceWidgetFrame((displayWidth - width) * x / 100f,
            (displayHeight - height) * y / 100f, width, height)
    }

    fun backgroundFrame(displayWidth: Float, displayHeight: Float): DistanceWidgetFrame {
        val frame = frame(displayWidth, displayHeight)
        val scale = backgroundPercent / 100f
        return DistanceWidgetFrame(frame.x + frame.width * (1 - scale) / 2,
            frame.y + frame.height * (1 - scale) / 2, frame.width * scale, frame.height * scale)
    }

    fun encode() = JSONObject().put("sizePercent", sizePercent).put("transparency", transparency)
        .put("borderDp", borderDp).put("borderColor", borderColor).put("x", x).put("y", y)
        .put("backgroundPercent", backgroundPercent).put("format", format.name)

    companion object {
        fun decode(data: JSONObject, fallback: DistanceDisplayFormat = DistanceDisplayFormat.Obstacles) = DistanceWidgetProfile(
            data.optInt("sizePercent", 100).coerceIn(20, 100),
            data.optInt("transparency", 0).coerceIn(0, 100),
            data.optInt("borderDp", 2).coerceIn(0, 16),
            data.optInt("borderColor", 0xFFF2C34E.toInt()),
            data.optDouble("x", 50.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 100f) ?: 50f,
            data.optDouble("y", 50.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 100f) ?: 50f,
            data.optInt("backgroundPercent", 100).coerceIn(70, 100),
            DistanceDisplayFormat.entries.firstOrNull { it.name == data.optString("format") } ?: fallback)
    }
}

private fun tabletDefaults(sr: Boolean) = DistanceWidgetProfile(
    sizePercent = 50, transparency = 30, borderColor = 0xFF54D898.toInt(),
    x = if (sr) 1.25f else 0f, y = 56.243168f, backgroundPercent = if (sr) 100 else 80)

private fun clusterDefaults() = DistanceWidgetProfile(
    sizePercent = 75, borderColor = 0xFF54D898.toInt(), x = 50f, y = 65f)

data class DistanceWidgetSettings(
    val enabled: Boolean = false,
    val zones: List<DistanceZone> = listOf(
        DistanceZone(0, 25, 0xFFFF5656.toInt()),
        DistanceZone(1, 50, 0xFFFF982E.toInt()),
        DistanceZone(2, 75, 0xFFF2C34E.toInt()),
        DistanceZone(3, 100, 0xFF54D898.toInt()),
    ),
    val showDistance: Boolean = false,
    val tabletCarModel: String = "uke",
    val tabletCarColor: String = "white",
    val clusterCarModel: String = "uke",
    val clusterCarColor: String = "white",
    val target: DistanceTarget = DistanceTarget.Tablet,
    val tablet: DistanceWidgetProfile = tabletDefaults(sr = false),
    val cluster: DistanceWidgetProfile = clusterDefaults(),
    val tabletSr: Boolean = false,
    val srProfile: DistanceWidgetProfile? = tabletDefaults(sr = true),
    val clusterSr: Boolean = false,
    val clusterSrProfile: DistanceWidgetProfile = clusterDefaults(),
    val tabletScene: SrSceneSettings = SrSceneSettings(),
    val clusterScene: SrSceneSettings = SrSceneSettings(),
    val hiddenByButton: Boolean = false,
    val adasFrontOffsetCm: Int = 0,
    val adasRearOffsetCm: Int = 0,
    val adasLeftOffsetCm: Int = 0,
    val adasRightOffsetCm: Int = 0,
    val holdAfterObstacle: Boolean = true,
    val holdSeconds: Int = 3,
    // Runtime capability only. The two stored display choices survive import on older tablets.
    internal val srAvailable: Boolean = true,
) {
    init {
        AdasDistanceModel.Calibration.validate(adasFrontOffsetCm, adasRearOffsetCm, adasLeftOffsetCm, adasRightOffsetCm)
    }
    val carModel get() = if (target == DistanceTarget.Tablet) tabletCarModel else clusterCarModel
    val carColor get() = if (target == DistanceTarget.Tablet) tabletCarColor else clusterCarColor
    val sr get() = if (target == DistanceTarget.Tablet) tabletScene else clusterScene
    val format get() = profile.format

    fun withScene(value: SrSceneSettings) =
        if (target == DistanceTarget.Tablet) copy(tabletScene = value) else copy(clusterScene = value)

    fun withCar(model: String, color: String) =
        if (target == DistanceTarget.Tablet) copy(tabletCarModel = model, tabletCarColor = color)
        else copy(clusterCarModel = model, clusterCarColor = color)

    val usesSr get() = srAvailable && (if (target == DistanceTarget.Tablet) tabletSr else clusterSr)
    val diagramProfile get() = if (target == DistanceTarget.Tablet) tablet else cluster
    val holdMs get() = if (holdAfterObstacle && format == DistanceDisplayFormat.Obstacles)
        holdSeconds.coerceIn(1, 5) * 1000L else 0L
    val profile get() = when {
        !usesSr -> diagramProfile
        target == DistanceTarget.Cluster -> clusterSrProfile
        else -> srProfile ?: initialSrProfile()
    }

    fun withProfile(value: DistanceWidgetProfile) = when {
        usesSr && target == DistanceTarget.Cluster -> copy(clusterSrProfile = value)
        usesSr -> copy(srProfile = value)
        // Freeze a missing legacy SR profile before the diagram is edited for the first time.
        target == DistanceTarget.Tablet -> copy(tablet = value, srProfile = srProfile ?: initialSrProfile())
        else -> copy(cluster = value)
    }

    fun placement(value: DistanceWidgetProfile, width: Float, height: Float): DistanceWidgetFrame {
        if (!usesSr) return value.frame(width, height)
        val fullWidth = minOf(width, height * SrSceneSettings.ASPECT) * value.sizePercent / 100f
        val crop = sr.crop(fullWidth, fullWidth / SrSceneSettings.ASPECT)
        return crop.copy(x = (width - crop.width) * value.x / 100f, y = (height - crop.height) * value.y / 100f)
    }


    // Older configurations without a tablet SR profile inherited their tablet style on first use.
    private fun initialSrProfile() = tablet.copy(sizePercent = 50, backgroundPercent = 100)

    fun selectSr(value: Boolean) = if (target == DistanceTarget.Cluster) copy(clusterSr = value)
    else copy(tabletSr = value,
        srProfile = srProfile ?: if (value) initialSrProfile() else null)

    fun toggleVisibility() = copy(hiddenByButton = !hiddenByButton)

    // A preset must not enable the integration or undo a user's manual hide.
    fun applyPreset(preset: DistanceWidgetSettings) =
        preset.copy(enabled = enabled, hiddenByButton = hiddenByButton)

    fun visible(vehicleOn: Boolean, streamAvailable: Boolean, distances: List<Double?>): Boolean =
        enabled && !hiddenByButton && vehicleOn && streamAvailable &&
            (format == DistanceDisplayFormat.Always || distances.any { it != null && zoneAt(it) != null })

    fun zoneAt(distanceCm: Double): DistanceZone? =
        if (!distanceCm.isFinite() || distanceCm < 0) null else zones.firstOrNull { distanceCm <= it.endCm }

    fun withBoundary(id: Int, endCm: Int): DistanceWidgetSettings {
        val index = zones.indexOfFirst { it.id == id }
        require(index >= 0)
        val lower = if (index == 0) 0 else zones[index - 1].endCm
        val upper = zones.getOrNull(index + 1)?.endCm ?: 10000
        require(endCm > lower && endCm < upper)
        return copy(zones = zones.map { if (it.id == id) it.copy(endCm = endCm) else it })
    }

    fun addZone(endCm: Int, color: Int): DistanceWidgetSettings {
        require(endCm in 1..9999 && zones.none { it.endCm == endCm })
        val id = (zones.maxOfOrNull { it.id } ?: 3) + 1
        return copy(zones = (zones + DistanceZone(id, endCm, color)).sortedBy { it.endCm })
    }

    fun removeZone(id: Int): DistanceWidgetSettings {
        require(id >= 4)
        return copy(zones = zones.filterNot { it.id == id })
    }

    fun encode(): String = JSONObject().apply {
        put("enabled", enabled)
        put("showDistance", showDistance)
        put("carModel", tabletCarModel)
        put("carColor", tabletCarColor)
        put("clusterCarModel", clusterCarModel)
        put("clusterCarColor", clusterCarColor)
        put("target", target.name)
        put("format", format.name)
        put("holdAfterObstacle", holdAfterObstacle)
        put("holdSeconds", holdSeconds)
        put("tablet", tablet.encode())
        put("cluster", cluster.encode())
        put("tabletSr", tabletSr)
        srProfile?.let { put("srProfile", it.encode()) }
        put("clusterSr", clusterSr)
        put("clusterSrProfile", clusterSrProfile.encode())
        put("sr", tabletScene.encode())
        put("clusterScene", clusterScene.encode())
        put("hiddenByButton", hiddenByButton)
        put("adasFrontOffsetCm", adasFrontOffsetCm)
        put("adasRearOffsetCm", adasRearOffsetCm)
        put("adasLeftOffsetCm", adasLeftOffsetCm)
        put("adasRightOffsetCm", adasRightOffsetCm)
        put("zones", JSONArray().apply {
            zones.forEach { zone -> put(JSONObject().apply {
                put("id", zone.id); put("endCm", zone.endCm); put("color", zone.color)
            }) }
        })
    }.toString()

    companion object {
        fun decode(json: String): DistanceWidgetSettings {
            val data = JSONObject(json)
            val rows = data.getJSONArray("zones")
            val zones = List(rows.length()) { index -> rows.getJSONObject(index).let {
                DistanceZone(it.getInt("id"), it.getInt("endCm"), it.getInt("color"))
            } }.sortedBy { it.endCm }
            require(zones.map { it.id }.distinct().size == zones.size && zones.all { it.id >= 0 })
            require((0..3).all { id -> zones.any { it.id == id } })
            require(zones.all { it.endCm in 1..9999 } && zones.zipWithNext().all { (a, b) -> a.endCm < b.endCm })
            val car = DistanceCarCatalog.resolve(data.optString("carModel", "uke"), data.optString("carColor", "white"))
            val clusterCar = DistanceCarCatalog.resolve(data.optString("clusterCarModel", car.model),
                data.optString("clusterCarColor", car.color))
            // Old files shared the diagram car, scene and visibility format across displays.
            val sharedFormat = DistanceDisplayFormat.entries.firstOrNull { it.name == data.optString("format") }
                ?: DistanceDisplayFormat.Obstacles
            fun profile(key: String) = data.optJSONObject(key)?.let { DistanceWidgetProfile.decode(it, sharedFormat) }
            val scene = data.optJSONObject("sr")?.let(SrSceneSettings::decode) ?: SrSceneSettings.decode(JSONObject())
            val legacy = DistanceWidgetProfile.decode(data)
            // Older files may still carry keyCode/press: the button belongs to CameraButtonBindings.
            return DistanceWidgetSettings(enabled = data.getBoolean("enabled"), zones = zones,
                showDistance = data.optBoolean("showDistance", true),
                tabletCarModel = car.model, tabletCarColor = car.color,
                clusterCarModel = clusterCar.model, clusterCarColor = clusterCar.color,
                target = DistanceTarget.entries.firstOrNull { it.name == data.optString("target") } ?: DistanceTarget.Tablet,
                holdAfterObstacle = data.optBoolean("holdAfterObstacle", false),
                holdSeconds = data.optInt("holdSeconds", 3).coerceIn(1, 5),
                tablet = profile("tablet") ?: legacy,
                cluster = profile("cluster") ?: legacy,
                tabletSr = data.optBoolean("tabletSr", false),
                srProfile = profile("srProfile"),
                clusterSr = data.optBoolean("clusterSr", false),
                clusterSrProfile = profile("clusterSrProfile")
                    ?: clusterDefaults().copy(format = sharedFormat),
                tabletScene = scene,
                clusterScene = data.optJSONObject("clusterScene")?.let(SrSceneSettings::decode) ?: scene,
                hiddenByButton = data.optBoolean("hiddenByButton", false),
                adasFrontOffsetCm = calibrationInt(data, "adasFrontOffsetCm"),
                adasRearOffsetCm = calibrationInt(data, "adasRearOffsetCm"),
                adasLeftOffsetCm = calibrationInt(data, "adasLeftOffsetCm"),
                adasRightOffsetCm = calibrationInt(data, "adasRightOffsetCm"))
        }

        private fun calibrationInt(data: JSONObject, key: String): Int {
            if (!data.has(key)) return 0
            val raw = data.get(key)
            require(raw is Number) { "$key must be an integer number of centimetres" }
            val value = raw.toDouble()
            require(value.isFinite() && value % 1.0 == 0.0 && value >= Int.MIN_VALUE && value <= Int.MAX_VALUE) {
                "$key must be an integer number of centimetres within Int range: $raw"
            }
            return value.toInt()
        }
    }
}

enum class DistanceTarget { Tablet, Cluster }
