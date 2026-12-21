package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/** Versioned, allowlisted camera-preset and legacy-settings transfer codec. */
public final class CameraSettingsTransfer {
    public static final int MAX_INPUT_BYTES = 1_048_576;
    private static final String SCHEMA = "byd-extend-camera-preset";
    private static final int VERSION = 10;
    private static final int AUTO_SHOW_VERSION = 10;
    private static final int RECORDING_WIDGET_VERSION = 9;
    private static final int REVERSE_GUIDANCE_VERSION = 6;
    private static final int BORDER_VERSION = 4;
    private static final int LEGACY_GEOMETRY_VERSION = 3;
    private static final int PREVIOUS_VERSION = 2;
    private static final int LEGACY_VERSION = 1;
    private static final String[] MIRROR_CALIBRATION_SUFFIXES = {
            "original_x", "original_y", "original_width", "original_height",
            "correction", "fov", "projection", "corrected_x", "corrected_y",
            "corrected_width", "corrected_height", "mirrored", "output_mode", "rotation"
    };
    private static final String SETTINGS = "settings";

    interface GeometryResolver {
        DisplayGeometry resolve(int target);
    }

    static final class DisplayGeometry {
        final int width;
        final int height;
        final int marginX;
        final int topMargin;
        final int bottomMargin;

        DisplayGeometry(
                int width, int height, int marginX, int topMargin, int bottomMargin) {
            if (width <= 0 || height <= 0 || marginX < 0
                    || topMargin < 0 || bottomMargin < 0) {
                throw new IllegalArgumentException("invalid display geometry");
            }
            this.width = width;
            this.height = height;
            this.marginX = marginX;
            this.topMargin = topMargin;
            this.bottomMargin = bottomMargin;
        }
    }

    private CameraSettingsTransfer() {}

    /** Legacy v2 export without destination geometry or newer correction/guidance controls. */
    public static String exportCameraPreset(SharedPreferences preferences) {
        return exportCameraPreset(preferences, null, PREVIOUS_VERSION);
    }

    /** Serializes the current format with both effective tablet/cluster placement slots. */
    public static String exportCameraPreset(
            Context context, SharedPreferences preferences) {
        if (context == null) throw new IllegalArgumentException("context is null");
        return exportCameraPreset(preferences, geometryResolver(context), VERSION);
    }

    static String exportCameraPreset(
            SharedPreferences preferences, GeometryResolver geometry) {
        if (geometry == null) throw new IllegalArgumentException("geometry is null");
        return exportCameraPreset(preferences, geometry, VERSION);
    }

