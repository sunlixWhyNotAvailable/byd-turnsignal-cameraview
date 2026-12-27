package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Arrays;
import org.json.JSONException;
import org.json.JSONObject;

/** Runtime settings shared by the native monitor, recorder and settings UI. */
public final class MotionConfig {
    public static final String SCREEN_PREFS = "motion_screen";
    public static final String RECORDING_PREFS = "motion_recording";
    public static final String KEY_RECORDING_SENSITIVITY = "recording_sensitivity";
    public static final int DEFAULT_RECORDING_SENSITIVITY = 1;
    public final boolean warningEnabled, recordingEnabled, audioEnabled, remoteViewingEnabled;
    public final int recordingMode;
    public final long recordingRevision;
    private final boolean recordingAllowed;
    public static final String CELLULAR_PREF = "camera_restore_cellular";
    public static final String CELLULAR_SCREEN_OFF_PREF = "camera_cellular_screen_off";
    public static final String CELLULAR_GENERATION_PREF = "camera_cellular_generation";
    public static final String CELLULAR_MODE_PREF = "camera_cellular_mode";
    public static final String WARNING_WITH_RECORDING = "camera_warning_with_recording";
    public final int cellularMode;
    public final boolean warningWithRecording, warningSelected;
    public final boolean restoreCellular;
    public final boolean screenOffAfterCellular;
    public final long cellularGeneration;
    public final int chargeSocThresholdPercent, chargeVoltageThresholdTenths;
    public final boolean chargeSocEnabled;
    public final int chargeVoltageSource, chargeSupplyVoltageThresholdTenths;
    public final int recordingSensitivity;
    public final int lockCondition, beforeSeconds, afterSeconds, quality;
    public final boolean primarySd, fallbackEnabled, internalKeepFree, sdKeepFree, oemCleanup;
    public final int internalLimitGb, sdLimitGb, internalFreeGb, sdFreeGb, oemLimitGb;
    public final int[] cameraOrder;
    final CameraChannelBindings channels;

    private MotionConfig(JSONObject json) {
        cellularMode = json.has("cellularMode") ? bounded(json.optInt("cellularMode"), 0, 2)
                : json.optBoolean("restoreCellular", false) ? 1 : 0;
        restoreCellular = cellularMode == 1;
        screenOffAfterCellular = json.optBoolean("screenOffAfterCellular", true);
        cellularGeneration = Math.max(0, json.optLong("cellularGeneration", 0));
        warningSelected = json.optBoolean("warning", false);
        warningWithRecording = json.optBoolean("warningWithRecording", true);
        Object modeValue = json.opt(MotionRecordingMode.KEY);
        if (json.has(MotionRecordingMode.KEY) && !(modeValue instanceof Integer))
            throw new IllegalArgumentException("recordingMode must be an integer");
        recordingMode = MotionRecordingMode.validate(modeValue instanceof Integer ? (Integer) modeValue
                : json.optBoolean("enabled", false) ? MotionRecordingMode.ALWAYS : MotionRecordingMode.OFF);
        recordingRevision = Math.max(0, json.optLong(MotionRecordingMode.REVISION, 0));
        recordingAllowed = json.optBoolean("recordingAllowed", true);
        recordingEnabled = recordingMode != MotionRecordingMode.OFF && recordingAllowed;
        warningEnabled = warningSelected && (!warningWithRecording || recordingEnabled);
        audioEnabled = json.optBoolean("audio", false);
        remoteViewingEnabled = json.optBoolean("remoteViewingEnabled", false);
        recordingSensitivity = bounded(json.optInt("recordingSensitivity",
                DEFAULT_RECORDING_SENSITIVITY), 0, 2);
        chargeSocThresholdPercent = bounded(json.optInt("chargeSocThreshold",
                CameraChargeSettings.DEFAULT_SOC_THRESHOLD_PERCENT),
                CameraChargeSettings.MIN_SOC_THRESHOLD_PERCENT,
                CameraChargeSettings.MAX_SOC_THRESHOLD_PERCENT);
        chargeVoltageThresholdTenths = bounded(json.optInt("chargeVoltageTenths",
                Math.round(CameraChargeSettings.DEFAULT_VOLTAGE_THRESHOLD_VOLTS * 10.0f)),
                CameraChargeSettings.MIN_VOLTAGE_THRESHOLD_TENTHS,
                CameraChargeSettings.MAX_VOLTAGE_THRESHOLD_TENTHS);
        chargeSocEnabled = json.optBoolean("chargeSocEnabled", true);
        int source = json.optInt("chargeVoltageSource", CameraChargePolicy.VOLTAGE_SOURCE_BATTERY);
        // Same fallback as CameraChargeSettings: an unknown source means the original battery field.
        chargeVoltageSource = source >= CameraChargePolicy.VOLTAGE_SOURCE_NONE
                && source <= CameraChargePolicy.VOLTAGE_SOURCE_SUPPLY ? source : CameraChargePolicy.VOLTAGE_SOURCE_BATTERY;
        chargeSupplyVoltageThresholdTenths = bounded(json.optInt("chargeSupplyVoltageTenths",
                Math.round(CameraChargeSettings.DEFAULT_VOLTAGE_THRESHOLD_VOLTS * 10.0f)),
                CameraChargeSettings.MIN_VOLTAGE_THRESHOLD_TENTHS,
                CameraChargeSettings.MAX_VOLTAGE_THRESHOLD_TENTHS);
        lockCondition = normalizeLockMode(json.optInt("lock", 1));
        beforeSeconds = bounded(json.optInt("before", 10), 1, 30);
        afterSeconds = bounded(json.optInt("after", 10), 1, 30);
        quality = bounded(json.optInt("quality", 1), 0, 2);
        primarySd = json.optBoolean("sd", false);
        fallbackEnabled = json.optBoolean("fallback", false);
        internalLimitGb = Math.max(1, json.optInt("internalLimit", 10));
        sdLimitGb = Math.max(1, json.optInt("sdLimit", 10));
        internalKeepFree = json.optBoolean("internalKeepFree", false);
        sdKeepFree = json.optBoolean("sdKeepFree", false);
        internalFreeGb = Math.max(1, json.optInt("internalFreeGb", 1));
        sdFreeGb = Math.max(1, json.optInt("sdFreeGb", 1));
        oemCleanup = json.optBoolean("oemCleanup", false);
        // Zero is an absent user limit: use the selected volume's full byte capacity.
        oemLimitGb = json.has("oemQuota") ? Math.max(1, json.optInt("oemQuota", 1)) : 0;
        channels = CameraChannelBindings.decode(json.optString(CameraChannelBindings.KEY));
        cameraOrder = order(json.optString("order", "0,1,2,3"));
    }

