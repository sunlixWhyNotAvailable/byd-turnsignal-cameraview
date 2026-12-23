@file:JvmName("ProductionStateSnapshot")

package com.byd.extend

import android.content.SharedPreferences
import com.byd.extend.ui.*
import java.util.Locale

/** Reads production state through the same validated camera-domain objects used at runtime. */
@JvmOverloads
fun readProductionUiState(
    preferences: SharedPreferences,
    automaticStart: Boolean,
    legacyAccessRestoreVisible: Boolean,
    displayGeometry: (DisplayTarget) -> CameraDisplayGeometry = { CameraDisplayGeometry.default(it) },
): BydExtendUiState = BydExtendUiState(
    activeTab = storedRootTab(preferences),
    language = when (AppLanguage.read(preferences)) {
        AppLanguage.CHINESE -> UiLanguage.Chinese
        AppLanguage.RUSSIAN -> UiLanguage.Russian
        AppLanguage.UKRAINIAN -> UiLanguage.Ukrainian
        else -> UiLanguage.English
    },
    theme = if (preferences.getBoolean("ui_dark_theme", true)) UiTheme.Dark else UiTheme.Light,
    header = HeaderUiState(weatherEnabled = preferences.getBoolean(WeatherRuntime.PREF_ENABLED, false)),
    signals = readSignals(preferences),
    blind = readBlind(preferences, displayGeometry),
    parking = readParking(preferences, displayGeometry),
    reverse = readReverse(preferences, displayGeometry),
    mirror = readMirror(preferences, displayGeometry),
    settings = SettingsUiState(
        category = enumPreference(preferences, UiSelectionPreferences.SETTINGS_CATEGORY,
            SettingsCategory.Permissions),
        automaticStart = automaticStart,
        cameraOutput = CameraOutputUiState(
            bindings = com.byd.extend.CameraChannelBindings.load(preferences),
            quality = CameraBufferQuality.load(preferences),
            cornerRadius = BlindSpotOverlayController.readCornerRadius(preferences).toString(),
            transparency = BlindSpotOverlayController.readTransparencyPercent(preferences).toString(),
            clusterAutoFullscreen = preferences.getBoolean(ClusterFullscreenController.PREF_AUTO_ENABLED,
                ClusterFullscreenController.DEFAULT_AUTO_ENABLED),
            clusterAlternative = preferences.getBoolean(ClusterFullscreenController.PREF_ALTERNATIVE, false),
            clusterRestore = preferences.getBoolean(ClusterFullscreenController.PREF_RESTORE, false),
        ),
        automaticUpdate = preferences.getBoolean("update_auto_check_enabled", true),
        extendedLogs = preferences.getBoolean(DiagnosticLogPolicy.PREF_ENABLED, false),
        recordLogcat = preferences.getBoolean(ContinuousLogcatRecorder.PREF_ENABLED, false),
        updateHintEnabled = preferences.getBoolean(UpdateHintAppearance.ENABLED_PREFERENCE, true),
        restoreLegacyAccessVisible = legacyAccessRestoreVisible,
    ),
    debug = DebugUiState(
        bindings = com.byd.extend.CameraChannelBindings.load(preferences),
        mode = enumPreference(preferences, UiSelectionPreferences.DEBUG_MODE,
            DiagnosticMode.Signals),
        avmOrientation = if (preferences.getBoolean("debug_avm_horizontal", true)) AvmOrientation.Horizontal else AvmOrientation.Vertical,
        avmShowRaw = preferences.getBoolean("debug_avm_show_raw", true),
        avmDewarp = preferences.getBoolean("debug_avm_dewarp", false),
        displayGeometry = displayGeometry(DisplayTarget.Tablet),
    ),
)

private fun callsProfile(
    preferences: SharedPreferences,
    profile: CallsSettings.Profile,
): CallsProfileUiState = CallsSettings.read(preferences, profile).let { destination ->
    CallsProfileUiState(destination.enabled, destination.name, destination.number)
}