    private static String exportCameraPreset(
            SharedPreferences preferences, GeometryResolver geometry, int version) {
        if (preferences == null) throw new IllegalArgumentException("preferences is null");
        Map<String, Object> values = effectiveCameraSettings(preferences, geometry);
        if (version >= AUTO_SHOW_VERSION) {
            boolean auto = RearBlindSettings.autoShow(preferences);
            int hold = RearBlindSettings.holdSeconds(preferences);
            if (auto || hold != RearBlindSettings.DEFAULT_HOLD) {
                values.put(RearBlindSettings.AUTO, auto);
                values.put(RearBlindSettings.HOLD, hold);
            } else {
                version = RECORDING_WIDGET_VERSION;
            }
        }
        JSONObject result = new JSONObject();
        try {
            result.put("schema", SCHEMA).put("version", version);
            JSONObject settings = new JSONObject();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                if (version < RECORDING_WIDGET_VERSION && RecordingWidgetStore.transferKeys().contains(entry.getKey())) continue;
                if (version < 8 && DistanceWidgetStore.transferKeys().contains(entry.getKey())) continue;
                if (entry.getKey().equals(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY)
                        && version < 7) continue;
                if (version < REVERSE_GUIDANCE_VERSION && isReverseGuidanceKey(entry.getKey())) continue;
                if (version < 5 && (entry.getKey().endsWith("_strength_percent")
                        || entry.getKey().endsWith("_fov_precise")
                        || isNewReverseDisplayKey(entry.getKey())
                        || isBlindHoldDurationKey(entry.getKey()))) continue;
                settings.put(entry.getKey(), entry.getValue());
            }
            if (version >= RECORDING_WIDGET_VERSION && preferences.contains(SteeringKeyTraining.KEY)) {
                settings.put(SteeringKeyTraining.KEY, SteeringKeyTraining.encode(SteeringKeyTraining.load(preferences)));
            }
            result.put(SETTINGS, settings);
            return result.toString();
        } catch (Exception error) {
            throw new IllegalStateException("camera preset serialization failed", error);
        }
    }

    /** Parses and validates a camera preset without changing preferences. */
    public static Map<String, Object> parseCameraPreset(String input) {
        requireInputSize(input);
        try {
            JSONObject root = new JSONObject(input);
            requireKeys(root, "schema", "version", SETTINGS);
            Object version = root.get("version");
            int parsedVersion = versionInt(version);
            if (!SCHEMA.equals(root.getString("schema"))
                    || !(version instanceof Number)
                    || !Double.isFinite(((Number) version).doubleValue())
                    || (parsedVersion < LEGACY_VERSION || parsedVersion > VERSION)) {
                throw new IllegalArgumentException("unsupported camera preset schema");
            }
            JSONObject settingsObject = root.getJSONObject(SETTINGS);
            Set<String> expected = cameraPresetKeys();
            Set<String> actual = names(settingsObject);
            // Older files carried the distance-widget button; buttons are not configuration.
            actual.removeAll(DistanceWidgetStore.BUTTON_KEYS);
            actual.remove(CameraChannelBindings.KEY);
            for (String key : actual) {
                if (!expected.contains(key)) {
                    throw new IllegalArgumentException("unexpected camera preset field");
                }
            }
            for (String key : expected) {
                if (!actual.contains(key) && !isOptionalCameraPresetKey(key, parsedVersion)) {
                    throw new IllegalArgumentException("incomplete camera preset");
                }
            }
            Map<String, Object> settings = new LinkedHashMap<>();
            for (String key : actual) settings.put(key, settingsObject.get(key));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("schema", SCHEMA);
            result.put("version", parsedVersion);
            result.put(SETTINGS, settings);
            validateCameraSettings(settings, parsedVersion);
            return result;
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("invalid camera preset", error);
        }
    }

    /** Parses Android SharedPreferences XML through the explicit legacy allowlist. */
    public static Map<String, Object> parseLegacySettings(String input) {
        requireInputSize(input);
        rejectDoctype(input);
        try {
            DocumentBuilderFactory factory = secureDocumentBuilderFactory();
            javax.xml.parsers.DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("external entity is not allowed");
            });
            Document document = builder.parse(new InputSource(new StringReader(input)));
            Element root = document.getDocumentElement();
            if (root == null || !"map".equals(root.getTagName())) {
                throw new IllegalArgumentException("legacy settings root must be map");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            NodeList children = root.getChildNodes();
            for (int index = 0; index < children.getLength(); index++) {
                Node node = children.item(index);
                if (node.getNodeType() != Node.ELEMENT_NODE) continue;
                Element element = (Element) node;
                String key = element.getAttribute("name");
                if (!isLegacyAllowedKey(key)) continue;
                if (result.containsKey(key)) throw new IllegalArgumentException("duplicate legacy key");
                result.put(key, readLegacyValue(element));
            }
            validateLegacySettings(result);
            return result;
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("invalid legacy settings XML", error);
        }
    }

    /** Applies a fully validated camera preset in one preferences transaction. */
    public static void applyCameraPreset(
            SharedPreferences preferences, Map<String, Object> parsed) {
        applyCameraPreset(preferences, parsed, null);
    }

    public static void applyCameraPreset(
            Context context, SharedPreferences preferences, Map<String, Object> parsed) {
        if (context == null) throw new IllegalArgumentException("context is null");
        applyCameraPreset(preferences, parsed, geometryResolver(context));
    }

    static void applyCameraPreset(
            SharedPreferences preferences, Map<String, Object> parsed,
            GeometryResolver geometry) {
        if (preferences == null || parsed == null) throw new IllegalArgumentException("null argument");
        int version = presetVersion(parsed);
        Map<String, Object> settings = new LinkedHashMap<>(cameraSettingsMap(parsed));
        settings.remove(CameraChannelBindings.KEY);
        ReverseGearSwitching.normalizeImport(settings);
        validateCameraSettings(settings, version);
        // Mirror's active state is replaced only when the file carries its
        // active group.  A v1 file, or a v2 file that omits the optional
        // group, must leave active Mirror and its local hide/preset state
        // untouched.
        boolean preserveMirror = !containsMirror(settings);
        String cabinMirrorKey = RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY;
        boolean preserveCabinMirror = !settings.containsKey(cabinMirrorKey)
                && preferences.contains(cabinMirrorKey);
        boolean cabinMirror = preserveCabinMirror && preferences.getBoolean(cabinMirrorKey, false);
        LegacyPlacementPlan placements = version < LEGACY_GEOMETRY_VERSION && geometry != null
                ? legacyPlacementPlan(preferences, settings, geometry, preserveMirror)
                : null;
        SharedPreferences.Editor editor = preferences.edit();
        Set<String> clearKeys = cameraClearKeys(preserveMirror);
        if (!settings.containsKey(SteeringKeyTraining.KEY)) clearKeys.remove(SteeringKeyTraining.KEY);
        if (preserveCabinMirror) clearKeys.remove(cabinMirrorKey);
        for (String key : clearKeys) if (preferences.contains(key)) editor.remove(key);
        // Optional front calibration is independent; a supplied old calibration must not
        // inherit the destination's newer strength/FOV, while an omitted group stays intact.
        if (settings.containsKey("mirror_front_fov")) {
            editor.remove("mirror_front_strength_percent").remove("mirror_front_fov_precise");
        }
        preserveMissingBorders(editor, preferences, settings);
        if (version < BORDER_VERSION && settings.containsKey(RearviewMirrorSettings.PREF_BORDER_DP)) {
            CameraBorderSettings.Border shared = new CameraBorderSettings.Border(
                    integer(settings, RearviewMirrorSettings.PREF_BORDER_DP),
                    integer(settings, RearviewMirrorSettings.PREF_BORDER_ARGB));
            CameraBorderSettings.write(editor, CameraBorderSettings.mirrorPrefix(false), shared);
            CameraBorderSettings.write(editor, CameraBorderSettings.mirrorPrefix(true), shared);
        }
        preserveMissingFrameAspects(editor, preferences, settings);
        preserveMissingDefaultOnCameraOptions(editor, preferences, settings);
        preserveMissingReverseDisplayState(editor, preferences, settings);
        preserveMissingBlindHoldDurations(editor, preferences, settings);
        editor.remove(ReverseGearSwitching.LEGACY_KEY);
        if (!settings.containsKey(ReverseGearSwitching.KEY))
            editor.putInt(ReverseGearSwitching.KEY, ReverseGearSwitching.read(preferences));
        for (Map.Entry<String, Object> entry : settings.entrySet()) {
            putCameraValue(editor, entry.getKey(), entry.getValue());
        }
        if (settings.containsKey(RearviewMirrorSettings.PREF_FRONT_INTEGRATED)
                || settings.containsKey(RearviewMirrorSettings.PREF_SHOW_FRONT)) {
            boolean integrated = settings.containsKey(RearviewMirrorSettings.PREF_FRONT_INTEGRATED)
                    ? (Boolean) settings.get(RearviewMirrorSettings.PREF_FRONT_INTEGRATED)
                    : RearviewMirrorSettings.frontIntegrated(preferences);
            boolean showFront = settings.containsKey(RearviewMirrorSettings.PREF_SHOW_FRONT)
                    ? (Boolean) settings.get(RearviewMirrorSettings.PREF_SHOW_FRONT)
                    : RearviewMirrorSettings.activeFront(preferences);
            RearviewMirrorSettings.writeSourceState(editor, integrated, showFront);
        }
        if (settings.containsKey(MotionConfig.CELLULAR_MODE_PREF)) {
            int mode = (Integer) settings.get(MotionConfig.CELLULAR_MODE_PREF);
            if (mode < 0 || mode > 2) throw new IllegalArgumentException("Invalid cellular mode");
            editor.putBoolean(MotionConfig.CELLULAR_PREF, mode == 1);
        } else if (settings.containsKey(MotionConfig.CELLULAR_PREF)) {
            editor.putInt(MotionConfig.CELLULAR_MODE_PREF, Boolean.TRUE.equals(settings.get(MotionConfig.CELLULAR_PREF)) ? 1 : 0);
        } else editor.putInt(MotionConfig.CELLULAR_MODE_PREF, MotionConfig.cellularMode(preferences));
        if (placements != null) placements.write(editor);
        if (preserveCabinMirror) editor.putBoolean(cabinMirrorKey, cabinMirror);
        if (!editor.commit()) throw new IllegalStateException("camera preset commit failed");
    }

    /** Applies allowlisted legacy settings in one preferences transaction. */
    public static void applyLegacySettings(
            SharedPreferences preferences, Map<String, Object> values) {
        applyLegacySettings(preferences, values, null);
    }

    public static void applyLegacySettings(
            Context context, SharedPreferences preferences, Map<String, Object> values) {
        if (context == null) throw new IllegalArgumentException("context is null");
        applyLegacySettings(preferences, values, geometryResolver(context));
    }

    static void applyLegacySettings(
            SharedPreferences preferences, Map<String, Object> values,
            GeometryResolver geometry) {
        if (preferences == null || values == null) throw new IllegalArgumentException("null argument");
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (!isLegacyAllowedKey(entry.getKey())) {
                throw new IllegalArgumentException("legacy key is not allowlisted: " + entry.getKey());
            }
            copy.put(entry.getKey(), entry.getValue());
        }
        ReverseGearSwitching.normalizeImport(copy);
        validateLegacySettings(copy);
        String interiorKey = RemoteCameraView.PREFERENCE_KEY;
        boolean preserveInteriorCameras = !copy.containsKey(interiorKey)
                && preferences.contains(interiorKey);
        String cabinMirrorKey = RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY;
        boolean preserveCabinMirror = !copy.containsKey(cabinMirrorKey)
                && preferences.contains(cabinMirrorKey);
        boolean cabinMirror = preserveCabinMirror && preferences.getBoolean(cabinMirrorKey, false);
        int interiorCameras = RemoteCameraView.NONE;
        if (preserveInteriorCameras) {
            interiorCameras = preferences.getInt(interiorKey, RemoteCameraView.NONE);
            RemoteCameraView.validateMask(interiorCameras);
        }
        LegacyPlacementPlan placements = geometry == null ? null
                : legacyPlacementPlan(preferences, copy, geometry, true);
        SharedPreferences.Editor editor = preferences.edit();
        for (String key : preferences.getAll().keySet()) {
            boolean preserveMissing = DistanceWidgetStore.transferKeys().contains(key)
                    || MusicSettings.ARTWORK.equals(key) || MusicSettings.PLAYER_ICON.equals(key)
                    || MusicSettings.EXCLUDED.equals(key);
            if (isLegacyAllowedKey(key) && (!preserveMissing || copy.containsKey(key))) editor.remove(key);
        }
        editor.putBoolean(HazardThanksSettings.ENABLED, HazardThanksSettings.DEFAULT_ENABLED)
                .putInt(HazardThanksSettings.FLASH_COUNT, HazardThanksSettings.DEFAULT_FLASH_COUNT)
                .putInt(CameraButtonBindings.HAZARD_THANKS_KEY_CODE,
                        CameraButtonBindings.UNASSIGNED)
                .putString(CameraButtonBindings.HAZARD_THANKS_PRESS,
                        CameraButtonBindings.Press.Single.name())
                .putString(CameraButtonBindings.HAZARD_THANKS_PRESS + "_android",
                        CameraButtonBindings.Press.Single.name())
                .putString(CameraButtonBindings.HAZARD_THANKS_SOURCE,
                        CameraButtonBindings.Source.AndroidKey.name());
        for (String key : new String[]{com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY,
                RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY}) {
            if (!copy.containsKey(key)) editor.putInt(key, preferences.getInt(key, 0));
        }
        if (preserveInteriorCameras) editor.putInt(interiorKey, interiorCameras);
        if (preserveCabinMirror) editor.putBoolean(cabinMirrorKey, cabinMirror);
        preserveMissingFrameAspects(editor, preferences, copy);
        preserveMissingDefaultOnCameraOptions(editor, preferences, copy);
        for (Map.Entry<String, Object> entry : copy.entrySet()) put(editor, entry.getKey(), entry.getValue());
        if (!copy.containsKey(MotionConfig.CELLULAR_SCREEN_OFF_PREF))
            editor.putBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF,
                    preferences.getBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF, true));
        if (!copy.containsKey(MotionConfig.CELLULAR_PREF)) {
            if (preferences.contains(MotionConfig.CELLULAR_PREF))
                editor.putBoolean(MotionConfig.CELLULAR_PREF, preferences.getBoolean(MotionConfig.CELLULAR_PREF, false));
        } else if (Boolean.TRUE.equals(copy.get(MotionConfig.CELLULAR_PREF))
                && !preferences.getBoolean(MotionConfig.CELLULAR_PREF, false)) {
            editor.putLong(MotionConfig.CELLULAR_GENERATION_PREF,
                    preferences.getLong(MotionConfig.CELLULAR_GENERATION_PREF, 0) + 1);
        }
        if (copy.containsKey(MotionConfig.CELLULAR_MODE_PREF)) {
            int mode = (Integer) copy.get(MotionConfig.CELLULAR_MODE_PREF);
            if (mode < 0 || mode > 2) throw new IllegalArgumentException("Invalid cellular mode");
            editor.putBoolean(MotionConfig.CELLULAR_PREF, mode == 1);
        } else if (copy.containsKey(MotionConfig.CELLULAR_PREF)) {
            editor.putInt(MotionConfig.CELLULAR_MODE_PREF, Boolean.TRUE.equals(copy.get(MotionConfig.CELLULAR_PREF)) ? 1 : 0);
        } else editor.putInt(MotionConfig.CELLULAR_MODE_PREF, MotionConfig.cellularMode(preferences));
        if (placements != null) placements.write(editor);
        if (!editor.commit()) throw new IllegalStateException("legacy settings commit failed");
    }

    private static void preserveMissingFrameAspects(SharedPreferences.Editor editor,
            SharedPreferences preferences, Map<String, Object> imported) {
        for (CameraProfile profile : CameraProfile.values()) {
            String key = BlindSpotOverlayController.frameAspectKey(profile);
            if (!imported.containsKey(key)) {
                editor.putFloat(key, BlindSpotOverlayController.readFrameAspect(preferences, profile));
            }
        }
    }

    private static void preserveMissingDefaultOnCameraOptions(
            SharedPreferences.Editor editor, SharedPreferences preferences,
            Map<String, Object> imported) {
        for (String key : new String[]{
                MotionConfig.WARNING_WITH_RECORDING,
                BlindSpotOverlayController.PREF_REAR_SUPPRESS_WHILE_PANORAMA,
                BlindSpotOverlayController.PREF_FRONT_SUPPRESS_WHILE_PANORAMA,
                BlindSpotOverlayController.PREF_REAR_HOLD_AFTER_SHORT_TURN,
                BlindSpotOverlayController.PREF_FRONT_HOLD_AFTER_SHORT_TURN,
                RearviewMirrorSettings.PREF_SUPPRESS_WHILE_PANORAMA}) {
            if (!imported.containsKey(key)) editor.putBoolean(key, bool(preferences, key, true));
        }
        for (String key : new String[]{ClusterFullscreenController.PREF_AUTO_ENABLED,
                ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH}) {
            if (!imported.containsKey(key) && preferences.contains(key))
                editor.putBoolean(key, preferences.getBoolean(key, false));
        }
    }

    private static void preserveMissingReverseDisplayState(
            SharedPreferences.Editor editor, SharedPreferences preferences,
            Map<String, Object> imported) {
        ReverseCameraLayout current = ReverseCameraController.loadRawLayout(preferences);
        for (int paneId : reverseCompositionPaneIds()) {
            String targetKey = ReverseCameraController.displayTargetKey(paneId);
            if (imported.containsKey(targetKey)) continue;
            ReverseCameraController.putCompositionElementState(editor, paneId,
                    current.targetFor(paneId),
                    current.rectFor(paneId, CameraDisplayTarget.CLUSTER));
        }
        if (imported.containsKey("reverse_camera_cluster_z_0")) return;
        for (int z = 0; z < 3; z++) {
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX; cameraIndex++) {
                if (current.zOrderFor(cameraIndex, CameraDisplayTarget.CLUSTER) == z) {
                    editor.putInt("reverse_camera_cluster_z_" + z, cameraIndex);
                    break;
                }
            }
        }
    }

    private static void preserveMissingBlindHoldDurations(
            SharedPreferences.Editor editor, SharedPreferences preferences,
            Map<String, Object> imported) {
        for (String key : new String[]{
                BlindSpotOverlayController.PREF_REAR_HOLD_DURATION_SECONDS,
                BlindSpotOverlayController.PREF_FRONT_HOLD_DURATION_SECONDS}) {
            if (!imported.containsKey(key)) editor.putInt(key, holdDuration(preferences, key));
        }
    }

    private static void preserveMissingBorders(
            SharedPreferences.Editor editor, SharedPreferences preferences,
            Map<String, Object> imported) {
        for (String prefix : borderPrefixes()) {
            String width = CameraBorderSettings.widthKey(prefix);
            if (imported.containsKey(width)) continue;
            CameraBorderSettings.Border border;
            if (CameraBorderSettings.mirrorPrefix(false).equals(prefix)) {
                border = CameraBorderSettings.forMirror(preferences, false);
            } else if (CameraBorderSettings.mirrorPrefix(true).equals(prefix)) {
                border = CameraBorderSettings.forMirror(preferences, true);
            } else {
                border = CameraBorderSettings.read(preferences, prefix, null);
            }
            CameraBorderSettings.write(editor, prefix, border);
        }
    }

    private static LegacyPlacementPlan legacyPlacementPlan(
            SharedPreferences preferences, Map<String, Object> imported,
            GeometryResolver geometry, boolean preserveMirror) {
        LegacyPlacementPlan plan = new LegacyPlacementPlan();
        for (CameraProfile profile : CameraProfile.values()) {
            int currentTarget = BlindSpotOverlayController.readTarget(preferences, profile);
            String targetKey = BlindSpotOverlayController.targetKey(profile);
            int importedTarget = imported.containsKey(targetKey)
                    ? intValue(imported.get(targetKey), targetKey) : currentTarget;
            if (!imported.containsKey(targetKey)) imported.put(targetKey, currentTarget);
            for (int target : new int[]{CameraDisplayTarget.TABLET,
                    CameraDisplayTarget.CLUSTER}) {
                DisplayGeometry display = requireGeometry(geometry, target);
                plan.blind[profile.id][target] = BlindSpotOverlayController.readPlacement(
                        preferences, profile, target, display.width, display.height,
                        display.marginX, display.topMargin, display.bottomMargin);
            }
            plan.blind[profile.id][importedTarget] = importedBlindPlacement(
                    preferences, imported, profile, importedTarget, geometry);
        }
        if (!preserveMirror) {
            plan.mirror = new CameraPlacement[]{
                    RearviewMirrorSettings.placement(
                            preferences, CameraDisplayTarget.TABLET),
                    RearviewMirrorSettings.placement(
                            preferences, CameraDisplayTarget.CLUSTER)};
            int currentTarget = RearviewMirrorSettings.target(preferences);
            int importedTarget = importedMirrorTarget(imported, currentTarget);
            if (!imported.containsKey(RearviewMirrorSettings.PREF_TARGET)) {
                imported.put(RearviewMirrorSettings.PREF_TARGET,
                        currentTarget == CameraDisplayTarget.CLUSTER ? "Cluster" : "Tablet");
            }
            plan.mirror[importedTarget] = CameraPlacement.of(
                    number(imported, RearviewMirrorSettings.PREF_X) / 100.0f,
                    number(imported, RearviewMirrorSettings.PREF_Y) / 100.0f,
                    number(imported, RearviewMirrorSettings.PREF_WIDTH) / 100.0f,
                    number(imported, RearviewMirrorSettings.PREF_HEIGHT) / 100.0f);
        }
        return plan;
    }

    private static CameraPlacement importedBlindPlacement(
            SharedPreferences current, Map<String, Object> imported,
            CameraProfile profile, int target, GeometryResolver geometry) {
        DisplayGeometry display = requireGeometry(geometry, target);
        String scaleKey = BlindSpotOverlayController.scaleKey(profile);
        int scale = imported.containsKey(scaleKey)
                ? intValue(imported.get(scaleKey), scaleKey)
                : profile.rear() && imported.containsKey(BlindSpotOverlayController.PREF_SCALE)
                ? intValue(imported.get(BlindSpotOverlayController.PREF_SCALE),
                        BlindSpotOverlayController.PREF_SCALE)
                : BlindSpotOverlayController.defaultScale(profile);
        String aspectKey = BlindSpotOverlayController.frameAspectKey(profile);
        float aspect = imported.containsKey(aspectKey)
                ? floatValue(imported.get(aspectKey), aspectKey)
                : BlindSpotOverlayController.readFrameAspect(current, profile);
        float x = importedPosition(imported, profile, false);
        float y = importedPosition(imported, profile, true);
        String widthKey = BlindSpotOverlayController.placementWidthKey(profile);
        String heightKey = BlindSpotOverlayController.placementHeightKey(profile);
        Float width = imported.containsKey(widthKey) && imported.containsKey(heightKey)
                ? floatValue(imported.get(widthKey), widthKey) : null;
        Float height = width == null ? null : floatValue(imported.get(heightKey), heightKey);
        return BlindSpotOverlayController.legacyPlacement(
                profile, display.width, display.height,
                display.marginX, display.topMargin, display.bottomMargin,
                scale, aspect, x, y, width, height);
    }

    private static float importedPosition(
            Map<String, Object> imported, CameraProfile profile, boolean vertical) {
        String key = BlindSpotOverlayController.positionKey(profile, vertical);
        if (imported.containsKey(key)) return floatValue(imported.get(key), key);
        if (profile.rear()) {
            String legacy = profile.right()
                    ? BlindSpotOverlayController.PREF_RIGHT_POSITION
                    : BlindSpotOverlayController.PREF_LEFT_POSITION;
            if (imported.containsKey(legacy)) {
                return BlindSpotOverlayController.legacyPosition(
                        intValue(imported.get(legacy), legacy), vertical);
            }
        }
        return BlindSpotOverlayController.defaultPosition(profile, vertical);
    }

    private static int importedMirrorTarget(
            Map<String, Object> imported, int fallback) {
        Object value = imported.get(RearviewMirrorSettings.PREF_TARGET);
        if (!(value instanceof String)) return fallback;
        return "Cluster".equalsIgnoreCase((String) value)
                ? CameraDisplayTarget.CLUSTER : CameraDisplayTarget.TABLET;
    }

    private static final class LegacyPlacementPlan {
        final CameraPlacement[][] blind = new CameraPlacement[CameraProfile.COUNT][2];
        CameraPlacement[] mirror;

        void write(SharedPreferences.Editor editor) {
            for (CameraProfile profile : CameraProfile.values()) {
                for (int target : new int[]{CameraDisplayTarget.TABLET,
                        CameraDisplayTarget.CLUSTER}) {
                    BlindSpotOverlayController.writePlacement(
                            editor, profile, target, blind[profile.id][target]);
                }
            }
            if (mirror == null) return;
            for (int target : new int[]{CameraDisplayTarget.TABLET,
                    CameraDisplayTarget.CLUSTER}) {
                RearviewMirrorSettings.writePlacement(editor, target, mirror[target]);
            }
        }
    }

    private static Map<String, Object> effectiveCameraSettings(
            SharedPreferences p, GeometryResolver geometry) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>(DistanceWidgetStore.exportValues(p));
        out.put(MotionConfig.CELLULAR_MODE_PREF, MotionConfig.cellularMode(p));
        out.put(MotionConfig.CELLULAR_SCREEN_OFF_PREF, p.getBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF, true));
        out.put(MotionConfig.WARNING_WITH_RECORDING, p.getBoolean(MotionConfig.WARNING_WITH_RECORDING, true));
        out.putAll(RecordingWidgetStore.exportValues(p));
        out.put(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY,
                p.getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, false));
        out.put(BlindSpotOverlayController.PREF_ENABLED, bool(p, BlindSpotOverlayController.PREF_ENABLED, false));
        out.put(BlindSpotOverlayController.PREF_FRONT_ENABLED, bool(p, BlindSpotOverlayController.PREF_FRONT_ENABLED, false));
        out.put(BlindSpotOverlayController.PREF_REAR_SUPPRESS_WHILE_PANORAMA,
                BlindSpotOverlayController.readPanoramaSuppression(p, false));
        out.put(BlindSpotOverlayController.PREF_FRONT_SUPPRESS_WHILE_PANORAMA,
                BlindSpotOverlayController.readPanoramaSuppression(p, true));
        out.put(BlindSpotOverlayController.PREF_REAR_HOLD_AFTER_SHORT_TURN,
                bool(p, BlindSpotOverlayController.PREF_REAR_HOLD_AFTER_SHORT_TURN, true));
        out.put(BlindSpotOverlayController.PREF_FRONT_HOLD_AFTER_SHORT_TURN,
                bool(p, BlindSpotOverlayController.PREF_FRONT_HOLD_AFTER_SHORT_TURN, true));
        out.put(BlindSpotOverlayController.PREF_REAR_HOLD_DURATION_SECONDS,
                holdDuration(p, BlindSpotOverlayController.PREF_REAR_HOLD_DURATION_SECONDS));
        out.put(BlindSpotOverlayController.PREF_FRONT_HOLD_DURATION_SECONDS,
                holdDuration(p, BlindSpotOverlayController.PREF_FRONT_HOLD_DURATION_SECONDS));
        out.put(BlindSpotOverlayController.PREF_FRONT_TURN_REQUIRED, bool(p, BlindSpotOverlayController.PREF_FRONT_TURN_REQUIRED, true));
        out.put(BlindSpotOverlayController.PREF_REAR_SHARP_TURN_ENABLED, bool(p, BlindSpotOverlayController.PREF_REAR_SHARP_TURN_ENABLED, false));
        out.put(BlindSpotOverlayController.PREF_REAR_BSD_ONLY, bool(p, BlindSpotOverlayController.PREF_REAR_BSD_ONLY, false));
        out.put(BlindSpotOverlayController.PREF_WARNING_MODE, warningMode(p));
        out.put(BlindSpotOverlayController.PREF_CORNER_RADIUS, BlindSpotOverlayController.readCornerRadius(p));
        out.put(BlindSpotOverlayController.PREF_TRANSPARENCY_PERCENT, BlindSpotOverlayController.readTransparencyPercent(p));
        out.put(CameraBufferQuality.PREF_QUALITY, CameraBufferQuality.load(p));
        out.put(ParkingCameraSettings.PREF_ALLOW_DURING_REVERSE,
                ParkingCameraSettings.readAllowDuringReverse(p));
        out.put("parking_camera_scale_sync", bool(p, "parking_camera_scale_sync", false));
        out.put(ReverseCameraController.PREF_ENABLED,
                bool(p, ReverseCameraController.PREF_ENABLED, ReverseCameraController.DEFAULT_ENABLED));
        out.put(ClusterFullscreenController.PREF_AUTO_ENABLED, bool(p,
                ClusterFullscreenController.PREF_AUTO_ENABLED, ClusterFullscreenController.DEFAULT_AUTO_ENABLED));
        out.put(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH, bool(p,
                ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH,
                ClusterFullscreenController.DEFAULT_REVERSE_AUTO_SWITCH));
        out.put(ReverseGearSwitching.KEY, ReverseGearSwitching.read(p));
        out.put(ReverseCameraController.PREF_BACKGROUND_VISIBLE,
                ReverseCameraController.loadVisibility(p, ReverseCameraLayout.BACKGROUND_PANE_ID));
        out.put(ReverseCameraController.PREF_WIDGET_VISIBLE,
                ReverseCameraController.loadWidgetVisible(p));
        out.put(ReverseCameraController.PREF_CENTRAL_FRONT_INTEGRATED,
                ReverseCameraController.loadCentralFrontIntegrated(p));
        out.put(ReverseGuidanceSettings.PREF_REAR_DIRECTION_GUIDELINES,
                ReverseGuidanceSettings.isDirectionGuidelinesEnabled(p, false));
        out.put(ReverseGuidanceSettings.PREF_REAR_STEERING_SHIFT,
                ReverseGuidanceSettings.isCameraShiftWithSteeringEnabled(p, false));
        out.put(ReverseGuidanceSettings.PREF_FRONT_DIRECTION_GUIDELINES,
                ReverseGuidanceSettings.isDirectionGuidelinesEnabled(p, true));
        out.put(ReverseGuidanceSettings.PREF_FRONT_STEERING_SHIFT,
                ReverseGuidanceSettings.isCameraShiftWithSteeringEnabled(p, true));
        addMirror(out, p, geometry != null);

        for (CameraProfile profile : CameraProfile.values()) {
            DirectCameraCrop raw = DirectCameraCrop.load(p, profile);
            DirectCameraCrop corrected = DirectCameraCrop.loadCorrected(p, profile, raw);
            CameraDewarpConfig dewarp = CameraDewarpConfig.loadForProfile(p, profile);
            int target = BlindSpotOverlayController.readTarget(p, profile);
            CameraPlacement selectedPlacement = geometry == null
                    ? explicitBlindPlacement(p, profile, target)
                    : readBlindPlacement(p, profile, target, geometry);
            addBlind(out, profile, raw, corrected, dewarp,
                    selectedPlacement == null
                            ? BlindSpotOverlayController.readPosition(p, profile, false)
                            : selectedPlacement.x,
                    selectedPlacement == null
                            ? BlindSpotOverlayController.readPosition(p, profile, true)
                            : selectedPlacement.y,
                    BlindSpotOverlayController.readScale(p, profile),
                    target,
                    BlindSpotOverlayController.readFrameAspect(p, profile));
            if (geometry != null) addBorder(out, CameraBorderSettings.blindPrefix(profile),
                    CameraBorderSettings.forBlind(p, profile));
            if (geometry != null) addBlindPlacements(out, p, profile, geometry);
            if (selectedPlacement != null) {
                out.put(BlindSpotOverlayController.placementWidthKey(profile),
                        selectedPlacement.width);
                out.put(BlindSpotOverlayController.placementHeightKey(profile),
                        selectedPlacement.height);
            } else if (p.contains(BlindSpotOverlayController.placementWidthKey(profile))
                    && p.contains(BlindSpotOverlayController.placementHeightKey(profile))) {
                out.put(BlindSpotOverlayController.placementWidthKey(profile),
                        floatValue(p, BlindSpotOverlayController.placementWidthKey(profile), 0.0f));
                out.put(BlindSpotOverlayController.placementHeightKey(profile),
                        floatValue(p, BlindSpotOverlayController.placementHeightKey(profile), 0.0f));
            }
            addOptionalCorrectedAspect(out, p, DirectCameraCrop.correctedAspectKey(profile));
        }
        for (ParkingCameraProfile profile : ParkingCameraProfile.values()) {
            DirectCameraCrop raw = DirectCameraCrop.load(p, profile);
            DirectCameraCrop corrected = DirectCameraCrop.loadCorrected(p, profile, raw);
            addParking(out, p, profile, raw, corrected, CameraDewarpConfig.loadForParking(p, profile));
            if (geometry != null) addBorder(out, CameraBorderSettings.parkingPrefix(profile),
                    CameraBorderSettings.forParking(p, profile));
            addOptionalCorrectedAspect(out, p, DirectCameraCrop.correctedAspectKey(profile));
        }

        ReverseCameraLayout layout = ReverseCameraController.loadRawLayout(p);
        addRect(out, "reverse_camera_background_left", layout.background);
        addRect(out, "reverse_camera_widget_left", layout.widget);
        addReverseDisplayState(out, layout);
        if (geometry != null) {
            addBorder(out, CameraBorderSettings.reverseElementPrefix(
                            ReverseCameraLayout.BACKGROUND_PANE_ID),
                    CameraBorderSettings.forReverseElement(
                            p, ReverseCameraLayout.BACKGROUND_PANE_ID));
            addBorder(out, CameraBorderSettings.reverseElementPrefix(
                            ReverseCameraLayout.WIDGET_PANE_ID),
                    CameraBorderSettings.forReverseElement(
                            p, ReverseCameraLayout.WIDGET_PANE_ID));
        }
        for (ReverseCameraLayout.Pane pane : layout.panes()) {
            String prefix = "reverse_camera_" + pane.cameraIndex + "_";
            addRect(out, prefix + "left", pane.destination);
            putReverseCrop(out, p, pane.cameraIndex, false, pane.sourceCrop);
            putReverseCrop(out, p, pane.cameraIndex, true,
                    ReverseCameraController.loadCorrectedSourceCrop(p, pane.cameraIndex,
                            ReverseCameraLayout.centeredSourceCrop(pane.sourceCrop)));
            out.put(prefix + "rotation_degrees", pane.rotationDegrees);
            out.put(prefix + "display_mode", pane.displayMode);
            out.put(prefix + "mirror", pane.mirrorHorizontally);
            out.put(prefix + "visible", ReverseCameraController.loadVisibility(p, pane.cameraIndex));
            out.put("reverse_camera_z_" + pane.zOrder, pane.cameraIndex);
            putDewarp(out, "camera_dewarp_v3_reverse_" + pane.cameraIndex + "_",
                    CameraDewarpConfig.loadForReverse(p, pane.cameraIndex));
            if (geometry != null) addBorder(out,
                    CameraBorderSettings.reversePrefix(pane.cameraIndex, false),
                    CameraBorderSettings.forReverse(p, pane.cameraIndex, false));
        }
        ReverseCameraLayout front = ReverseCameraController.loadFrontRawLayout(p);
        for (int index : new int[]{ReverseCameraLayout.REAR_CAMERA_INDEX,
                ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX}) {
            ReverseCameraLayout.Pane pane = front.pane(index);
            String prefix = "reverse_camera_front_" + index + "_";
            putReverseFrontCrop(out, p, index, false, pane.sourceCrop);
            putReverseFrontCrop(out, p, index, true,
                    ReverseCameraController.loadFrontCorrectedSourceCrop(p, index));
            out.put(prefix + "rotation_degrees", pane.rotationDegrees);
            out.put(prefix + "display_mode", pane.displayMode);
            out.put(prefix + "mirror", pane.mirrorHorizontally);
            out.put(prefix + "integrated", ReverseCameraController.loadFrontIntegrated(p, index));
            putDewarp(out, "camera_dewarp_v3_reverse_front_" + index + "_",
                    CameraDewarpConfig.loadForReverseFront(p, index));
            if (geometry != null) addBorder(out,
                    CameraBorderSettings.reversePrefix(index, true),
                    CameraBorderSettings.forReverse(p, index, true));
        }
        return out;
    }

    private static void addReverseDisplayState(
            Map<String, Object> out, ReverseCameraLayout layout) {
        for (int paneId : reverseCompositionPaneIds()) {
            out.put(ReverseCameraController.displayTargetKey(paneId), layout.targetFor(paneId));
            addRect(out, ReverseCameraController.clusterGeometryPrefix(paneId) + "left",
                    layout.rectFor(paneId, CameraDisplayTarget.CLUSTER));
        }
        for (int z = 0; z < 3; z++) {
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX; cameraIndex++) {
                if (layout.zOrderFor(cameraIndex, CameraDisplayTarget.CLUSTER) == z) {
                    out.put("reverse_camera_cluster_z_" + z, cameraIndex);
                    break;
                }
            }
        }
    }

    private static int[] reverseCompositionPaneIds() {
        return new int[]{ReverseCameraLayout.BACKGROUND_PANE_ID,
                ReverseCameraLayout.WIDGET_PANE_ID,
                ReverseCameraLayout.REAR_CAMERA_INDEX,
                ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX};
    }

    private static int holdDuration(SharedPreferences preferences, String key) {
        int duration = intValue(preferences, key,
                BlindSpotOverlayController.DEFAULT_HOLD_DURATION_SECONDS);
        return Math.max(BlindCameraHold.MIN_DURATION_SECONDS,
                Math.min(BlindCameraHold.MAX_DURATION_SECONDS, duration));
    }

    private static CameraPlacement readBlindPlacement(
            SharedPreferences preferences, CameraProfile profile,
            int target, GeometryResolver geometry) {
        DisplayGeometry display = requireGeometry(geometry, target);
        return BlindSpotOverlayController.readPlacement(
                preferences, profile, target, display.width, display.height,
                display.marginX, display.topMargin, display.bottomMargin);
    }

    private static CameraPlacement explicitBlindPlacement(
            SharedPreferences preferences, CameraProfile profile, int target) {
        String x = BlindSpotOverlayController.placementKey(
                profile, target, BlindSpotOverlayController.PLACEMENT_X);
        String y = BlindSpotOverlayController.placementKey(
                profile, target, BlindSpotOverlayController.PLACEMENT_Y);
        String width = BlindSpotOverlayController.placementKey(
                profile, target, BlindSpotOverlayController.PLACEMENT_WIDTH);
        String height = BlindSpotOverlayController.placementKey(
                profile, target, BlindSpotOverlayController.PLACEMENT_HEIGHT);
        if (!preferences.contains(x) || !preferences.contains(y)
                || !preferences.contains(width) || !preferences.contains(height)) return null;
        try {
            return CameraPlacement.of(
                    preferences.getFloat(x, 0.0f), preferences.getFloat(y, 0.0f),
                    preferences.getFloat(width, 0.0f), preferences.getFloat(height, 0.0f));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static void addBlind(Map<String, Object> out, CameraProfile profile,
            DirectCameraCrop raw, DirectCameraCrop corrected, CameraDewarpConfig dewarp,
            float x, float y, int scale, int target, float aspect) {
        for (int field = 0; field < 8; field++) out.put(DirectCameraCrop.preferenceKey(profile, field), cropField(raw, field));
        String correctedPrefix = "direct_crop_v3_corrected_" + profile.id + "_";
        out.put(correctedPrefix + "left", corrected.left); out.put(correctedPrefix + "top", corrected.top);
        out.put(correctedPrefix + "width", corrected.width); out.put(correctedPrefix + "height", corrected.height);
        out.put(BlindSpotOverlayController.positionKey(profile, false), x);
        out.put(BlindSpotOverlayController.positionKey(profile, true), y);
        out.put(BlindSpotOverlayController.scaleKey(profile), scale);
        out.put(BlindSpotOverlayController.targetKey(profile), target);
        out.put(BlindSpotOverlayController.frameAspectKey(profile), aspect);
        putDewarp(out, "camera_dewarp_v3_overlay_" + profile.wireName + "_", dewarp);
    }

    private static void addBlindPlacements(
            Map<String, Object> out, SharedPreferences preferences,
            CameraProfile profile, GeometryResolver geometry) {
        for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
            DisplayGeometry display = requireGeometry(geometry, target);
            CameraPlacement placement = BlindSpotOverlayController.readPlacement(
                    preferences, profile, target, display.width, display.height,
                    display.marginX, display.topMargin, display.bottomMargin);
            out.put(BlindSpotOverlayController.placementKey(
                    profile, target, BlindSpotOverlayController.PLACEMENT_X), placement.x);
            out.put(BlindSpotOverlayController.placementKey(
                    profile, target, BlindSpotOverlayController.PLACEMENT_Y), placement.y);
            out.put(BlindSpotOverlayController.placementKey(
                    profile, target, BlindSpotOverlayController.PLACEMENT_WIDTH), placement.width);
            out.put(BlindSpotOverlayController.placementKey(
                    profile, target, BlindSpotOverlayController.PLACEMENT_HEIGHT), placement.height);
        }
    }

    /** v2's active independent Mirror group; local hide/preset state is never exported. */
    private static void addMirror(
            Map<String, Object> out, SharedPreferences preferences, boolean includeBothDisplays) {
        RearviewMirrorSettings.Settings value = new RearviewMirrorSettings(preferences).load();
        out.put(RearviewMirrorSettings.PREF_ENABLED, value.enabled);
        out.put(RearviewMirrorSettings.PREF_SUPPRESS_WHILE_PANORAMA,
                RearviewMirrorSettings.suppressWhilePanorama(preferences));
        out.put(RearviewMirrorSettings.PREF_TARGET,
                value.target == RearviewMirrorSettings.TARGET_CLUSTER ? "Cluster" : "Tablet");
        out.put(RearviewMirrorSettings.PREF_X, value.placement.x * 100.0f);
        out.put(RearviewMirrorSettings.PREF_Y, value.placement.y * 100.0f);
        out.put(RearviewMirrorSettings.PREF_WIDTH, value.placement.width * 100.0f);
        out.put(RearviewMirrorSettings.PREF_HEIGHT, value.placement.height * 100.0f);
        out.put(RearviewMirrorSettings.PREF_BORDER_DP, value.borderDp);
        out.put(RearviewMirrorSettings.PREF_BORDER_ARGB, value.borderArgb);
        if (includeBothDisplays) {
            addBorder(out, CameraBorderSettings.mirrorPrefix(false),
                    CameraBorderSettings.forMirror(preferences, false));
            addBorder(out, CameraBorderSettings.mirrorPrefix(true),
                    CameraBorderSettings.forMirror(preferences, true));
            for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
                CameraPlacement placement = RearviewMirrorSettings.placement(preferences, target);
                out.put(RearviewMirrorSettings.placementKey(
                        target, RearviewMirrorSettings.PLACEMENT_X), placement.x * 100.0f);
                out.put(RearviewMirrorSettings.placementKey(
                        target, RearviewMirrorSettings.PLACEMENT_Y), placement.y * 100.0f);
                out.put(RearviewMirrorSettings.placementKey(
                        target, RearviewMirrorSettings.PLACEMENT_WIDTH), placement.width * 100.0f);
                out.put(RearviewMirrorSettings.placementKey(
                        target, RearviewMirrorSettings.PLACEMENT_HEIGHT), placement.height * 100.0f);
            }
        }
        addMirrorCalibration(out, value.calibration);
        out.put(RearviewMirrorSettings.PREF_FRONT_INTEGRATED, value.frontIntegrated);
        out.put(RearviewMirrorSettings.PREF_SHOW_FRONT, value.showFront);
        addMirrorCalibration(out, value.frontCalibration,
                "mirror_front_original_", "mirror_front_corrected_", "mirror_front_");
    }

    private static void addBorder(
            Map<String, Object> out, String prefix, CameraBorderSettings.Border border) {
        out.put(CameraBorderSettings.widthKey(prefix), border.borderDp);
        out.put(CameraBorderSettings.colorKey(prefix), border.borderArgb);
    }

    private static void addMirrorCalibration(
            Map<String, Object> out, RearviewMirrorSettings.Calibration value) {
        addMirrorCalibration(out, value,
                "mirror_original_", "mirror_corrected_", "mirror_");
    }

    private static void addMirrorCalibration(
            Map<String, Object> out, RearviewMirrorSettings.Calibration value,
            String rawPrefix, String correctedPrefix, String valuePrefix) {
        out.put(rawPrefix + "x", value.raw.x * 100.0f);
        out.put(rawPrefix + "y", value.raw.y * 100.0f);
        out.put(rawPrefix + "width", value.raw.width * 100.0f);
        out.put(rawPrefix + "height", value.raw.height * 100.0f);
        out.put(valuePrefix + "correction", value.enabled);
        out.put(valuePrefix + "fov", value.fovDegrees);
        out.put(valuePrefix + "projection", value.projection);
        putCorrectionControls(out, valuePrefix, value.strengthPercent, value.preciseFovDegrees);
        out.put(correctedPrefix + "x", value.corrected.x * 100.0f);
        out.put(correctedPrefix + "y", value.corrected.y * 100.0f);
        out.put(correctedPrefix + "width", value.corrected.width * 100.0f);
        out.put(correctedPrefix + "height", value.corrected.height * 100.0f);
        out.put(valuePrefix + "mirrored", value.mirrored);
        out.put(valuePrefix + "output_mode", value.rotationMode);
        out.put(valuePrefix + "rotation", value.rotationDegrees);
    }

    private static void addParking(Map<String, Object> out, SharedPreferences p,
            ParkingCameraProfile profile, DirectCameraCrop raw, DirectCameraCrop corrected,
            CameraDewarpConfig dewarp) {
        String prefix = "parking_camera_" + profile.wireName.toLowerCase(java.util.Locale.US) + "_";
        ParkingCameraSettings.Rule rule = ParkingCameraSettings.readRule(p, profile);
        out.put(prefix + "enabled", rule.enabled); out.put(prefix + "add_central", rule.addCentral);
        int[] defaultScale = {
                CameraDefaults.parkingScalePercent(), CameraDefaults.parkingScalePercent(),
                CameraDefaults.parkingScalePercent(), CameraDefaults.parkingScalePercent(),
                CameraDefaults.parkingScalePercent(), CameraDefaults.parkingScalePercent(),
                CameraDefaults.parkingScalePercent(), CameraDefaults.parkingScalePercent()};
        float[] defaultX = {0.0f, 0.5f, 1.0f, 1.0f, 0.5f, 0.0f, 0.0f, 1.0f};
        float[] defaultY = {0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f, 0.5f, 0.5f};
        out.put(prefix + "scale", intValue(p, prefix + "scale", defaultScale[profile.id]));
        out.put(prefix + "x", floatValue(p, prefix + "x", defaultX[profile.id]));
        out.put(prefix + "y", floatValue(p, prefix + "y", defaultY[profile.id]));
        for (int field = 0; field < 8; field++) out.put(parkingCropKey(profile, field), cropField(raw, field));
        String correctedPrefix = "parking_direct_crop_v1_" + profile.wireName.toLowerCase(java.util.Locale.US) + "_corrected_";
        out.put(correctedPrefix + "x", corrected.left); out.put(correctedPrefix + "y", corrected.top);
        out.put(correctedPrefix + "width", corrected.width); out.put(correctedPrefix + "height", corrected.height);
        putDewarp(out, "camera_dewarp_v3_parking_" + profile.wireName.toLowerCase(java.util.Locale.US) + "_", dewarp);
    }

    private static Object cropField(DirectCameraCrop crop, int field) {
        switch (field) {
            case 0: return crop.left; case 1: return crop.top; case 2: return crop.width; case 3: return crop.height;
            case 4: return crop.aspectMode; case 5: return crop.rotationDegrees; case 6: return crop.rotationMode;
            case 7: return crop.mirrorHorizontally; default: throw new IllegalArgumentException("crop field");
        }
    }

    private static void addOptionalCorrectedAspect(
            Map<String, Object> out, SharedPreferences preferences, String key) {
        if (!preferences.contains(key)) return;
        try {
            int value = preferences.getInt(key, -1);
            if (value == DirectCameraCrop.ASPECT_FREE) out.put(key, value);
        } catch (RuntimeException ignored) {
            // Invalid optional markers are omitted from exports and fail closed on import.
        }
    }

    private static String parkingCropKey(ParkingCameraProfile profile, int field) {
        String prefix = "parking_direct_crop_v1_"
                + profile.wireName.toLowerCase(java.util.Locale.US) + "_";
        switch (field) {
            case 0: return prefix + "x";
            case 1: return prefix + "y";
            case 2: return prefix + "width";
            case 3: return prefix + "height";
            case 4: return prefix + "aspect";
            case 5: return prefix + "rotation";
            case 6: return prefix + "rotation_mode";
            case 7: return prefix + "mirror";
            default: throw new IllegalArgumentException("crop field");
        }
    }

    private static void putReverseCrop(Map<String, Object> out, SharedPreferences p,
            int index, boolean corrected, ReverseCameraLayout.Rect rect) {
        String prefix = corrected
                ? "reverse_camera_" + index + "_corrected_v3_crop_left"
                : ReverseCameraController.sourceCropKey(index, "left", false);
        String base = prefix.substring(0, prefix.length() - 4);
        out.put(base + "left", rect.left); out.put(base + "top", rect.top);
        out.put(base + "width", rect.width); out.put(base + "height", rect.height);
    }

    private static void putReverseFrontCrop(Map<String, Object> out, SharedPreferences p,
            int index, boolean corrected, ReverseCameraLayout.Rect rect) {
        String base = "reverse_camera_front_" + index + "_" + (corrected ? "corrected_crop_" : "crop_");
        out.put(base + "left", rect.left); out.put(base + "top", rect.top);
        out.put(base + "width", rect.width); out.put(base + "height", rect.height);
    }

    private static void addRect(Map<String, Object> out, String leftKey, ReverseCameraLayout.Rect rect) {
        String prefix = leftKey.substring(0, leftKey.length() - "left".length());
        out.put(prefix + "left", rect.left); out.put(prefix + "top", rect.top);
        out.put(prefix + "width", rect.width); out.put(prefix + "height", rect.height);
    }

    private static void putDewarp(Map<String, Object> out, String prefix, CameraDewarpConfig value) {
        out.put(prefix + "enabled", value.enabled); out.put(prefix + "fov", value.fovDegrees);
        out.put(prefix + "projection", value.projection);
        putCorrectionControls(out, prefix, value.strengthPercent, value.preciseFovDegrees);
    }

    private static void putCorrectionControls(Map<String, Object> out, String prefix, int strength, float precise) {
        out.put(prefix + "strength_percent", strength);
        if (!Float.isNaN(precise)) out.put(prefix + "fov_precise", precise);
    }

    private static Map<String, Object> cameraSettingsMap(Map<String, Object> parsed) {
        int parsedVersion = presetVersion(parsed);
        if (!SCHEMA.equals(parsed.get("schema"))
                || parsedVersion < LEGACY_VERSION || parsedVersion > VERSION) {
            throw new IllegalArgumentException("unsupported camera preset schema");
        }
        Object value = parsed.get(SETTINGS);
        if (!(value instanceof Map)) throw new IllegalArgumentException("camera settings missing");
        Map<?, ?> source = (Map<?, ?>) value;
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String)) throw new IllegalArgumentException("invalid camera key");
            result.put((String) entry.getKey(), entry.getValue());
        }
        for (String key : result.keySet()) {
            if (!cameraPresetKeys().contains(key)) {
                throw new IllegalArgumentException("unexpected camera preset field");
            }
        }
        for (String key : cameraPresetKeys()) {
            if (!result.containsKey(key) && !isOptionalCameraPresetKey(key, parsedVersion)) {
                throw new IllegalArgumentException("incomplete camera preset");
            }
        }
        return result;
    }

    private static void validateCameraSettings(Map<String, Object> values, int version) {
        for (String key : values.keySet()) {
            if (!cameraPresetKeys().contains(key)) {
                throw new IllegalArgumentException("unexpected camera preset field");
            }
        }
        for (String key : cameraPresetKeys()) {
            if (!values.containsKey(key) && !isOptionalCameraPresetKey(key, version)) {
                throw new IllegalArgumentException("incomplete camera preset");
            }
        }
        for (Map.Entry<String, Object> entry : values.entrySet()) validateCameraValue(entry.getKey(), entry.getValue());
        if (version < AUTO_SHOW_VERSION && (values.containsKey(RearBlindSettings.AUTO)
                || values.containsKey(RearBlindSettings.HOLD))) {
            throw new IllegalArgumentException("rear auto-show requires preset v10");
        }
        if (Boolean.TRUE.equals(values.get(RearBlindSettings.AUTO))
                && Boolean.TRUE.equals(values.get(BlindSpotOverlayController.PREF_ENABLED))
                && Boolean.TRUE.equals(values.get(BlindSpotOverlayController.PREF_REAR_BSD_ONLY))) {
            throw new IllegalArgumentException("rear auto-show conflicts with filtered turn display");
        }
        requireBorderPairs(values);
        requireMirror(values, version);
        for (CameraProfile profile : CameraProfile.values()) {
            String key = DirectCameraCrop.preferenceKey(profile, 0);
            requireCrop(values, key, profile, false);
            requireCorrected(values, "direct_crop_v3_corrected_" + profile.id + "_", profile, false);
            requireDewarp(values, "camera_dewarp_v3_overlay_" + profile.wireName + "_");
            requireBlindPlacement(values, profile, version);
        }
        for (ParkingCameraProfile profile : ParkingCameraProfile.values()) {
            String prefix = "parking_direct_crop_v1_" + profile.wireName.toLowerCase(java.util.Locale.US) + "_";
            requireParkingCrop(values, prefix, false);
            requireParkingCrop(values, prefix + "corrected_", true);
            requireDewarp(values, "camera_dewarp_v3_parking_"
                    + profile.wireName.toLowerCase(java.util.Locale.US) + "_");
        }
        for (int index : new int[]{1, 2, 3}) {
            String prefix = "reverse_camera_" + index + "_";
            requireRect(values, prefix, true);
            requireRect(values, ReverseCameraController.sourceCropKey(index, "left", false).substring(0,
                    ReverseCameraController.sourceCropKey(index, "left", false).length() - 4), false);
            requireRect(values, "reverse_camera_" + index + "_corrected_v3_crop_", false);
            requireDewarp(values, "camera_dewarp_v3_reverse_" + index + "_");
        }
        for (int index : new int[]{1, 2, 3}) {
            if (index == ReverseCameraLayout.REAR_CAMERA_INDEX
                    && !values.containsKey("reverse_camera_front_1_crop_left")) {
                continue;
            }
            requireRect(values, "reverse_camera_front_" + index + "_crop_", false);
            requireRect(values, "reverse_camera_front_" + index + "_corrected_crop_", false);
            requireDewarp(values, "camera_dewarp_v3_reverse_front_" + index + "_");
        }
        requireRect(values, "reverse_camera_background_", true);
        requireRect(values, "reverse_camera_widget_", true);
        requireReverseZOrder(values);
        requireReverseDisplayState(values);
    }

    private static void requireReverseDisplayState(Map<String, Object> values) {
        for (int paneId : reverseCompositionPaneIds()) {
            String targetKey = ReverseCameraController.displayTargetKey(paneId);
            String prefix = ReverseCameraController.clusterGeometryPrefix(paneId);
            String[] keys = {targetKey, prefix + "left", prefix + "top",
                    prefix + "width", prefix + "height"};
            int present = 0;
            for (String key : keys) if (values.containsKey(key)) present++;
            if (present != 0 && present != keys.length) {
                throw new IllegalArgumentException("incomplete reverse display placement");
            }
            if (present == 0) continue;
            if (paneId == ReverseCameraLayout.WIDGET_PANE_ID) {
                float x = number(values, prefix + "left");
                float y = number(values, prefix + "top");
                float width = number(values, prefix + "width");
                float height = number(values, prefix + "height");
                if (x < 0 || y < 0 || width < ReverseCameraLayout.MIN_WIDGET_WIDTH
                        || height < ReverseCameraLayout.MIN_WIDGET_HEIGHT
                        || x + width > 1 || y + height > 1) {
                    throw new IllegalArgumentException("invalid reverse widget cluster geometry");
                }
            } else {
                requireRect(values, prefix, true);
            }
        }
        int presentZ = 0;
        for (int z = 0; z < 3; z++) {
            if (values.containsKey("reverse_camera_cluster_z_" + z)) presentZ++;
        }
        if (presentZ != 0 && presentZ != 3) {
            throw new IllegalArgumentException("incomplete reverse cluster z-order");
        }
        if (presentZ == 3) requireReverseClusterZOrder(values);
    }

    private static void requireReverseZOrder(Map<String, Object> values) {
        boolean[] zSeen = new boolean[4];
        for (int z = 0; z < 3; z++) {
            String key = "reverse_camera_z_" + z;
            int camera = values.containsKey(key) ? integer(values, key) : z + 1;
            if (camera < 1 || camera > 3) throw new IllegalArgumentException("invalid z order");
            if (zSeen[camera]) throw new IllegalArgumentException("duplicate reverse z order");
            zSeen[camera] = true;
        }
    }

    private static void requireReverseClusterZOrder(Map<String, Object> values) {
        boolean[] zSeen = new boolean[4];
        for (int z = 0; z < 3; z++) {
            int camera = integer(values, "reverse_camera_cluster_z_" + z);
            if (camera < ReverseCameraLayout.REAR_CAMERA_INDEX
                    || camera > ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX
                    || zSeen[camera]) {
                throw new IllegalArgumentException("invalid reverse cluster z-order");
            }
            zSeen[camera] = true;
        }
    }

    private static void validateCameraValue(String key, Object value) {
        if (RecordingWidgetStore.transferKeys().contains(key)) {
            if (isBooleanKey(key)) {
                if (!(value instanceof Boolean)) throw new IllegalArgumentException("boolean required: " + key);
            } else if (isIntegerKey(key)) {
                int number = intValue(value, key);
                if (key.equals("record_widget_size")) requireRange(number, 24, 160, key);
                if (key.equals("record_widget_transparency")) requireRange(number, 0, 100, key);
                if (key.equals("record_widget_border_width")) requireRange(number, 0, 16, key);
            } else {
                floatValue(value, key);
                requireRange(((Number) value).doubleValue(), 0, 1, key);
            }
            return;
        }
        if (SteeringKeyTraining.KEY.equals(key)) {
            if (!(value instanceof String)) throw new IllegalArgumentException("invalid steering key training");
            SteeringKeyTraining.decode((String) value);
            return;
        }
        if (DistanceWidgetStore.transferKeys().contains(key)) { DistanceWidgetStore.validateTransfer(key, value); return; }
        if (value == null || value == JSONObject.NULL) throw new IllegalArgumentException("null camera value");
        if (isStringKey(key)) {
            if (!(value instanceof String)
                    || (!RearviewMirrorSettings.PREF_TARGET.equals(key)
                    || !("Tablet".equalsIgnoreCase((String) value)
                    || "Cluster".equalsIgnoreCase((String) value)))) {
                throw new IllegalArgumentException("string required: " + key);
            }
            return;
        }
        if (isBooleanKey(key)) { if (!(value instanceof Boolean)) throw new IllegalArgumentException("boolean required: " + key); return; }
        if (isIntegerKey(key)) {
            int number = intValue(value, key);
            if (key.equals(MotionConfig.CELLULAR_MODE_PREF)) requireRange(number, 0, 2, key);
            if (key.equals(ReverseGearSwitching.KEY)) ReverseGearSwitching.validate(number);
            if (key.endsWith("_strength_percent")) requireRange(number, 1, 100, key);
            if ((key.endsWith("_scale") || key.endsWith("_scale_percent"))
                    && (number < BlindSpotOverlayController.MIN_SCALE_PERCENT
                    || number > BlindSpotOverlayController.MAX_SCALE_PERCENT)) throw new IllegalArgumentException("invalid scale");
            if (key.endsWith("_target") && !CameraDisplayTarget.isValid(number)) throw new IllegalArgumentException("invalid display target");
            if (key.equals(BlindSpotOverlayController.PREF_CORNER_RADIUS)
                    && (number < 0 || number > BlindSpotOverlayController.MAX_CORNER_RADIUS_DP)) throw new IllegalArgumentException("invalid corner radius");
            if (key.equals(RearBlindSettings.HOLD)) requireRange(number, 0, RearBlindSettings.MAX_HOLD, key);
            if (isBlindHoldDurationKey(key)
                    && (number < BlindCameraHold.MIN_DURATION_SECONDS
                    || number > BlindCameraHold.MAX_DURATION_SECONDS)) {
                throw new IllegalArgumentException("invalid blind hold duration");
            }
            if (key.equals(BlindSpotOverlayController.PREF_TRANSPARENCY_PERCENT)
                    && (number < 0 || number > 100)) throw new IllegalArgumentException("invalid transparency");
            if (key.equals(CameraBufferQuality.PREF_QUALITY) && !CameraBufferQuality.isValid(number)) throw new IllegalArgumentException("invalid quality");
            if (key.equals(BlindSpotOverlayController.PREF_WARNING_MODE)
                    && (number < CameraShellProtocol.WARNING_MODE_OFF || number > CameraShellProtocol.WARNING_MODE_PULSE)) throw new IllegalArgumentException("invalid warning mode");
            if (key.endsWith("_rotation_degrees") && !CameraRotation.isValid(number)) throw new IllegalArgumentException("invalid rotation");
            if (key.endsWith("_display_mode") && !ReverseCameraLayout.isValidDisplayMode(number)) throw new IllegalArgumentException("invalid display mode");
            if (key.startsWith("reverse_camera_z_") && (number < 1 || number > 3)) throw new IllegalArgumentException("invalid z order");
            if (key.startsWith("reverse_camera_cluster_z_")
                    && (number < ReverseCameraLayout.REAR_CAMERA_INDEX
                    || number > ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX)) {
                throw new IllegalArgumentException("invalid cluster z order");
            }
            if (key.endsWith("_border_width")
                    && (number < CameraBorderSettings.MIN_DP
                    || number > CameraBorderSettings.MAX_DP)) {
                throw new IllegalArgumentException("invalid border width");
            }
            if (key.endsWith("_border_color") && (number >>> 24) != 0xFF) {
                throw new IllegalArgumentException("border color must be opaque ARGB");
            }
            return;
        }
        float number = floatValue(value, key);
        if (key.endsWith("_fov_precise")) requireRange(number,
                CameraDewarpConfig.MIN_FOV_DEGREES, CameraDewarpConfig.MAX_FOV_DEGREES, key);
        if (key.startsWith("mirror_")
                && (key.endsWith("_x") || key.endsWith("_y") || key.endsWith("_width")
                || key.endsWith("_height"))
                && (number < 0.0f || number > 100.0f)) {
            throw new IllegalArgumentException("invalid mirror geometry");
        }
        if (isBlindPlacementKey(key) && (number < 0.0f || number > 1.0f)) {
            throw new IllegalArgumentException("invalid blind placement");
        }
        if (!key.startsWith("mirror_") && (key.endsWith("_x") || key.endsWith("_y"))
                && (number < 0.0f || number > 1.0f)) throw new IllegalArgumentException("invalid position");
        if (key.endsWith("_frame_aspect") && (!(number > 0.0f) || number > 100.0f)) throw new IllegalArgumentException("invalid frame aspect");
    }

    private static void requireCrop(Map<String, Object> values, String firstKey,
            CameraProfile profile, boolean parking) {
        String prefix = firstKey.substring(0, firstKey.length() - "x".length());
        DirectCameraCrop.requireNormalized(number(values, prefix + "x"), number(values, prefix + "y"),
                number(values, prefix + "width"), number(values, prefix + "height"),
                integer(values, prefix + "aspect"), integer(values, prefix + "rotation"),
                integer(values, prefix + "rotation_mode"));
        if (!(values.get(prefix + "mirror") instanceof Boolean)) throw new IllegalArgumentException("crop mirror required");
    }

    private static void requireMirror(Map<String, Object> values, int version) {
        boolean present = values.containsKey(RearviewMirrorSettings.PREF_ENABLED);
        if (!present) {
            // v1 presets predate the independent rear Mirror group, while a
            // newer partial file may still carry optional front fields.
            requireOptionalFrontMirrorCalibration(values);
            return;
        }

        String[] required = {
                RearviewMirrorSettings.PREF_ENABLED,
                RearviewMirrorSettings.PREF_X, RearviewMirrorSettings.PREF_Y,
                RearviewMirrorSettings.PREF_WIDTH, RearviewMirrorSettings.PREF_HEIGHT,
                RearviewMirrorSettings.PREF_BORDER_DP,
                RearviewMirrorSettings.PREF_BORDER_ARGB};
        for (String key : required) {
            if (!values.containsKey(key)) throw new IllegalArgumentException("incomplete mirror group");
        }
        requireMirrorCalibrationKeys(values, "mirror_", "incomplete mirror group");
        if (values.containsKey(RearviewMirrorSettings.PREF_TARGET)) {
            String target = (String) values.get(RearviewMirrorSettings.PREF_TARGET);
            if (!"Tablet".equalsIgnoreCase(target) && !"Cluster".equalsIgnoreCase(target)) {
                throw new IllegalArgumentException("invalid mirror target");
            }
        } else if (version >= LEGACY_GEOMETRY_VERSION) {
            throw new IllegalArgumentException("incomplete mirror group");
        }
        float x = number(values, RearviewMirrorSettings.PREF_X) / 100.0f;
        float y = number(values, RearviewMirrorSettings.PREF_Y) / 100.0f;
        float width = number(values, RearviewMirrorSettings.PREF_WIDTH) / 100.0f;
        float height = number(values, RearviewMirrorSettings.PREF_HEIGHT) / 100.0f;
        if (width < CameraPlacement.MIN_SIZE || height < CameraPlacement.MIN_SIZE) {
            throw new IllegalArgumentException("mirror placement below minimum");
        }
        CameraPlacement.of(x, y, width, height);
        if (integer(values, RearviewMirrorSettings.PREF_BORDER_DP)
                < RearviewMirrorSettings.MIN_BORDER_DP
                || integer(values, RearviewMirrorSettings.PREF_BORDER_DP)
                > RearviewMirrorSettings.MAX_BORDER_DP) {
            throw new IllegalArgumentException("invalid mirror border");
        }
        if (version >= LEGACY_GEOMETRY_VERSION) {
            for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
                CameraPlacement.of(
                        number(values, RearviewMirrorSettings.placementKey(
                                target, RearviewMirrorSettings.PLACEMENT_X)) / 100.0f,
                        number(values, RearviewMirrorSettings.placementKey(
                                target, RearviewMirrorSettings.PLACEMENT_Y)) / 100.0f,
                        number(values, RearviewMirrorSettings.placementKey(
                                target, RearviewMirrorSettings.PLACEMENT_WIDTH)) / 100.0f,
                        number(values, RearviewMirrorSettings.placementKey(
                                target, RearviewMirrorSettings.PLACEMENT_HEIGHT)) / 100.0f);
            }
        }
        requireMirrorCalibration(values, "mirror_original_", "mirror_corrected_", "mirror_");
        requireOptionalFrontMirrorCalibration(values);
    }

    private static void requireOptionalFrontMirrorCalibration(Map<String, Object> values) {
        boolean present = false;
        for (String suffix : MIRROR_CALIBRATION_SUFFIXES) {
            present |= values.containsKey("mirror_front_" + suffix);
        }
        if (!present) return;
        requireMirrorCalibrationKeys(
                values, "mirror_front_", "incomplete front mirror calibration");
        requireMirrorCalibration(values, "mirror_front_original_",
                "mirror_front_corrected_", "mirror_front_");
    }

    private static void requireMirrorCalibrationKeys(
            Map<String, Object> values, String prefix, String error) {
        for (String suffix : MIRROR_CALIBRATION_SUFFIXES) {
            if (!values.containsKey(prefix + suffix)) throw new IllegalArgumentException(error);
        }
    }

    private static void addMirrorCalibrationKeys(Set<String> keys, String prefix) {
        for (String suffix : MIRROR_CALIBRATION_SUFFIXES) keys.add(prefix + suffix);
    }

    private static void requireMirrorCalibration(
            Map<String, Object> values, String rawPrefix, String correctedPrefix,
            String valuePrefix) {
        CameraPlacement.source(number(values, rawPrefix + "x") / 100.0f,
                number(values, rawPrefix + "y") / 100.0f,
                number(values, rawPrefix + "width") / 100.0f,
                number(values, rawPrefix + "height") / 100.0f);
        CameraPlacement.source(number(values, correctedPrefix + "x") / 100.0f,
                number(values, correctedPrefix + "y") / 100.0f,
                number(values, correctedPrefix + "width") / 100.0f,
                number(values, correctedPrefix + "height") / 100.0f);
        int fov = integer(values, valuePrefix + "fov");
        int projection = integer(values, valuePrefix + "projection");
        if (fov < CameraDewarpConfig.MIN_FOV_DEGREES || fov > CameraDewarpConfig.MAX_FOV_DEGREES
                || !CameraDewarpConfig.isValidProjection(projection)) {
            throw new IllegalArgumentException("invalid mirror calibration");
        }
        int mode = integer(values, valuePrefix + "output_mode");
        int rotation = integer(values, valuePrefix + "rotation");
        if (!CameraRotation.isValidMode(mode) || !CameraRotation.isValid(rotation)) {
            throw new IllegalArgumentException("invalid mirror output");
        }
    }

    private static void requireBlindPlacement(
            Map<String, Object> values, CameraProfile profile, int version) {
        if (version >= LEGACY_GEOMETRY_VERSION) {
            for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
                CameraPlacement.of(
                        number(values, BlindSpotOverlayController.placementKey(
                                profile, target, BlindSpotOverlayController.PLACEMENT_X)),
                        number(values, BlindSpotOverlayController.placementKey(
                                profile, target, BlindSpotOverlayController.PLACEMENT_Y)),
                        number(values, BlindSpotOverlayController.placementKey(
                                profile, target, BlindSpotOverlayController.PLACEMENT_WIDTH)),
                        number(values, BlindSpotOverlayController.placementKey(
                                profile, target, BlindSpotOverlayController.PLACEMENT_HEIGHT)));
            }
        }
        String widthKey = BlindSpotOverlayController.placementWidthKey(profile);
        String heightKey = BlindSpotOverlayController.placementHeightKey(profile);
        boolean hasWidth = values.containsKey(widthKey);
        boolean hasHeight = values.containsKey(heightKey);
        if (!hasWidth && !hasHeight) return; // v1 anchor/scale representation
        if (!hasWidth || !hasHeight) {
            throw new IllegalArgumentException("incomplete blind placement");
        }
        CameraPlacement.of(
                number(values, BlindSpotOverlayController.positionKey(profile, false)),
                number(values, BlindSpotOverlayController.positionKey(profile, true)),
                number(values, widthKey), number(values, heightKey));
    }

    private static void requireCorrected(Map<String, Object> values, String prefix,
            CameraProfile profile, boolean parking) {
        int rawAspect = profile == null ? DirectCameraCrop.ASPECT_FREE : integer(values,
                DirectCameraCrop.preferenceKey(profile, 4));
        String marker = prefix + "aspect";
        if (values.containsKey(marker)
                && integer(values, marker) != DirectCameraCrop.ASPECT_FREE) {
            throw new IllegalArgumentException("corrected geometry marker must be FREE");
        }
        int aspect = values.containsKey(marker) ? integer(values, marker) : rawAspect;
        requireCorrectedGeometry(values, prefix, aspect, profile == null ? 0 : integer(values,
                DirectCameraCrop.preferenceKey(profile, 5)), profile == null ? 0 : integer(values,
                DirectCameraCrop.preferenceKey(profile, 6)));
    }

    private static void requireParkingCrop(Map<String, Object> values, String prefix, boolean corrected) {
        if (corrected) {
            String marker = prefix + "aspect";
            if (values.containsKey(marker)
                    && integer(values, marker) != DirectCameraCrop.ASPECT_FREE) {
                throw new IllegalArgumentException("corrected geometry marker must be FREE");
            }
            DirectCameraCrop.requireNormalized(number(values, prefix + "x"), number(values, prefix + "y"),
                    number(values, prefix + "width"), number(values, prefix + "height"),
                    DirectCameraCrop.ASPECT_FREE, 0, CameraRotation.MODE_FIT);
            return;
        }
        DirectCameraCrop.requireNormalized(number(values, prefix + "x"), number(values, prefix + "y"),
                number(values, prefix + "width"), number(values, prefix + "height"),
                integer(values, prefix + "aspect"), integer(values, prefix + "rotation"),
                integer(values, prefix + "rotation_mode"));
        if (!(values.get(prefix + "mirror") instanceof Boolean)) throw new IllegalArgumentException("crop mirror required");
    }

    private static void requireCorrectedGeometry(Map<String, Object> values, String prefix,
            int aspect, int rotation, int mode) {
        DirectCameraCrop.requireNormalized(number(values, prefix + "left"), number(values, prefix + "top"),
                number(values, prefix + "width"), number(values, prefix + "height"), aspect, rotation, mode);
    }

    private static void requireRect(Map<String, Object> values, String prefix, boolean destination) {
        float x = number(values, prefix + (destination ? "left" : "left"));
        float y = number(values, prefix + "top");
        float w = number(values, prefix + (destination ? "width" : "width"));
        float h = number(values, prefix + (destination ? "height" : "height"));
        if (destination) {
            float minWidth = prefix.equals("reverse_camera_widget_")
                    ? ReverseCameraLayout.MIN_WIDGET_WIDTH
                    : ReverseCameraLayout.MIN_DESTINATION_SIZE;
            float minHeight = prefix.equals("reverse_camera_widget_")
                    ? ReverseCameraLayout.MIN_WIDGET_HEIGHT
                    : ReverseCameraLayout.MIN_DESTINATION_SIZE;
            if (x < 0 || y < 0 || w < minWidth || h < minHeight
                    || x + w > 1 || y + h > 1) {
                throw new IllegalArgumentException("invalid destination geometry");
            }
        } else {
            SourceCropPolicy.requireValid(x, y, w, h);
        }
    }

    private static void requireDewarp(Map<String, Object> values, String prefix) {
        if (!(values.get(prefix + "enabled") instanceof Boolean)) throw new IllegalArgumentException("dewarp enabled required");
        int fov = integer(values, prefix + "fov");
        int projection = integer(values, prefix + "projection");
        if (fov < CameraDewarpConfig.MIN_FOV_DEGREES || fov > CameraDewarpConfig.MAX_FOV_DEGREES
                || !CameraDewarpConfig.isValidProjection(projection)) throw new IllegalArgumentException("invalid dewarp");
    }

    private static Set<String> cameraPresetKeys() {
        LinkedHashSet<String> keys = new LinkedHashSet<>(DistanceWidgetStore.transferKeys());
        keys.add(MotionConfig.CELLULAR_MODE_PREF);
        keys.add(MotionConfig.CELLULAR_SCREEN_OFF_PREF);
        keys.add(MotionConfig.WARNING_WITH_RECORDING);
        keys.addAll(RecordingWidgetStore.transferKeys());
        keys.add(SteeringKeyTraining.KEY);
        keys.add(ReverseGearSwitching.KEY);
        keys.add(ReverseGearSwitching.LEGACY_KEY);
        keys.add(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY);
        keys.add(BlindSpotOverlayController.PREF_ENABLED); keys.add(BlindSpotOverlayController.PREF_FRONT_ENABLED);
        keys.add(BlindSpotOverlayController.PREF_REAR_SUPPRESS_WHILE_PANORAMA);
        keys.add(BlindSpotOverlayController.PREF_FRONT_SUPPRESS_WHILE_PANORAMA);
        keys.add(BlindSpotOverlayController.PREF_REAR_HOLD_AFTER_SHORT_TURN);
        keys.add(BlindSpotOverlayController.PREF_FRONT_HOLD_AFTER_SHORT_TURN);
        keys.add(BlindSpotOverlayController.PREF_REAR_HOLD_DURATION_SECONDS);
        keys.add(BlindSpotOverlayController.PREF_FRONT_HOLD_DURATION_SECONDS);
        keys.add(BlindSpotOverlayController.PREF_FRONT_TURN_REQUIRED); keys.add(BlindSpotOverlayController.PREF_REAR_SHARP_TURN_ENABLED);
        keys.add(BlindSpotOverlayController.PREF_REAR_BSD_ONLY); keys.add(BlindSpotOverlayController.PREF_WARNING_MODE);
        keys.add(RearBlindSettings.AUTO); keys.add(RearBlindSettings.HOLD);
        keys.add(BlindSpotOverlayController.PREF_CORNER_RADIUS); keys.add(BlindSpotOverlayController.PREF_TRANSPARENCY_PERCENT);
        keys.add(CameraBufferQuality.PREF_QUALITY); keys.add(ParkingCameraSettings.PREF_ALLOW_DURING_REVERSE);
        keys.add("parking_camera_scale_sync"); keys.add(ReverseCameraController.PREF_ENABLED);
        keys.add(ClusterFullscreenController.PREF_AUTO_ENABLED);
        keys.add(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH);
        keys.add(ReverseCameraController.PREF_BACKGROUND_VISIBLE); keys.add(ReverseCameraController.PREF_WIDGET_VISIBLE);
        keys.add(ReverseCameraController.PREF_CENTRAL_FRONT_INTEGRATED);
        keys.add(ReverseGuidanceSettings.PREF_REAR_DIRECTION_GUIDELINES);
        keys.add(ReverseGuidanceSettings.PREF_REAR_STEERING_SHIFT);
        keys.add(ReverseGuidanceSettings.PREF_FRONT_DIRECTION_GUIDELINES);
        keys.add(ReverseGuidanceSettings.PREF_FRONT_STEERING_SHIFT);
        keys.add(RearviewMirrorSettings.PREF_ENABLED);
        keys.add(RearviewMirrorSettings.PREF_SUPPRESS_WHILE_PANORAMA);
        keys.add(RearviewMirrorSettings.PREF_TARGET);
        keys.add(RearviewMirrorSettings.PREF_X); keys.add(RearviewMirrorSettings.PREF_Y);
        keys.add(RearviewMirrorSettings.PREF_WIDTH); keys.add(RearviewMirrorSettings.PREF_HEIGHT);
        for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
            for (int field = RearviewMirrorSettings.PLACEMENT_X;
                    field <= RearviewMirrorSettings.PLACEMENT_HEIGHT; field++) {
                keys.add(RearviewMirrorSettings.placementKey(target, field));
            }
        }
        keys.add(RearviewMirrorSettings.PREF_BORDER_DP);
        keys.add(RearviewMirrorSettings.PREF_BORDER_ARGB);
        addBorderKeys(keys, CameraBorderSettings.mirrorPrefix(false));
        addBorderKeys(keys, CameraBorderSettings.mirrorPrefix(true));
        keys.add(RearviewMirrorSettings.PREF_FRONT_INTEGRATED);
        keys.add(RearviewMirrorSettings.PREF_SHOW_FRONT);
        addCorrectionKeys(keys, "mirror_");
        addCorrectionKeys(keys, "mirror_front_");
        addMirrorCalibrationKeys(keys, "mirror_");
        addMirrorCalibrationKeys(keys, "mirror_front_");
        for (CameraProfile profile : CameraProfile.values()) {
            for (int field = 0; field < 8; field++) keys.add(DirectCameraCrop.preferenceKey(profile, field));
            String corrected = "direct_crop_v3_corrected_" + profile.id + "_";
            keys.add(corrected + "left"); keys.add(corrected + "top"); keys.add(corrected + "width"); keys.add(corrected + "height");
            keys.add(corrected + "aspect");
            keys.add(BlindSpotOverlayController.positionKey(profile, false)); keys.add(BlindSpotOverlayController.positionKey(profile, true));
            keys.add(BlindSpotOverlayController.placementWidthKey(profile));
            keys.add(BlindSpotOverlayController.placementHeightKey(profile));
            for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
                for (int field = BlindSpotOverlayController.PLACEMENT_X;
                        field <= BlindSpotOverlayController.PLACEMENT_HEIGHT; field++) {
                    keys.add(BlindSpotOverlayController.placementKey(profile, target, field));
                }
            }
            keys.add(BlindSpotOverlayController.scaleKey(profile)); keys.add(BlindSpotOverlayController.targetKey(profile));
            keys.add(BlindSpotOverlayController.frameAspectKey(profile));
            addBorderKeys(keys, CameraBorderSettings.blindPrefix(profile));
            addDewarpKeys(keys, "camera_dewarp_v3_overlay_" + profile.wireName + "_");
        }
        for (ParkingCameraProfile profile : ParkingCameraProfile.values()) {
            String p = "parking_camera_" + profile.wireName.toLowerCase(java.util.Locale.US) + "_";
            keys.add(p + "enabled"); keys.add(p + "add_central"); keys.add(p + "scale"); keys.add(p + "x"); keys.add(p + "y");
            for (int field = 0; field < 8; field++) keys.add(parkingCropKey(profile, field));
            String c = "parking_direct_crop_v1_" + profile.wireName.toLowerCase(java.util.Locale.US) + "_corrected_";
            keys.add(c + "x"); keys.add(c + "y"); keys.add(c + "width"); keys.add(c + "height");
            keys.add(c + "aspect");
            addBorderKeys(keys, CameraBorderSettings.parkingPrefix(profile));
            addDewarpKeys(keys, "camera_dewarp_v3_parking_" + profile.wireName.toLowerCase(java.util.Locale.US) + "_");
        }
        for (int index : new int[]{1, 2, 3}) {
            String p = "reverse_camera_" + index + "_";
            keys.add(p + "left"); keys.add(p + "top"); keys.add(p + "width"); keys.add(p + "height");
            keys.add(p + "rotation_degrees"); keys.add(p + "display_mode"); keys.add(p + "mirror"); keys.add(p + "visible");
            for (String field : new String[]{"left", "top", "width", "height"}) {
                keys.add(ReverseCameraController.sourceCropKey(index, field, false));
                keys.add("reverse_camera_" + index + "_corrected_v3_crop_" + field);
            }
            keys.add("reverse_camera_z_0"); keys.add("reverse_camera_z_1"); keys.add("reverse_camera_z_2");
            addDewarpKeys(keys, "camera_dewarp_v3_reverse_" + index + "_");
            addBorderKeys(keys, CameraBorderSettings.reversePrefix(index, false));
        }
        for (String prefix : new String[]{"reverse_camera_background_", "reverse_camera_widget_"}) {
            keys.add(prefix + "left"); keys.add(prefix + "top"); keys.add(prefix + "width"); keys.add(prefix + "height");
            addBorderKeys(keys, prefix);
        }
        for (int paneId : reverseCompositionPaneIds()) {
            keys.add(ReverseCameraController.displayTargetKey(paneId));
            String prefix = ReverseCameraController.clusterGeometryPrefix(paneId);
            keys.add(prefix + "left"); keys.add(prefix + "top");
            keys.add(prefix + "width"); keys.add(prefix + "height");
        }
        for (int z = 0; z < 3; z++) keys.add("reverse_camera_cluster_z_" + z);
        for (int index : new int[]{1, 2, 3}) {
            String p = "reverse_camera_front_" + index + "_";
            for (String field : new String[]{"left", "top", "width", "height"}) {
                keys.add(p + "crop_" + field); keys.add(p + "corrected_crop_" + field);
            }
            keys.add(p + "rotation_degrees"); keys.add(p + "display_mode"); keys.add(p + "mirror"); keys.add(p + "integrated");
            addDewarpKeys(keys, "camera_dewarp_v3_reverse_front_" + index + "_");
            addBorderKeys(keys, CameraBorderSettings.reversePrefix(index, true));
        }
        return Collections.unmodifiableSet(keys);
    }

    private static boolean isOptionalCameraPresetKey(String key, int version) {
        if (RearBlindSettings.AUTO.equals(key) || RearBlindSettings.HOLD.equals(key)) return version < AUTO_SHOW_VERSION;
        if (key.equals(MotionConfig.CELLULAR_MODE_PREF) || key.equals(MotionConfig.CELLULAR_SCREEN_OFF_PREF)
                || key.equals(MotionConfig.WARNING_WITH_RECORDING)) return true;
        if (RecordingWidgetStore.transferKeys().contains(key)) return true;
        if (SteeringKeyTraining.KEY.equals(key)) return true;
        if (DistanceWidgetStore.transferKeys().contains(key)) return true;
        return key != null && (key.equals(ReverseGearSwitching.KEY) || key.equals(ReverseGearSwitching.LEGACY_KEY)
                || key.startsWith("reverse_camera_front_1_") && !isBorderKey(key)
                || key.equals(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY) && version < 7
                || version < REVERSE_GUIDANCE_VERSION && isReverseGuidanceKey(key)
                || isNewReverseDisplayKey(key)
                || isBlindHoldDurationKey(key)
                || version < BORDER_VERSION && isBorderKey(key)
                || key.endsWith("_strength_percent") || key.endsWith("_fov_precise")
                || key.endsWith("_frame_aspect")
                || isLegacyBlindSizeKey(key)
                || version < LEGACY_GEOMETRY_VERSION && isDisplayPlacementKey(key)
                || version < LEGACY_GEOMETRY_VERSION && isDisplayTargetKey(key)
                || key.startsWith("camera_dewarp_v3_reverse_front_1_")
                || key.equals(BlindSpotOverlayController.PREF_REAR_SUPPRESS_WHILE_PANORAMA)
                || key.equals(BlindSpotOverlayController.PREF_FRONT_SUPPRESS_WHILE_PANORAMA)
                || key.equals(BlindSpotOverlayController.PREF_REAR_HOLD_AFTER_SHORT_TURN)
                || key.equals(BlindSpotOverlayController.PREF_FRONT_HOLD_AFTER_SHORT_TURN)
                || key.equals(RearviewMirrorSettings.PREF_SUPPRESS_WHILE_PANORAMA)
                || key.equals(ClusterFullscreenController.PREF_AUTO_ENABLED)
                || key.equals(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH)
                || key.equals(RearviewMirrorSettings.PREF_FRONT_INTEGRATED)
                || key.equals(RearviewMirrorSettings.PREF_SHOW_FRONT)
                || key.startsWith("mirror_") && !isBorderKey(key)
                || key.matches("direct_crop_v3_corrected_[0-9]+_aspect")
                || key.startsWith("parking_direct_crop_v1_") && key.endsWith("_corrected_aspect"));
    }

    private static boolean isNewReverseDisplayKey(String key) {
        if (key == null) return false;
        if (key.startsWith("reverse_camera_cluster_z_")) return true;
        for (int paneId : reverseCompositionPaneIds()) {
            String targetKey = ReverseCameraController.displayTargetKey(paneId);
            String prefix = ReverseCameraController.clusterGeometryPrefix(paneId);
            if (targetKey.equals(key) || key.equals(prefix + "left")
                    || key.equals(prefix + "top") || key.equals(prefix + "width")
                    || key.equals(prefix + "height")) return true;
        }
        return false;
    }

    private static boolean isBlindHoldDurationKey(String key) {
        return BlindSpotOverlayController.PREF_REAR_HOLD_DURATION_SECONDS.equals(key)
                || BlindSpotOverlayController.PREF_FRONT_HOLD_DURATION_SECONDS.equals(key);
    }

    private static boolean isBlindPlacementKey(String key) {
        if (isLegacyBlindSizeKey(key)) return true;
        for (CameraProfile profile : CameraProfile.values()) {
            for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
                for (int field = BlindSpotOverlayController.PLACEMENT_X;
                        field <= BlindSpotOverlayController.PLACEMENT_HEIGHT; field++) {
                    if (BlindSpotOverlayController.placementKey(profile, target, field)
                            .equals(key)) return true;
                }
            }
        }
        return false;
    }

    private static boolean isLegacyBlindSizeKey(String key) {
        return BlindSpotOverlayController.PREF_LEFT_WIDTH.equals(key)
                || BlindSpotOverlayController.PREF_LEFT_HEIGHT.equals(key)
                || BlindSpotOverlayController.PREF_RIGHT_WIDTH.equals(key)
                || BlindSpotOverlayController.PREF_RIGHT_HEIGHT.equals(key)
                || BlindSpotOverlayController.PREF_FRONT_LEFT_WIDTH.equals(key)
                || BlindSpotOverlayController.PREF_FRONT_LEFT_HEIGHT.equals(key)
                || BlindSpotOverlayController.PREF_FRONT_RIGHT_WIDTH.equals(key)
                || BlindSpotOverlayController.PREF_FRONT_RIGHT_HEIGHT.equals(key);
    }

    private static boolean isDisplayPlacementKey(String key) {
        if (isBlindPlacementKey(key) && !isLegacyBlindSizeKey(key)) return true;
        for (int target : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
            for (int field = RearviewMirrorSettings.PLACEMENT_X;
                    field <= RearviewMirrorSettings.PLACEMENT_HEIGHT; field++) {
                if (RearviewMirrorSettings.placementKey(target, field).equals(key)) return true;
            }
        }
        return false;
    }

    private static boolean isDisplayTargetKey(String key) {
        if (RearviewMirrorSettings.PREF_TARGET.equals(key)) return true;
        for (CameraProfile profile : CameraProfile.values()) {
            if (BlindSpotOverlayController.targetKey(profile).equals(key)) return true;
        }
        return false;
    }

    private static void addDewarpKeys(Set<String> keys, String prefix) {
        keys.add(prefix + "enabled"); keys.add(prefix + "fov"); keys.add(prefix + "projection");
        addCorrectionKeys(keys, prefix);
    }

    private static void addCorrectionKeys(Set<String> keys, String prefix) {
        keys.add(prefix + "strength_percent"); keys.add(prefix + "fov_precise");
    }

    private static void addBorderKeys(Set<String> keys, String prefix) {
        keys.add(CameraBorderSettings.widthKey(prefix));
        keys.add(CameraBorderSettings.colorKey(prefix));
    }

    private static boolean isBorderKey(String key) {
        return key != null && (key.endsWith("_border_width")
                || key.endsWith("_border_color"));
    }

    private static void requireBorderPairs(Map<String, Object> values) {
        for (String prefix : borderPrefixes()) {
            String width = CameraBorderSettings.widthKey(prefix);
            String color = CameraBorderSettings.colorKey(prefix);
            if (values.containsKey(width) != values.containsKey(color)) {
                throw new IllegalArgumentException("incomplete camera border");
            }
        }
    }

    private static Set<String> borderPrefixes() {
        LinkedHashSet<String> prefixes = new LinkedHashSet<>();
        for (CameraProfile profile : CameraProfile.values()) {
            prefixes.add(CameraBorderSettings.blindPrefix(profile));
        }
        for (ParkingCameraProfile profile : ParkingCameraProfile.values()) {
            prefixes.add(CameraBorderSettings.parkingPrefix(profile));
        }
        for (int index : new int[]{1, 2, 3}) {
            prefixes.add(CameraBorderSettings.reversePrefix(index, false));
            prefixes.add(CameraBorderSettings.reversePrefix(index, true));
        }
        prefixes.add(CameraBorderSettings.reverseElementPrefix(
                ReverseCameraLayout.BACKGROUND_PANE_ID));
        prefixes.add(CameraBorderSettings.reverseElementPrefix(
                ReverseCameraLayout.WIDGET_PANE_ID));
        prefixes.add(CameraBorderSettings.mirrorPrefix(false));
        prefixes.add(CameraBorderSettings.mirrorPrefix(true));
        prefixes.add("mirror_");
        return prefixes;
    }

    private static Set<String> cameraClearKeys(boolean preserveMirror) {
        LinkedHashSet<String> keys = new LinkedHashSet<>(cameraPresetKeys());
        keys.removeAll(DistanceWidgetStore.transferKeys());
        // Old and partial presets must not reset independently saved widget preferences.
        keys.removeAll(RecordingWidgetStore.transferKeys());
        // Every new front-Mirror field is optional. Imported files that omit
        // one must preserve its independently saved destination value.
        keys.remove(RearviewMirrorSettings.PREF_FRONT_INTEGRATED);
        keys.remove(RearviewMirrorSettings.PREF_SHOW_FRONT);
        keys.removeIf(key -> key.startsWith("mirror_front_"));
        if (preserveMirror) {
            // An omitted optional Mirror group must not reset active Mirror.
            // Local hidden/preset keys are not in the transfer allowlist and
            // therefore remain untouched for every import.
            keys.removeIf(key -> key.startsWith("mirror_"));
        }
        keys.add(BlindSpotOverlayController.PREF_SCALE);
        // Remove the pre-profile grid positions so they cannot reappear if a
        // later reader falls back before the imported x/y values are materialized.
        keys.add(BlindSpotOverlayController.PREF_LEFT_POSITION);
        keys.add(BlindSpotOverlayController.PREF_RIGHT_POSITION);
        for (int lens = CameraDewarpConfig.LENS_LEFT; lens <= CameraDewarpConfig.LENS_FRONT; lens++) {
            String prefix = lens == 1 ? "camera_dewarp_v2_left_" : lens == 2 ? "camera_dewarp_v2_right_" : lens == 3 ? "camera_dewarp_v2_rear_" : "camera_dewarp_v2_front_";
            addDewarpKeys(keys, prefix);
        }
        return keys;
    }

    private static boolean containsMirror(Map<String, Object> values) {
        return values.containsKey(RearviewMirrorSettings.PREF_ENABLED);
    }

    private static boolean isBooleanKey(String key) {
        return key.equals(MotionConfig.WARNING_WITH_RECORDING) || key.equals(MotionConfig.CELLULAR_SCREEN_OFF_PREF)
                || key.equals(ReverseGearSwitching.LEGACY_KEY)
                || key.endsWith("_enabled") || key.endsWith("_turn_required") || key.endsWith("_bsd_only")
                || key.endsWith("_mirror") || key.endsWith("_visible") || key.endsWith("_integrated")
                || key.endsWith("_add_central") || key.endsWith("_correction")
                || key.endsWith("_mirrored")
                || key.equals(ParkingCameraSettings.PREF_ALLOW_DURING_REVERSE)
                || key.equals("parking_camera_scale_sync")
                || key.equals(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY)
                || key.equals(RearviewMirrorSettings.PREF_ENABLED)
                || key.equals(RearviewMirrorSettings.PREF_FRONT_INTEGRATED)
                || key.equals(RearviewMirrorSettings.PREF_SHOW_FRONT)
                || isReverseGuidanceKey(key)
                || key.equals(BlindSpotOverlayController.PREF_REAR_SUPPRESS_WHILE_PANORAMA)
                || key.equals(BlindSpotOverlayController.PREF_FRONT_SUPPRESS_WHILE_PANORAMA)
                || key.equals(BlindSpotOverlayController.PREF_REAR_HOLD_AFTER_SHORT_TURN)
                || key.equals(BlindSpotOverlayController.PREF_FRONT_HOLD_AFTER_SHORT_TURN)
                || key.equals(RearviewMirrorSettings.PREF_SUPPRESS_WHILE_PANORAMA)
                || key.equals("music_capture_focus_on_open")
                || key.equals("mirror_correction") || key.equals("mirror_mirrored");
    }

    private static boolean isReverseGuidanceKey(String key) {
        return key.equals(ReverseGuidanceSettings.PREF_REAR_DIRECTION_GUIDELINES)
                || key.equals(ReverseGuidanceSettings.PREF_REAR_STEERING_SHIFT)
                || key.equals(ReverseGuidanceSettings.PREF_FRONT_DIRECTION_GUIDELINES)
                || key.equals(ReverseGuidanceSettings.PREF_FRONT_STEERING_SHIFT);
    }

    private static boolean isIntegerKey(String key) {
        if (RecordingWidgetStore.transferKeys().contains(key))
            return !key.equals("record_widget_enabled") && !key.equals("record_widget_x") && !key.equals("record_widget_y");
        return key.endsWith("_strength_percent") || (!key.endsWith("_frame_aspect") && key.endsWith("_aspect"))
                || key.endsWith("_rotation") || key.endsWith("_rotation_mode")
                || key.endsWith("_rotation_degrees") || key.endsWith("_display_mode") || key.endsWith("_fov")
                || key.endsWith("_projection") || key.endsWith("_scale") || key.endsWith("_target")
                || key.endsWith("_scale_percent") || key.endsWith("_mode")
                || key.endsWith("_border_width") || key.endsWith("_border_color")
                || key.startsWith("reverse_camera_z_")
                || key.startsWith("reverse_camera_cluster_z_")
                || isBlindHoldDurationKey(key) || key.equals(RearBlindSettings.HOLD)
                || key.equals(BlindSpotOverlayController.PREF_WARNING_MODE)
                || key.equals(BlindSpotOverlayController.PREF_CORNER_RADIUS)
                || key.equals(BlindSpotOverlayController.PREF_TRANSPARENCY_PERCENT)
                || key.equals(CameraBufferQuality.PREF_QUALITY)
                || key.equals(HazardThanksSettings.FLASH_COUNT)
                || key.equals(CameraButtonBindings.HAZARD_THANKS_KEY_CODE)
                || key.contains("_speed") || key.endsWith("_distance_cm")
                || key.equals(RearviewMirrorSettings.PREF_BORDER_DP)
                || key.equals(RearviewMirrorSettings.PREF_BORDER_ARGB)
                || key.equals(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY)
                || key.equals(RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY)
                || key.equals(RemoteCameraView.PREFERENCE_KEY)
                || key.equals("mirror_fov") || key.equals("mirror_projection")
                || key.equals("mirror_output_mode") || key.equals("mirror_rotation")
                || (key.startsWith("camera_dewarp_")
                    && (key.endsWith("_zoom") || key.endsWith("_strength")
                        || key.endsWith("_center_x") || key.endsWith("_center_y")));
    }

    private static void validateLegacySettings(Map<String, Object> values) {
        if (values.containsKey(RearBlindSettings.AUTO) || values.containsKey(RearBlindSettings.HOLD)) {
            throw new IllegalArgumentException("rear auto-show requires preset v10");
        }
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (!isLegacyAllowedKey(entry.getKey())) throw new IllegalArgumentException("legacy key is not allowlisted");
            Object value = entry.getValue();
            if (value == null || value == JSONObject.NULL) throw new IllegalArgumentException("null legacy value");
            validateLegacyType(entry.getKey(), value);
            if (value instanceof Float && !Float.isFinite((Float) value)) throw new IllegalArgumentException("nonfinite legacy value");
            if (value instanceof Double && !Double.isFinite((Double) value)) throw new IllegalArgumentException("nonfinite legacy value");
            validateLegacyBounds(entry.getKey(), value);
        }
        if (values.containsKey(CameraButtonBindings.HAZARD_THANKS_SOURCE)
                && values.containsKey(CameraButtonBindings.HAZARD_THANKS_PRESS)) {
            CameraButtonBindings.Source source = CameraButtonBindings.Source.valueOf(
                    (String) values.get(CameraButtonBindings.HAZARD_THANKS_SOURCE));
            CameraButtonBindings.Press press = CameraButtonBindings.Press.valueOf(
                    (String) values.get(CameraButtonBindings.HAZARD_THANKS_PRESS));
            if (!CameraButtonBindings.supports(
                    CameraButtonBindings.Action.HazardThanks, source, press)) {
                throw new IllegalArgumentException("unsupported hazard-thanks binding");
            }
        }
        requireBorderPairs(values);
        requireReverseZOrder(values);
    }

    private static void validateLegacyBounds(String key, Object value) {
        if (key.equals(ReverseGearSwitching.KEY)) ReverseGearSwitching.validate(intValue(value, key));
        if (value instanceof Number) {
            double n = ((Number) value).doubleValue();
            if (!Double.isFinite(n)) throw new IllegalArgumentException("nonfinite legacy value");
            if (isCorrectedAspectMarker(key)
                    && n != DirectCameraCrop.ASPECT_FREE) {
                throw new IllegalArgumentException("corrected geometry marker must be FREE");
            }
            if (key.contains("speed") || key.equals("max_speed_kph")) requireRange(n, 0, 300, key);
            if (key.contains("distance_cm")) requireRange(n, 0, 150, key);
            if (key.contains("angle") || key.endsWith("_deg")) requireRange(n, 0, 780, key);
            if (key.contains("delay_ms")) requireRange(n, 0, 1000, key);
            boolean legacyDewarpCenter = key.startsWith("camera_dewarp_")
                    && (key.endsWith("_center_x") || key.endsWith("_center_y"));
            if (!legacyDewarpCenter && (key.endsWith("_x") || key.endsWith("_y") || key.endsWith("_width") || key.endsWith("_height")
                    || key.endsWith("_w") || key.endsWith("_h")
                    || key.endsWith("_left") || key.endsWith("_top"))) requireRange(n, 0, 1, key);
            if (key.endsWith("_scale") || key.endsWith("_scale_percent"))
                requireRange(n, BlindSpotOverlayController.MIN_SCALE_PERCENT,
                    BlindSpotOverlayController.MAX_SCALE_PERCENT, key);
            if (key.equals(BlindSpotOverlayController.PREF_SCALE)) requireRange(n,
                    BlindSpotOverlayController.MIN_SCALE_PERCENT, BlindSpotOverlayController.MAX_SCALE_PERCENT, key);
            if (key.endsWith("_position")) requireRange(n, 0, 8, key);
            if (key.endsWith("_rotation") || key.endsWith("_rotation_degrees")) requireRange(n, -180, 180, key);
            if (key.endsWith("_rotation_mode") || key.endsWith("_display_mode")
                    || key.endsWith("_mode")) requireRange(n, 0, 2, key);
            if (!key.endsWith("_frame_aspect") && key.endsWith("_aspect")) requireRange(n, 0, 3, key);
            if (key.endsWith("_fov")) requireRange(n, CameraDewarpConfig.MIN_FOV_DEGREES,
                    CameraDewarpConfig.MAX_FOV_DEGREES, key);
            if (key.endsWith("_fov_precise")) requireRange(n, CameraDewarpConfig.MIN_FOV_DEGREES,
                    CameraDewarpConfig.MAX_FOV_DEGREES, key);
            if (key.endsWith("_strength_percent")) requireRange(n, 1, 100, key);
            if (key.endsWith("_projection")) requireRange(n, 0, 1, key);
            if (key.endsWith("_frame_aspect")) requireRange(n, Float.MIN_NORMAL, 100, key);
            if (key.endsWith("_version")) requireRange(n, 1, 1, key);
            if (key.endsWith("_zoom")) requireRange(n, 0, 1000, key);
            if (key.endsWith("_strength")) requireRange(n, 0, 100, key);
            if (legacyDewarpCenter) requireRange(n, 0, 100, key);
            if (key.equals(BlindSpotOverlayController.PREF_CORNER_RADIUS)) requireRange(n, 0, 48, key);
            if (key.equals(BlindSpotOverlayController.PREF_TRANSPARENCY_PERCENT)) requireRange(n, 0, 100, key);
            if (key.equals(CameraBufferQuality.PREF_QUALITY)) requireRange(n, 0, 3, key);
            if (key.equals(BlindSpotOverlayController.PREF_WARNING_MODE)) requireRange(n, 0, 2, key);
            if (key.equals(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY)) requireRange(n, 0, 3, key);
            if (key.equals(RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY)) requireRange(n, 0, 2, key);
            if (key.equals(RemoteCameraView.PREFERENCE_KEY)) {
                RemoteCameraView.validateMask(((Number) value).intValue());
            }
            if (key.equals("outward_deg")) requireRange(n, 0, 360, key);
            if (key.equals("center_deg")) requireRange(n, 0, 45, key);
            if (key.equals(HazardThanksSettings.FLASH_COUNT)) requireRange(n, 1, 3, key);
            if (key.equals(CameraButtonBindings.HAZARD_THANKS_KEY_CODE)) {
                requireRange(n, CameraButtonBindings.UNASSIGNED, Integer.MAX_VALUE, key);
            }
            if (key.endsWith("_border_width")) {
                requireRange(n, CameraBorderSettings.MIN_DP, CameraBorderSettings.MAX_DP, key);
            }
            if (key.endsWith("_border_color")
                    && (((Number) value).intValue() >>> 24) != 0xFF) {
                throw new IllegalArgumentException("border color must be opaque ARGB");
            }
        }
        if (key.equals(CameraButtonBindings.HAZARD_THANKS_PRESS)
                || key.equals(CameraButtonBindings.HAZARD_THANKS_PRESS + "_android")) {
            CameraButtonBindings.Press.valueOf((String) value);
        } else if (key.equals(CameraButtonBindings.HAZARD_THANKS_SOURCE)) {
            CameraButtonBindings.Source.valueOf((String) value);
        }
    }

    private static void validateLegacyType(String key, Object value) {
        if (MusicSettings.EXCLUDED.equals(key)) {
            if (!(value instanceof String)) throw new IllegalArgumentException("string required: " + key);
            MusicSettings.decode((String) value);
            return;
        }
        if (DistanceWidgetStore.transferKeys().contains(key)) { DistanceWidgetStore.validateTransfer(key, value); return; }
        if (legacyBooleanKey(key)) {
            if (!(value instanceof Boolean)) throw new IllegalArgumentException("boolean required: " + key);
        } else if (legacyIntegerKey(key)) {
            if (!(value instanceof Integer)) throw new IllegalArgumentException("integer required: " + key);
        } else if (legacyStringKey(key)) {
            if (!(value instanceof String)) throw new IllegalArgumentException("string required: " + key);
        } else if (legacyFloatKey(key)) {
            if (!(value instanceof Float)) throw new IllegalArgumentException("float required: " + key);
        } else {
            throw new IllegalArgumentException("unsupported legacy setting type: " + key);
        }
    }

    private static boolean legacyBooleanKey(String key) {
        return key.equals(MusicSettings.ARTWORK) || key.equals(MusicSettings.PLAYER_ICON)
                || key.equals(MotionConfig.CELLULAR_PREF)
                || key.equals(MotionConfig.CELLULAR_SCREEN_OFF_PREF)
                || isBooleanKey(key) || key.equals("guard_enabled") || key.equals("music_visualizer_enabled")
                || key.equals("parking_any_enabled") || key.equals("weather_enabled")
                || key.equals("auto_start_enabled");
    }

    private static boolean legacyIntegerKey(String key) {
        return key.equals(MotionConfig.CELLULAR_MODE_PREF) || isIntegerKey(key) || key.endsWith("_distance_cm") || key.endsWith("_minutes")
                || key.endsWith("_version") || key.startsWith("reverse_camera_z_")
                || key.endsWith("_position") || key.equals(BlindSpotOverlayController.PREF_SCALE)
                || key.equals("correction_delay_ms") || key.equals("max_speed_kph");
    }

    private static boolean legacyStringKey(String key) {
        return key.equals(MusicSettings.EXCLUDED) || key.equals(CameraButtonBindings.HAZARD_THANKS_PRESS)
                || key.equals(CameraButtonBindings.HAZARD_THANKS_PRESS + "_android")
                || key.equals(CameraButtonBindings.HAZARD_THANKS_SOURCE);
    }

    private static boolean legacyFloatKey(String key) {
        return !legacyBooleanKey(key) && !legacyIntegerKey(key) && !legacyStringKey(key);
    }

    private static void requireRange(double value, double minimum, double maximum, String key) {
        if (value < minimum || value > maximum) throw new IllegalArgumentException("out of bounds: " + key);
    }

    private static boolean isLegacyAllowedKey(String key) {
        if (MusicSettings.ARTWORK.equals(key) || MusicSettings.PLAYER_ICON.equals(key)
                || MusicSettings.EXCLUDED.equals(key)) return true;
        if (DistanceWidgetStore.transferKeys().contains(key)) return true;
        if (key == null || key.isEmpty()) return false;
        if (key.equals(MotionConfig.CELLULAR_GENERATION_PREF)) return false;
        if (key.equals(MotionConfig.CELLULAR_MODE_PREF)) return true;
        // Removed from the app, but retained in settings files upgraded from older versions.
        if (key.equals("reverse_camera_parking_guidelines")) return false;
        // These flags only record one-time migration/initialization state.
        if (key.endsWith("_seeded")) return false;
        if (key.equals("camera_selected_profile") || key.equals("camera_tab_selected")
                || key.equals("parking_camera_selected_profile") || key.equals("selected_tab")
                || key.equals("reverse_camera_editor_selection") || key.equals("weather_last_success_ms")
                || key.equals("helper_apk_marker") || key.equals("assumed_latch_state")
                || key.equals("user_shutdown_active") || key.equals("service_heartbeat_ms")) return false;
        if (key.equals(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY)
                || key.equals(RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY)) return true;
        if (key.equals(RemoteCameraView.PREFERENCE_KEY)) return true;
        if (key.equals(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY)) return true;
        if (key.startsWith("camera_") || key.startsWith("direct_crop_")
                || key.startsWith("camera_dewarp_v2_") || key.startsWith("camera_dewarp_v3_")
                || key.startsWith("camera_calibration_preset_v1_")) return true;
        if (key.startsWith("parking_camera_") || key.startsWith("parking_direct_crop_v1_")
                || key.startsWith("parking_calibration_preset_v1_")) return true;
        if (key.startsWith("reverse_camera_") || key.startsWith("reverse_calibration_preset_v1_")
                || key.startsWith("reverse_front_calibration_preset_v1_")) return true;
        return key.equals("guard_enabled") || key.equals("outward_deg") || key.equals("center_deg")
                || key.equals("correction_delay_ms") || key.equals("max_speed_kph")
                || key.equals("music_visualizer_enabled")
                || key.equals("music_capture_focus_on_open")
                || key.equals("music_engine_visualization_enabled")
                || key.equals("parking_any_enabled")
                || key.equals("weather_enabled") || key.equals("weather_interval_minutes")
                || key.equals("auto_start_enabled")
                || key.equals(HazardThanksSettings.ENABLED)
                || key.equals(HazardThanksSettings.FLASH_COUNT)
                || key.equals(CameraButtonBindings.HAZARD_THANKS_KEY_CODE)
                || key.equals(CameraButtonBindings.HAZARD_THANKS_PRESS)
                || key.equals(CameraButtonBindings.HAZARD_THANKS_PRESS + "_android")
                || key.equals(CameraButtonBindings.HAZARD_THANKS_SOURCE);
    }

    private static boolean isCorrectedAspectMarker(String key) {
        return key != null && (key.matches("direct_crop_v3_corrected_[0-9]+_aspect")
                || key.startsWith("parking_direct_crop_v1_")
                && key.endsWith("_corrected_aspect"));
    }

    private static Object readLegacyValue(Element element) {
        String tag = element.getTagName();
        String text = element.hasAttribute("value") ? element.getAttribute("value") : element.getTextContent();
        try {
            if ("boolean".equals(tag)) return Boolean.parseBoolean(requireBoolean(text));
            if ("int".equals(tag)) return Integer.parseInt(text.trim());
            if ("long".equals(tag)) return Long.parseLong(text.trim());
            if ("float".equals(tag)) return Float.parseFloat(text.trim());
            if ("string".equals(tag)) return text;
            throw new IllegalArgumentException("unsupported legacy value type");
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("malformed legacy value", error);
        }
    }

    private static String requireBoolean(String value) {
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("malformed boolean");
        }
        return value;
    }

    private static DocumentBuilderFactory secureDocumentBuilderFactory() throws ParserConfigurationException {
        // Android's built-in Harmony parser exposes only the standard namespace
        // and validation features.  Keep this factory portable and reject all
        // DTDs before parsing; SharedPreferences XML never needs one.
        return DocumentBuilderFactory.newInstance();
    }

    private static void rejectDoctype(String input) {
        String lower = input.toLowerCase(java.util.Locale.US);
        if (lower.contains("<!doctype")) {
            throw new IllegalArgumentException("DOCTYPE is not allowed");
        }
    }

    private static void requireInputSize(String input) {
        if (input == null) throw new IllegalArgumentException("input is null");
        if (input.getBytes(StandardCharsets.UTF_8).length > MAX_INPUT_BYTES) {
            throw new IllegalArgumentException("input exceeds size limit");
        }
    }

    private static Set<String> names(JSONObject object) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        java.util.Iterator<String> iterator = object.keys();
        while (iterator.hasNext()) result.add(iterator.next());
        return result;
    }

    private static void requireKeys(JSONObject object, String... keys) {
        Set<String> expected = new LinkedHashSet<>();
        Collections.addAll(expected, keys);
        if (!names(object).equals(expected)) throw new IllegalArgumentException("unexpected preset fields");
    }

    private static int warningMode(SharedPreferences p) {
        int value = intValue(p, BlindSpotOverlayController.PREF_WARNING_MODE,
                BlindSpotOverlayController.DEFAULT_WARNING_MODE);
        return value >= CameraShellProtocol.WARNING_MODE_OFF && value <= CameraShellProtocol.WARNING_MODE_PULSE
                ? value : BlindSpotOverlayController.DEFAULT_WARNING_MODE;
    }

    private static boolean bool(SharedPreferences p, String key, boolean fallback) {
        try { return p.getBoolean(key, fallback); } catch (RuntimeException ignored) { return fallback; }
    }

    private static int intValue(SharedPreferences p, String key, int fallback) {
        try { return p.getInt(key, fallback); } catch (RuntimeException ignored) { return fallback; }
    }

    private static float floatValue(SharedPreferences p, String key, float fallback) {
        try { float value = p.getFloat(key, fallback); return Float.isFinite(value) ? value : fallback; }
        catch (RuntimeException ignored) { return fallback; }
    }

    private static GeometryResolver geometryResolver(Context context) {
        Context app = context.getApplicationContext();
        Context source = app == null ? context : app;
        float density = source.getResources().getDisplayMetrics().density;
        int tabletMarginX = Math.round(16.0f * density);
        int tabletTopMargin = Math.round(36.0f * density);
        int tabletBottomMargin = Math.round(88.0f * density);
        return target -> {
            if (!CameraDisplayTarget.isValid(target)) {
                throw new IllegalArgumentException("invalid display target");
            }
            int[] size = CameraDisplayTarget.displaySize(source, target);
            return target == CameraDisplayTarget.CLUSTER
                    ? new DisplayGeometry(size[0], size[1], 0, 0, 0)
                    : new DisplayGeometry(size[0], size[1], tabletMarginX,
                            tabletTopMargin, tabletBottomMargin);
        };
    }

    private static DisplayGeometry requireGeometry(
            GeometryResolver geometry, int target) {
        if (geometry == null) throw new IllegalArgumentException("geometry is null");
        DisplayGeometry result = geometry.resolve(target);
        if (result == null) throw new IllegalArgumentException("display geometry is null");
        return result;
    }

    private static int intValue(Object value, String key) {
        if (!(value instanceof Number)) throw new IllegalArgumentException("integer required: " + key);
        double number = ((Number) value).doubleValue();
        if (!Double.isFinite(number) || number != Math.rint(number)
                || number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid integer: " + key);
        }
        return (int) number;
    }

    private static float floatValue(Object value, String key) {
        if (!(value instanceof Number)) throw new IllegalArgumentException("number required: " + key);
        float number = ((Number) value).floatValue();
        if (!Float.isFinite(number)) throw new IllegalArgumentException("invalid number: " + key);
        return number;
    }

    private static int integer(Map<String, Object> values, String key) { return intValue(values.get(key), key); }
    private static float number(Map<String, Object> values, String key) { return floatValue(values.get(key), key); }

    private static void put(SharedPreferences.Editor editor, String key, Object value) {
        if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
        else if (value instanceof Integer) editor.putInt(key, (Integer) value);
        else if (value instanceof Long) editor.putLong(key, (Long) value);
        else if (value instanceof Float) editor.putFloat(key, (Float) value);
        else if (value instanceof Double) editor.putFloat(key, ((Double) value).floatValue());
        else if (value instanceof String) editor.putString(key, (String) value);
        else throw new IllegalArgumentException("unsupported preference value: " + key);
    }

    /** Writes JSON numbers using the declared preference type, not JSONObject's inferred type. */
    private static void putCameraValue(
            SharedPreferences.Editor editor, String key, Object value) {
        if (isStringKey(key)) {
            if (!(value instanceof String)) throw new IllegalArgumentException("string required: " + key);
            editor.putString(key, (String) value);
        } else if (isBooleanKey(key)) {
            if (!(value instanceof Boolean)) throw new IllegalArgumentException("boolean required: " + key);
            editor.putBoolean(key, (Boolean) value);
        } else if (isIntegerKey(key)) {
            editor.putInt(key, intValue(value, key));
        } else {
            editor.putFloat(key, floatValue(value, key));
        }
    }

    private static boolean isStringKey(String key) {
        if (SteeringKeyTraining.KEY.equals(key)) return true;
        if (DistanceWidgetStore.transferKeys().contains(key)) return !key.equals(DistanceWidgetStore.ENABLED);
        return RearviewMirrorSettings.PREF_TARGET.equals(key);
    }

    private static int versionInt(Object value) {
        if (!(value instanceof Number)) return -1;
        double number = ((Number) value).doubleValue();
        if (!Double.isFinite(number) || number != Math.rint(number)
                || number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) return -1;
        return (int) number;
    }

    private static int presetVersion(Map<String, Object> parsed) {
        return versionInt(parsed.get("version"));
    }
}