    public static MotionConfig read(Context context) {
        SharedPreferences screen = context.getSharedPreferences(SCREEN_PREFS, Context.MODE_PRIVATE);
        SharedPreferences recording = context.getSharedPreferences(RECORDING_PREFS, Context.MODE_PRIVATE);
        int selectedMode = MotionRecordingMode.read(recording);
        SharedPreferences common = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (common.getInt(RecordingWidgetStore.MODE, -1) != selectedMode)
            common.edit().putInt(RecordingWidgetStore.MODE, selectedMode).apply();
        JSONObject json = new JSONObject(recording.getAll());
        int lock = normalizeLockMode(screen.getInt("lock", 1));
        try {
            SharedPreferences settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
            json.put(CameraChannelBindings.KEY, CameraChannelBindings.load(settings).toString());
            json.put("cellularMode", cellularMode(settings));
            json.put("restoreCellular", cellularMode(settings) == 1);
            json.put("screenOffAfterCellular", settings.getBoolean(CELLULAR_SCREEN_OFF_PREF, true));
            json.put("cellularGeneration", settings.getLong(CELLULAR_GENERATION_PREF, 0));
            json.put("warning", screen.getBoolean("enabled", false));
            json.put("warningWithRecording", settings.getBoolean(WARNING_WITH_RECORDING, true));
            json.put("recordingSensitivity", screen.getInt(KEY_RECORDING_SENSITIVITY,
                    DEFAULT_RECORDING_SENSITIVITY));
            json.put("lock", lock);
            json.put("remoteViewingEnabled", CameraChargeSettings.isRemoteViewingEnabled(context));
            json.put("chargeSocThreshold", CameraChargeSettings.getSocThresholdPercent(context));
            json.put("chargeVoltageTenths", CameraChargeSettings.getVoltageThresholdTenths(context));
            json.put("chargeSocEnabled", CameraChargeSettings.isSocEnabled(context));
            json.put("chargeVoltageSource", CameraChargeSettings.getVoltageSource(context));
            json.put("chargeSupplyVoltageTenths", CameraChargeSettings.getSupplyVoltageThresholdTenths(context));
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        return new MotionConfig(json);
    }

    public static MotionConfig readEffective(Context context) {
        return MotionOemSupport.effective(context, read(context));
    }

    public static MotionConfig parse(String json) throws JSONException {
        if (json == null || json.length() > 8192) throw new JSONException("invalid motion config");
        return new MotionConfig(new JSONObject(json));
    }

    public static int normalizeLockMode(int value) { return value == 0 ? 0 : 1; }
    public static int nativeSensitivityFor(int recordingSensitivity) {
        return 3 - bounded(recordingSensitivity, 0, 2);
    }
    public static int rThresholdMsFor(int recordingSensitivity) {
        switch (bounded(recordingSensitivity, 0, 2)) {
            case 0: return 6_000;
            case 1: return 3_000;
            default: return 0;
        }
    }

    public boolean motionEnabled() { return warningEnabled || recordingEnabled; }
    /** Effective runtime settings only; the app's saved choices are retained. */
    MotionConfig withoutMotionDetection() {
        try {
            JSONObject json = new JSONObject(toJson()).put("warning", false).put("recordingAllowed", false);
            return new MotionConfig(json);
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public boolean anyEnabled() { return motionEnabled() || remoteViewingEnabled; }
    MotionConfig completedRecording() {
        try { return parse(new JSONObject(toJson()).put(MotionRecordingMode.KEY, MotionRecordingMode.OFF)
                .put("enabled", false).toString()); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public static int cellularMode(SharedPreferences settings) {
        return settings.contains(CELLULAR_MODE_PREF) ? bounded(settings.getInt(CELLULAR_MODE_PREF, 0), 0, 2)
                : settings.getBoolean(CELLULAR_PREF, false) ? 1 : 0;
    }
    public boolean requiresHelper() { return anyEnabled() || restoreCellular; }
    boolean onlyInPlaceMotionChangesDifferFrom(MotionConfig other) {
        return other != null && (warningSelected != other.warningSelected || warningWithRecording != other.warningWithRecording
                || cellularMode != other.cellularMode || warningEnabled != other.warningEnabled
                || recordingEnabled != other.recordingEnabled
                || recordingMode != other.recordingMode || recordingRevision != other.recordingRevision
                || !channels.equals(other.channels)
                || !sameChargeSettings(other)
                || recordingSensitivity != other.recordingSensitivity
                || restoreCellular != other.restoreCellular || cellularGeneration != other.cellularGeneration
                || screenOffAfterCellular != other.screenOffAfterCellular)
                && sameOutsideInPlaceMotionChanges(other);
    }
    boolean onlyCellularChannelOrChargeChangesDifferFrom(MotionConfig other) {
        return other != null && warningEnabled == other.warningEnabled
                && recordingEnabled == other.recordingEnabled && recordingSensitivity == other.recordingSensitivity
                && onlyInPlaceMotionChangesDifferFrom(other);
    }
    boolean onlyRecordingSensitivityDiffersFrom(MotionConfig other) {
        return other != null && recordingSensitivity != other.recordingSensitivity
                && warningEnabled == other.warningEnabled
                && recordingEnabled == other.recordingEnabled
                && sameChargeSettings(other)
                && sameOutsideInPlaceMotionChanges(other);
    }
    boolean sameChargeSettings(MotionConfig other) {
        return other != null && chargeSocThresholdPercent == other.chargeSocThresholdPercent
                && chargeVoltageThresholdTenths == other.chargeVoltageThresholdTenths
                && chargeSocEnabled == other.chargeSocEnabled
                && chargeVoltageSource == other.chargeVoltageSource
                && chargeSupplyVoltageThresholdTenths == other.chargeSupplyVoltageThresholdTenths;
    }
    private boolean sameOutsideInPlaceMotionChanges(MotionConfig other) {
        return audioEnabled == other.audioEnabled
                && remoteViewingEnabled == other.remoteViewingEnabled
                && lockCondition == other.lockCondition
                && beforeSeconds == other.beforeSeconds && afterSeconds == other.afterSeconds
                && quality == other.quality && primarySd == other.primarySd
                && fallbackEnabled == other.fallbackEnabled
                && internalKeepFree == other.internalKeepFree && sdKeepFree == other.sdKeepFree
                && oemCleanup == other.oemCleanup && internalLimitGb == other.internalLimitGb
                && sdLimitGb == other.sdLimitGb && internalFreeGb == other.internalFreeGb
                && sdFreeGb == other.sdFreeGb && oemLimitGb == other.oemLimitGb
                && Arrays.equals(cameraOrder, other.cameraOrder);
    }
    boolean eligible(int power, int lock) {
        return motionEnabled() && power == 0 && (lockCondition == 0 || lockCondition == 1 && lock == 2);
    }
    public int width() { return quality == 0 ? 1280 : quality == 1 ? 1920 : 2560; }
    public int height() { return width() * 9 / 16; }
    public int bitrate() { return quality == 0 ? 2_000_000 : quality == 1 ? 4_000_000 : 8_000_000; }

    boolean sameSettings(MotionConfig other) {
        return other != null
                && warningSelected == other.warningSelected && warningWithRecording == other.warningWithRecording
                && recordingEnabled == other.recordingEnabled && recordingAllowed == other.recordingAllowed
                && recordingMode == other.recordingMode && recordingRevision == other.recordingRevision
                && recordingSensitivity == other.recordingSensitivity && audioEnabled == other.audioEnabled
                && cellularMode == other.cellularMode && restoreCellular == other.restoreCellular
                && cellularGeneration == other.cellularGeneration && screenOffAfterCellular == other.screenOffAfterCellular
                && remoteViewingEnabled == other.remoteViewingEnabled && lockCondition == other.lockCondition
                && chargeSocEnabled == other.chargeSocEnabled && chargeSocThresholdPercent == other.chargeSocThresholdPercent
                && chargeVoltageThresholdTenths == other.chargeVoltageThresholdTenths
                && chargeVoltageSource == other.chargeVoltageSource
                && chargeSupplyVoltageThresholdTenths == other.chargeSupplyVoltageThresholdTenths
                && beforeSeconds == other.beforeSeconds && afterSeconds == other.afterSeconds && quality == other.quality
                && primarySd == other.primarySd && fallbackEnabled == other.fallbackEnabled
                && internalLimitGb == other.internalLimitGb && sdLimitGb == other.sdLimitGb
                && internalKeepFree == other.internalKeepFree && sdKeepFree == other.sdKeepFree
                && internalFreeGb == other.internalFreeGb && sdFreeGb == other.sdFreeGb
                && oemCleanup == other.oemCleanup && oemLimitGb == other.oemLimitGb
                && channels.equals(other.channels) && java.util.Arrays.equals(cameraOrder, other.cameraOrder);
    }

    public String toJson() {
        try {
            return new JSONObject().put("warning", warningSelected).put("warningWithRecording", warningWithRecording).put("enabled", recordingEnabled)
                    .put(MotionRecordingMode.KEY, recordingMode).put(MotionRecordingMode.REVISION, recordingRevision)
                    .put("recordingAllowed", recordingAllowed)
                    .put(CameraChannelBindings.KEY, channels.toString())
                    .put("cellularMode", cellularMode).put("restoreCellular", restoreCellular).put("cellularGeneration", cellularGeneration)
                    .put("screenOffAfterCellular", screenOffAfterCellular)
                    .put("remoteViewingEnabled", remoteViewingEnabled)
                    .put("chargeSocThreshold", chargeSocThresholdPercent)
                    .put("chargeVoltageTenths", chargeVoltageThresholdTenths)
                    .put("chargeSocEnabled", chargeSocEnabled)
                    .put("chargeVoltageSource", chargeVoltageSource)
                    .put("chargeSupplyVoltageTenths", chargeSupplyVoltageThresholdTenths)
                    .put("recordingSensitivity", recordingSensitivity)
                    .put("audio", audioEnabled).put("lock", lockCondition)
                    .put("before", beforeSeconds).put("after", afterSeconds).put("quality", quality)
                    .put("sd", primarySd).put("fallback", fallbackEnabled)
                    .put("internalLimit", internalLimitGb).put("sdLimit", sdLimitGb)
                    .put("internalKeepFree", internalKeepFree).put("sdKeepFree", sdKeepFree)
                    .put("internalFreeGb", internalFreeGb).put("sdFreeGb", sdFreeGb)
                    .put("oemCleanup", oemCleanup).put("oemQuota", oemLimitGb == 0 ? null : oemLimitGb)
                    .put("order", cameraOrder[0] + "," + cameraOrder[1] + "," + cameraOrder[2] + "," + cameraOrder[3])
                    .toString();
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    MotionConfig cameraConfig() {
        try {
            JSONObject json = new JSONObject(toJson());
            json.remove("oemCleanup");
            json.remove("oemQuota");
            return new MotionConfig(json);
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static int bounded(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    private static int[] order(String value) {
        String[] parts = value.split(",");
        if (parts.length != 4) return new int[]{0, 1, 2, 3};
        int[] result = new int[4];
        int seen = 0;
        try {
            for (int i = 0; i < 4; i++) {
                int direction = Integer.parseInt(parts[i].trim());
                if (direction < 0 || direction > 3 || (seen & (1 << direction)) != 0)
                    return new int[]{0, 1, 2, 3};
                result[i] = direction;
                seen |= 1 << direction;
            }
        } catch (NumberFormatException invalid) { return new int[]{0, 1, 2, 3}; }
        return result;
    }
}