private fun readSignals(preferences: SharedPreferences) = SignalsUiState(
    category = enumPreference(preferences, UiSelectionPreferences.SIGNALS_CATEGORY,
        SignalsCategory.TurnSignals),
    guard = GuardUiState(
        enabled = preferences.getBoolean("guard_enabled", false),
        outwardAngle = decimal(preferences.getFloat("outward_deg", 90f)),
        centreTolerance = decimal(preferences.getFloat("center_deg", 10f)),
        correctionDelayMs = preferences.getInt("correction_delay_ms", 100).toString(),
        maximumSpeed = preferences.getInt("max_speed_kph", 30).toString(),
    ),
    hazardThanks = HazardThanksUiState(
        enabled = HazardThanksSettings.enabled(preferences),
        flashes = HazardThanksSettings.flashes(preferences),
        binding = CameraButtonBindings.load(
            preferences, CameraButtonBindings.Action.HazardThanks),
    ),
    music = MusicUiState(
        enabled = preferences.getBoolean("music_visualizer_enabled", false),
        showArtwork = preferences.getBoolean(MusicSettings.ARTWORK, MusicSettings.DEFAULT_SHOW_ARTWORK),
        showPlayerIcon = preferences.getBoolean(MusicSettings.PLAYER_ICON, MusicSettings.DEFAULT_SHOW_PLAYER_ICON),
        excludedApps = com.byd.extend.MusicSettings.excluded(preferences),
        captureFocusOnOpen = preferences.getBoolean("music_capture_focus_on_open", true),
        engineVisualization = preferences.getBoolean("music_engine_visualization_enabled", false),
    ),
    weather = WeatherUiState(
        enabled = preferences.getBoolean(WeatherRuntime.PREF_ENABLED, false),
        refreshMinutes = preferences.getInt(
            WeatherRuntime.PREF_INTERVAL_MINUTES, WeatherRuntime.DEFAULT_INTERVAL_MINUTES).toString(),
    ),
    calls = CallsUiState(
        sos = callsProfile(preferences, CallsSettings.Profile.Sos),
        help = callsProfile(preferences, CallsSettings.Profile.Help),
    ),
)

private fun readBlind(
    preferences: SharedPreferences,
    displayGeometry: (DisplayTarget) -> CameraDisplayGeometry,
): BlindUiState {
    val selectedId = preferences.getInt("camera_selected_profile", CameraProfile.REAR_LEFT)
        .takeIf(CameraProfile::isValid) ?: CameraProfile.REAR_LEFT
    val selected = CameraProfile.of(selectedId)
    val profiles = CameraProfile.values().associate { profile ->
        val raw = DirectCameraCrop.load(preferences, profile)
        val target = BlindSpotOverlayController.readTarget(preferences, profile)
        val display = displayGeometry(
            if (target == CameraDisplayTarget.CLUSTER) DisplayTarget.Cluster else DisplayTarget.Tablet)
        val placement = BlindSpotOverlayController.readPlacement(
            preferences, profile, target, display.width, display.height,
            display.marginLeft.coerceAtLeast(0), display.marginTop.coerceAtLeast(0),
            display.marginBottom.coerceAtLeast(0))
        val output = placement.toPixelRect(display.width, display.height)
        blindId(profile) to cameraProfile(
            target = target,
            size = BlindSpotOverlayController.readScale(preferences, profile),
            x = BlindSpotOverlayController.readPosition(preferences, profile, false),
            y = BlindSpotOverlayController.readPosition(preferences, profile, true),
            raw = raw,
            corrected = DirectCameraCrop.loadCorrected(preferences, profile, raw),
            dewarp = CameraDewarpConfig.loadForProfile(preferences, profile),
            preset = CameraCalibrationPreset.hasCamera(preferences, profile),
            frameAspect = output[2].toFloat() / output[3].coerceAtLeast(1),
            displayGeometry = display,
            placement = placement,
        ).withBorder(CameraBorderSettings.forBlind(preferences, profile))
    }
    return BlindUiState(
        section = enumPreference(preferences, UiSelectionPreferences.BLIND_SECTION,
            CameraSection.Parameters),
        selectedGroup = if (selected.front()) CameraGroup.Front else CameraGroup.Rear,
        selectedSide = if (selected.right()) CameraSide.Right else CameraSide.Left,
        rearTurnMode = RearBlindSettings.turnMode(preferences),
        autoShow = RearBlindSettings.autoShow(preferences),
        frontEnabled = preferences.getBoolean(BlindSpotOverlayController.PREF_FRONT_ENABLED, false),
        rules = mapOf(
            CameraGroup.Rear to BlindRuleUiState(
                minimumSpeed = preferences.getInt(BlindSpotOverlayController.PREF_MIN_SPEED,
                    BlindSpotOverlayController.DEFAULT_MIN_SPEED_KPH).toString(),
                maximumSpeed = preferences.getInt(BlindSpotOverlayController.PREF_MAX_SPEED,
                    BlindSpotOverlayController.DEFAULT_MAX_SPEED_KPH).toString(),
                steeringAngle = decimal(preferences.getFloat(
                    BlindSpotOverlayController.PREF_REAR_SHARP_TURN_ANGLE,
                    BlindSpotOverlayController.DEFAULT_REAR_SHARP_TURN_ANGLE_DEG)),
                suppressWhilePanorama = preferences.getBoolean(
                    BlindSpotOverlayController.PREF_REAR_SUPPRESS_WHILE_PANORAMA, true),
                holdAfterShortTurn = preferences.getBoolean(
                    BlindSpotOverlayController.PREF_REAR_HOLD_AFTER_SHORT_TURN, true),
                holdDurationSeconds = BlindSpotOverlayController.readHoldDurationSeconds(
                    preferences, CameraProfile.REAR_LEFT).toString(),
                sharpTurnEnabled = preferences.getBoolean(
                    BlindSpotOverlayController.PREF_REAR_SHARP_TURN_ENABLED, false),
                objectHoldSeconds = RearBlindSettings.holdSeconds(preferences).toString(),
                warningMode = BlindSpotOverlayController.readWarningMode(preferences),
            ),
            CameraGroup.Front to BlindRuleUiState(
                minimumSpeed = preferences.getInt(BlindSpotOverlayController.PREF_FRONT_MIN_SPEED,
                    BlindSpotOverlayController.DEFAULT_FRONT_MIN_SPEED_KPH).toString(),
                maximumSpeed = preferences.getInt(BlindSpotOverlayController.PREF_FRONT_MAX_SPEED,
                    BlindSpotOverlayController.DEFAULT_FRONT_MAX_SPEED_KPH).toString(),
                steeringAngle = decimal(preferences.getFloat(
                    BlindSpotOverlayController.PREF_FRONT_MIN_ANGLE,
                    BlindSpotOverlayController.DEFAULT_FRONT_MIN_ANGLE_DEG)),
                suppressWhilePanorama = preferences.getBoolean(
                    BlindSpotOverlayController.PREF_FRONT_SUPPRESS_WHILE_PANORAMA, true),
                holdAfterShortTurn = preferences.getBoolean(
                    BlindSpotOverlayController.PREF_FRONT_HOLD_AFTER_SHORT_TURN, true),
                holdDurationSeconds = BlindSpotOverlayController.readHoldDurationSeconds(
                    preferences, CameraProfile.FRONT_LEFT).toString(),
                turnRequired = preferences.getBoolean(
                    BlindSpotOverlayController.PREF_FRONT_TURN_REQUIRED, true),
            ),
        ),
        profiles = profiles,
    )
}

private fun readParking(
    preferences: SharedPreferences,
    displayGeometry: (DisplayTarget) -> CameraDisplayGeometry,
): ParkingUiState {
    val defaultX = floatArrayOf(0f, .5f, 1f, 1f, .5f, 0f, 0f, 1f)
    val defaultY = floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f, .5f, .5f)
    val views = ParkingCameraProfile.values().associate { profile ->
        val view = ParkingView.entries[profile.id]
        val prefix = "parking_camera_${profile.wireName.lowercase(Locale.US)}_"
        val raw = DirectCameraCrop.load(preferences, profile)
        val rule = ParkingCameraSettings.readRule(preferences, profile)
        val display = displayGeometry(DisplayTarget.Tablet)
        val size = preferences.getInt(prefix + "scale", ParkingCameraSettings.DEFAULT_SCALE_PERCENT).coerceIn(
            BlindSpotOverlayController.MIN_SCALE_PERCENT,
            BlindSpotOverlayController.MAX_SCALE_PERCENT)
        val x = preferences.getFloat(prefix + "x", defaultX[profile.id]).coerceIn(0f, 1f)
        val y = preferences.getFloat(prefix + "y", defaultY[profile.id]).coerceIn(0f, 1f)
        val output = ParkingCameraController.overlayGeometry(
            display.width, display.height, size, x, y)
        view to ParkingViewUiState(
            enabled = rule.enabled,
            triggerDistance = rule.distanceCm.toString(),
            addCentralCamera = rule.addCentral,
            profile = cameraProfile(
                target = CameraDisplayTarget.TABLET,
                size = size,
                x = x,
                y = y,
                raw = raw,
                corrected = DirectCameraCrop.loadCorrected(preferences, profile, raw),
                dewarp = CameraDewarpConfig.loadForParking(preferences, profile),
                preset = CameraCalibrationPreset.hasParking(preferences, profile),
                frameAspect = output[2].toFloat() / output[3].coerceAtLeast(1),
                displayGeometry = display,
            ).withBorder(CameraBorderSettings.forParking(preferences, profile)),
        )
    }
    return ParkingUiState(
        section = enumPreference(preferences, UiSelectionPreferences.PARKING_SECTION,
            CameraSection.Parameters),
        selectedView = ParkingView.entries.getOrElse(preferences.getInt(
            "parking_camera_selected_profile", ParkingCameraProfile.FL)) {
            ParkingView.FrontLeft
        },
        maximumSpeed = ParkingCameraSettings.readMaxSpeed(preferences).toString(),
        alongsideReverse = ParkingCameraSettings.readAllowDuringReverse(preferences),
        synchronizeSize = preferences.getBoolean("parking_camera_scale_sync", false),
        views = views,
    )
}

private fun readReverse(
    preferences: SharedPreferences,
    displayGeometry: (DisplayTarget) -> CameraDisplayGeometry,
): ReverseUiState {
    val raw = ReverseCameraController.loadRawLayout(preferences)
    val frontRaw = ReverseCameraController.loadFrontRawLayout(preferences)
    fun geometryFor(target: DisplayTarget) = mapOf(
        ReverseElement.Background to geometry(
            raw.rectFor(ReverseCameraLayout.BACKGROUND_PANE_ID, target.ordinal),
            ReverseCameraController.loadVisibility(
                preferences, ReverseCameraLayout.BACKGROUND_PANE_ID)),
        ReverseElement.Widget to geometry(
            raw.rectFor(ReverseCameraLayout.WIDGET_PANE_ID, target.ordinal),
            ReverseCameraController.loadWidgetVisible(preferences)),
        ReverseElement.Rear to geometry(
            raw.rectFor(ReverseCameraLayout.REAR_CAMERA_INDEX, target.ordinal),
            ReverseCameraController.loadVisibility(
                preferences, ReverseCameraLayout.REAR_CAMERA_INDEX)),
        ReverseElement.RearLeft to geometry(
            raw.rectFor(ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX, target.ordinal),
            ReverseCameraController.loadVisibility(
                preferences, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX)),
        ReverseElement.RearRight to geometry(
            raw.rectFor(ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX, target.ordinal),
            ReverseCameraController.loadVisibility(
                preferences, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX)),
    )
    val geometryByTarget = mapOf(
        DisplayTarget.Tablet to geometryFor(DisplayTarget.Tablet),
        DisplayTarget.Cluster to geometryFor(DisplayTarget.Cluster),
    )
    val elementTargets = mapOf(
        ReverseElement.Background to raw.targetFor(ReverseCameraLayout.BACKGROUND_PANE_ID),
        ReverseElement.Widget to raw.targetFor(ReverseCameraLayout.WIDGET_PANE_ID),
        ReverseElement.Rear to raw.targetFor(ReverseCameraLayout.REAR_CAMERA_INDEX),
        ReverseElement.RearLeft to raw.targetFor(ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX),
        ReverseElement.RearRight to raw.targetFor(ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX),
    ).mapValues { (_, target) -> if (target == CameraDisplayTarget.CLUSTER)
        DisplayTarget.Cluster else DisplayTarget.Tablet }
    val selectedElement = enumPreference(preferences, UiSelectionPreferences.REVERSE_ELEMENT,
        ReverseElement.RearLeft)
    val selectedTarget = elementTargets[selectedElement] ?: DisplayTarget.Tablet
    val frontIntegration = mapOf(
        ReverseElement.Rear to ReverseCameraController.loadCentralFrontIntegrated(preferences),
        ReverseElement.RearLeft to ReverseCameraController.loadFrontIntegrated(
            preferences, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX),
        ReverseElement.RearRight to ReverseCameraController.loadFrontIntegrated(
            preferences, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX),
    )
    val selectedSource = enumPreference(preferences, UiSelectionPreferences.REVERSE_SOURCE,
        ReverseSource.Rear).let { source ->
        if (source == ReverseSource.Front && frontIntegration[selectedElement] != true)
            ReverseSource.Rear else source
    }
    val profiles = buildMap<CameraProfileId.Reverse, CameraProfileUiState> {
        for (index in ReverseCameraLayout.REAR_CAMERA_INDEX..ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX) {
            val element = reverseElement(index)
            val rearPane = raw.pane(index)
            val rearDewarp = CameraDewarpConfig.loadForReverse(preferences, index)
            val corrected = ReverseCameraController.loadCorrectedSourceCrop(
                preferences, index, ReverseCameraLayout.centeredSourceCrop(rearPane.sourceCrop))
            put(CameraProfileId.Reverse(element, ReverseSource.Rear), reverseProfile(
                rearPane, corrected, rearDewarp, CameraCalibrationPreset.hasReverse(preferences, index),
                displayGeometry(DisplayTarget.Tablet)).withBorder(CameraBorderSettings.forReverse(preferences, index, false)))

            val frontPane = frontRaw.pane(index)
            put(CameraProfileId.Reverse(element, ReverseSource.Front), reverseProfile(
                frontPane,
                ReverseCameraController.loadFrontCorrectedSourceCrop(preferences, index),
                CameraDewarpConfig.loadForReverseFront(preferences, index),
                CameraCalibrationPreset.hasReverseFront(preferences, index),
                displayGeometry(DisplayTarget.Tablet))
                .withBorder(CameraBorderSettings.forReverse(preferences, index, true)))
        }
        for ((element, pane) in listOf(ReverseElement.Background to ReverseCameraLayout.BACKGROUND_PANE_ID,
                ReverseElement.Widget to ReverseCameraLayout.WIDGET_PANE_ID)) {
            for (source in ReverseSource.entries) put(CameraProfileId.Reverse(element, source),
                CameraProfileUiState(presetAvailable = CameraCalibrationPreset.hasReverseElement(preferences, pane))
                    .withBorder(CameraBorderSettings.forReverseElement(preferences, pane)))
        }
    }
    return ReverseUiState(
        enabled = preferences.getBoolean(
            ReverseCameraController.PREF_ENABLED, ReverseCameraController.DEFAULT_ENABLED),
        clusterAutoSwitch = preferences.getBoolean(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH,
            ClusterFullscreenController.DEFAULT_REVERSE_AUTO_SWITCH),
        gearSwitching = com.byd.extend.ReverseGearSwitching.read(preferences),
        section = enumPreference(preferences, UiSelectionPreferences.REVERSE_SECTION,
            CameraSection.Parameters),
        selectedElement = selectedElement,
        selectedTarget = selectedTarget,
        selectedSource = selectedSource,
        showFront = selectedSource == ReverseSource.Front,
        rearDirectionGuidelines = ReverseGuidanceSettings.isDirectionGuidelinesEnabled(
            preferences, false),
        rearCameraShiftWithSteering = ReverseGuidanceSettings.isCameraShiftWithSteeringEnabled(
            preferences, false),
        frontDirectionGuidelines = ReverseGuidanceSettings.isDirectionGuidelinesEnabled(
            preferences, true),
        frontCameraShiftWithSteering = ReverseGuidanceSettings.isCameraShiftWithSteeringEnabled(
            preferences, true),
        steeringKeyCode = CameraButtonBindings.load(preferences, CameraButtonBindings.Action.ReverseSource).keyCode,
        frontIntegration = frontIntegration,
        geometry = geometryByTarget[selectedTarget] ?: geometryByTarget.getValue(DisplayTarget.Tablet),
        geometryByTarget = geometryByTarget,
        elementTargets = elementTargets,
        profiles = profiles,
        displayGeometry = displayGeometry(selectedTarget),
        zOrder = raw.panes().filter {
            raw.targetFor(it.cameraIndex) == selectedTarget.ordinal
        }.sortedBy {
            raw.zOrderFor(it.cameraIndex, selectedTarget.ordinal)
        }.map { reverseElement(it.cameraIndex) },
    )
}

/** Reads only the independent Mirror namespace.  Reverse's persisted geometry is never reused. */
private fun readMirror(
    preferences: SharedPreferences,
    displayGeometry: (DisplayTarget) -> CameraDisplayGeometry,
): MirrorUiState {
    val settings = RearviewMirrorSettings(preferences).load()
    val target = if (settings.target == RearviewMirrorSettings.TARGET_CLUSTER)
        DisplayTarget.Cluster else DisplayTarget.Tablet
    val display = displayGeometry(target)
    val placement = settings.placement
    val width = normalizedMirrorNumber(placement.width * 100f, 5f..100f)
    val height = normalizedMirrorNumber(placement.height * 100f, 5f..100f)
    val x = normalizedMirrorNumber(placement.x * 100f, 0f..(100f - width.toFloat()))
    val y = normalizedMirrorNumber(placement.y * 100f, 0f..(100f - height.toFloat()))
    // Preserve the exact valid source rectangle in state. Numeric controls format it for display,
    // while typed Mirror edits change only the addressed field in the persisted model.
    fun crop(value: CameraPlacement) = CropUiState(
        percent(value.x), percent(value.y), percent(value.width), percent(value.height))
    val calibration = settings.calibration(settings.activeFront())
    val profile = CameraProfileUiState(
        target = target,
        size = width,
        x = x,
        y = y,
        width = width,
        height = height,
        frameAspect = placement.width * display.aspect / placement.height.coerceAtLeast(.01f),
        displayGeometry = display,
        calibration = CalibrationUiState(
            original = crop(calibration.raw),
            correctionEnabled = calibration.enabled,
            fov = calibration.horizontalFovDegrees().toString(),
            strength = calibration.strengthPercent,
            projection = calibration.projection,
            corrected = crop(calibration.corrected),
            mirrored = calibration.mirrored,
            outputMode = calibration.rotationMode,
            rotation = calibration.rotationDegrees.toString(),
        ),
        presetAvailable = settings.preset(settings.activeFront()) != null,
    )
    return MirrorUiState(
        enabled = settings.enabled,
        frontIntegrated = settings.frontIntegrated,
        showFront = settings.showFront,
        sourceBinding = CameraButtonBindings.load(preferences, CameraButtonBindings.Action.MirrorSource),
        visibilityBinding = CameraButtonBindings.load(preferences, CameraButtonBindings.Action.MirrorVisibility),
        suppressWhilePanorama = preferences.getBoolean(
            MirrorUiContract.PREF_SUPPRESS_WHILE_PANORAMA, true),
        returnOnAppOpen = RearviewMirrorSettings.returnOnAppOpen(preferences),
        hidden = settings.manualHidden,
        section = enumPreference(preferences, UiSelectionPreferences.MIRROR_SECTION,
            CameraSection.Parameters),
        target = target,
        placement = MirrorGeometryUiState(x, y, width, height),
        displayGeometry = display,
        borderWidth = CameraBorderSettings.forMirror(preferences, settings.activeFront()).borderDp.toString(),
        borderArgb = CameraBorderSettings.forMirror(preferences, settings.activeFront()).borderArgb,
        profile = profile.withBorder(CameraBorderSettings.forMirror(preferences, settings.activeFront())),
        presetAvailable = profile.presetAvailable,
        // Availability is an Activity/runtime fact; the controller replaces this default from
        // ProductionUiBackend so a synthetic display geometry cannot imply a real cluster.
        clusterAvailable = false,
    )
}

private fun CameraProfileUiState.withBorder(border: CameraBorderSettings.Border) =
    copy(borderWidth = border.borderDp.toString(), borderArgb = border.borderArgb)

private fun normalizedMirrorNumber(value: Float, range: ClosedFloatingPointRange<Float>): String {
    val bounded = value.takeIf { it.isFinite() }?.coerceIn(range) ?: range.start
    return if (bounded == bounded.toInt().toFloat()) bounded.toInt().toString()
    else String.format(Locale.US, "%.1f", bounded).trimEnd('0').trimEnd('.')
}

private fun cameraProfile(
    target: Int,
    size: Int,
    x: Float,
    y: Float,
    raw: DirectCameraCrop,
    corrected: DirectCameraCrop,
    dewarp: CameraDewarpConfig,
    preset: Boolean,
    frameAspect: Float,
    displayGeometry: CameraDisplayGeometry,
    placement: CameraPlacement? = null,
) = CameraProfileUiState(
    target = if (target == CameraDisplayTarget.CLUSTER) DisplayTarget.Cluster else DisplayTarget.Tablet,
    size = size.toString(),
    x = percent(placement?.x ?: x), y = percent(placement?.y ?: y),
    width = placement?.let { percent(it.width) } ?: size.toString(),
    height = placement?.let { percent(it.height) }
        ?: percent(size * displayGeometry.aspect / frameAspect.coerceAtLeast(0.01f)),
    frameAspect = frameAspect,
    displayGeometry = displayGeometry,
    calibration = calibration(raw, corrected, dewarp),
    presetAvailable = preset,
)

private fun reverseProfile(
    pane: ReverseCameraLayout.Pane,
    corrected: ReverseCameraLayout.Rect,
    dewarp: CameraDewarpConfig,
    preset: Boolean,
    displayGeometry: CameraDisplayGeometry,
) = CameraProfileUiState(
    target = DisplayTarget.Tablet,
    size = percent(pane.destination.width),
    x = percent(pane.destination.left), y = percent(pane.destination.top),
    width = percent(pane.destination.width), height = percent(pane.destination.height),
    frameAspect = ReverseCameraLayout.project(
        pane.destination, displayGeometry.width.coerceAtLeast(1),
        displayGeometry.height.coerceAtLeast(1)).let { it.width.toFloat() / it.height.coerceAtLeast(1) },
    displayGeometry = displayGeometry,
    calibration = CalibrationUiState(
        original = crop(pane.sourceCrop),
        sourceAspect = DirectCameraCrop.ASPECT_FREE,
        correctionEnabled = dewarp.enabled,
        fov = dewarp.horizontalFovDegrees().toString(),
        strength = dewarp.strengthPercent,
        projection = dewarp.projection,
        corrected = crop(corrected),
        mirrored = pane.mirrorHorizontally,
        outputMode = pane.displayMode,
        rotation = pane.rotationDegrees.toString(),
    ),
    presetAvailable = preset,
)

private fun calibration(raw: DirectCameraCrop, corrected: DirectCameraCrop, dewarp: CameraDewarpConfig) =
    CalibrationUiState(
        original = CropUiState(percent(raw.left), percent(raw.top), percent(raw.width), percent(raw.height)),
        sourceAspect = raw.aspectMode,
        correctionEnabled = dewarp.enabled,
        fov = dewarp.horizontalFovDegrees().toString(),
        strength = dewarp.strengthPercent,
        projection = dewarp.projection,
        corrected = CropUiState(percent(corrected.left), percent(corrected.top),
            percent(corrected.width), percent(corrected.height)),
        mirrored = raw.mirrorHorizontally,
        outputMode = raw.rotationMode,
        rotation = raw.rotationDegrees.toString(),
    )

private fun crop(rect: ReverseCameraLayout.Rect) = CropUiState(
    percent(rect.left), percent(rect.top), percent(rect.width), percent(rect.height))

private fun geometry(rect: ReverseCameraLayout.Rect, visible: Boolean) = ReverseGeometryUiState(
    percent(rect.left), percent(rect.top), percent(rect.width), percent(rect.height), visible)

private fun blindId(profile: CameraProfile) = CameraProfileId.Blind(
    if (profile.front()) CameraGroup.Front else CameraGroup.Rear,
    if (profile.right()) CameraSide.Right else CameraSide.Left)

private fun reverseElement(index: Int) = when (index) {
    ReverseCameraLayout.REAR_CAMERA_INDEX -> ReverseElement.Rear
    ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX -> ReverseElement.RearLeft
    else -> ReverseElement.RearRight
}

private fun storedRootTab(preferences: SharedPreferences): RootTab {
    val stored = if (preferences.contains("selected_tab")) preferences.getInt("selected_tab", 0)
    else if (preferences.getBoolean("camera_tab_selected", false)) 1 else 0
    return RootTab.fromLegacyId(stored)
}

private fun percent(value: Float) = decimal(value * 100f)
private fun decimal(value: Float) = if (value == value.toInt().toFloat()) value.toInt().toString()
else String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')

private inline fun <reified T : Enum<T>> enumPreference(
    preferences: SharedPreferences, key: String, fallback: T,
): T = enumValues<T>().getOrElse(preferences.getInt(key, fallback.ordinal)) { fallback }

/** Uses the production overlay/layout math while keeping Compose's drag state normalized. */
fun productionPlacementGeometry(
    profile: CameraProfileId,
    display: CameraDisplayGeometry,
    sizePercent: Float,
    frameAspect: Float,
    x: Float,
    y: Float,
): ProductionPlacementGeometry {
    val width = display.width.coerceAtLeast(1)
    val height = display.height.coerceAtLeast(1)
    val pixels = when (profile) {
        is CameraProfileId.Blind -> {
            BlindSpotOverlayController.overlayGeometry(
                width, height, sizePercent.toInt(), frameAspect, x, y,
                display.marginLeft.coerceAtLeast(0), display.marginTop.coerceAtLeast(0),
                display.marginBottom.coerceAtLeast(0),
            )
        }
        is CameraProfileId.Parking -> ParkingCameraController.overlayGeometry(
            width, height, sizePercent.toInt(), x, y)
        is CameraProfileId.Reverse -> intArrayOf(
            0, 0, width, height,
        )
        CameraProfileId.Mirror -> intArrayOf(
            0, 0, width, height,
        )
    }
    return ProductionPlacementGeometry(
        pixels[0], pixels[1], pixels[2], pixels[3], width, height)
}
