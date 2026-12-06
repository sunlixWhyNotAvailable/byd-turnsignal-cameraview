package com.byd.extend;

import android.Manifest;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;

/** App-owned, DUMP-protected persistence endpoint for shared camera preferences. */
public final class CameraModeSettings extends ContentProvider {
    public static final String AUTHORITY = "com.byd.extend.camera_modes";
    static final String METHOD_BLIND_WINDOWS = "connectTabletBlindWindows";
    public static final String METHOD_SNAPSHOT = "snapshot";
    public static final String METHOD_SET = "set";
    public static final String METHOD_SET_SETTING = "setSetting";
    static final String METHOD_COMPLETE_RECORDING = "completeRecording";
    static final String METHOD_WIDGET = "recordingWidget";
    static final String METHOD_WIDGET_MODE = "recordingWidgetMode";
    public static final String SETTING_RECORDING_MODE = "recordingMode";
    public static final String SETTING_MIRROR_CABIN = "mirrorCabin";
    public static final String SETTING_RECORDING_SENSITIVITY = "recordingSensitivity";
    public static final String SETTING_VIEWING_QUALITY = "viewingQuality";
    public static final String SETTING_INITIAL_VIEW = "initialView";
    public static final String MODE_TABLET = "tablet";
    public static final String MODE_RECORDING = "recording";

    private static final String TAG = "CameraModeSettings";
    private static final String KEY_ENABLED = "enabled";

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (METHOD_BLIND_WINDOWS.equals(method))
            return connectBlindWindows(extras);
        if (METHOD_COMPLETE_RECORDING.equals(method)) verifyMotionCaller();
        else if (METHOD_WIDGET.equals(method) || METHOD_WIDGET_MODE.equals(method)) verifyRuntimeCaller();
        else verifyCaller();
        long callerIdentity = Binder.clearCallingIdentity();
        try {
            if (METHOD_COMPLETE_RECORDING.equals(method)) {
                if (extras == null || extras.size() != 1 || !(extras.get("revision") instanceof Long))
                    throw new IllegalArgumentException("recording completion requires one revision");
                boolean changed = MotionRecordingMode.complete(getContext().getSharedPreferences(
                        MotionConfig.RECORDING_PREFS, Context.MODE_PRIVATE), extras.getLong("revision"));
                if (changed) {
                    MotionRuntime.settingsChanged(getContext());
                    RecordingWidgetStore.notifyRuntime(getContext());
                }
                Bundle result = new Bundle(); result.putBoolean("completed", true); return result;
            }
            if (METHOD_WIDGET.equals(method)) return RecordingWidgetStore.provider(getContext(), extras);
            if (METHOD_SNAPSHOT.equals(method)) {
                if (arg != null || extras != null && !extras.isEmpty())
                    throw new IllegalArgumentException("snapshot accepts no arguments");
                return snapshot(getContext());
            }
            boolean setting = METHOD_SET_SETTING.equals(method) || METHOD_WIDGET_MODE.equals(method);
            if (METHOD_WIDGET_MODE.equals(method) && !SETTING_RECORDING_MODE.equals(arg))
                throw new IllegalArgumentException("widget may change only recording mode");
            if (!METHOD_SET.equals(method) && !setting)
                throw new IllegalArgumentException("unsupported camera mode operation");
            String valueKey = setting ? "value" : KEY_ENABLED;
            if (extras == null || extras.size() != 1 || !extras.containsKey(valueKey))
                throw new IllegalArgumentException("set requires exactly one " + valueKey + " value");
            Object value = extras.get(valueKey);
            if (setting) validateSetting(arg, value);
            else if (!(value instanceof Boolean))
                throw new IllegalArgumentException("set requires one boolean enabled value");
            try {
                if (setting) {
                    if (SETTING_RECORDING_MODE.equals(arg)) MotionRuntime.setRecordingMode(getContext(), (Integer) value);
                    else persistSettingPreference(getContext(), arg, value, "html");
                    if (SETTING_RECORDING_SENSITIVITY.equals(arg))
                        MotionRuntime.settingsChanged(getContext());
                } else MotionRuntime.setModeEnabled(getContext(), arg, (Boolean) value);
                return snapshot(getContext());
            } catch (CameraModeClient.ModeException failure) {
                String reference = UUID.randomUUID().toString();
                Bundle result;
                try {
                    result = snapshot(getContext());
                } catch (Throwable snapshotFailure) {
                    failure.addSuppressed(snapshotFailure);
                    result = new Bundle();
                    result.putBoolean("available", false);
                    result.putString("applyState", "error");
                }
                Log.e(TAG, "camera_setting_set_failed operation=" + method + " setting=" + arg
                        + " code=" + failure.code()
                        + " reference=" + reference, failure);
                com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(getContext());
                com.byd.extend.remote.CameraViewingDiagnostics.failure(
                        "camera_setting_set_failed_" + reference, "shared", failure);
                result.putString("requestError", failure.code());
                result.putString("errorRef", reference);
                return result;
            }
        } catch (RuntimeException failure) {
            Log.e(TAG, "camera_mode_operation_failed operation=" + method, failure);
            com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(getContext());
            com.byd.extend.remote.CameraViewingDiagnostics.failure("camera_mode_" + method, "shared", failure);
            throw failure;
        } finally {
            Binder.restoreCallingIdentity(callerIdentity);
        }
    }

    /** Strict value types are shared by HTTP intake, Binder and local persistence. */
    public static void validateSetting(String setting, Object value) {
        if (SETTING_RECORDING_MODE.equals(setting) && value instanceof Integer) {
            MotionRecordingMode.validate((Integer) value); return;
        }
        if (SETTING_MIRROR_CABIN.equals(setting) && value instanceof Boolean) return;
        if (SETTING_RECORDING_SENSITIVITY.equals(setting) && value instanceof Integer
                && (Integer) value >= 0 && (Integer) value <= 2) return;
        if (SETTING_VIEWING_QUALITY.equals(setting) && value instanceof Integer) {
            com.byd.extend.remote.ViewerQuality.validate((Integer) value); return;
        }
        if (SETTING_INITIAL_VIEW.equals(setting) && value instanceof Integer) {
            RemoteCameraView.initialView((Integer) value); return;
        }
        throw new IllegalArgumentException("invalid camera setting/value: " + setting);
    }

    public static void setRecordingSensitivity(Context context, int value)
            throws CameraModeClient.ModeException {
        persistSettingPreference(context, SETTING_RECORDING_SENSITIVITY, value);
        MotionRuntime.settingsChanged(context);
    }

    public static boolean persistSettingPreference(Context context, String setting, Object value)
            throws CameraModeClient.ModeException {
        return persistSettingPreference(context, setting, value, "android");
    }

    private static boolean persistSettingPreference(Context context, String setting, Object value,
            String source) throws CameraModeClient.ModeException {
        if (context == null) throw modeFailure("invalid_request",
                new IllegalArgumentException("context required"));
        try {
            validateSetting(setting, value);
            boolean mirror = SETTING_MIRROR_CABIN.equals(setting);
            boolean sensitivity = SETTING_RECORDING_SENSITIVITY.equals(setting);
            SharedPreferences preferences = context.getSharedPreferences(
                    sensitivity ? MotionConfig.SCREEN_PREFS : "settings", Context.MODE_PRIVATE);
            String key = mirror ? RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY
                    : sensitivity ? MotionConfig.KEY_RECORDING_SENSITIVITY
                    : SETTING_VIEWING_QUALITY.equals(setting) ? com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY
                    : RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY;
            Object previous = mirror ? preferences.getBoolean(key, false)
                    : preferences.getInt(key, sensitivity ? MotionConfig.DEFAULT_RECORDING_SENSITIVITY : 0);
            if (previous.equals(value)) return false;
            SharedPreferences.Editor editor = preferences.edit();
            if (mirror) editor.putBoolean(key, (Boolean) value);
            else editor.putInt(key, (Integer) value);
            if (!editor.commit()) throw new IllegalStateException("SharedPreferences commit returned false");
            com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(context);
            com.byd.extend.remote.CameraViewingDiagnostics.detail("camera_setting_saved", "shared",
                    "setting=" + setting + " old=" + previous + " new=" + value + " source=" + source);
            return true;
        } catch (IllegalArgumentException failure) {
            throw modeFailure("invalid_setting", failure);
        } catch (RuntimeException failure) {
            throw modeFailure("persistence_failed", failure);
        }
    }

    /** Shared local/remote write path. The editor touches only the selected mode key. */
    static boolean persistModePreference(Context context, String mode, boolean enabled)
            throws CameraModeClient.ModeException {
        if (context == null) throw modeFailure("invalid_request",
                new IllegalArgumentException("context required"));
        String preferencesName;
        if (MODE_TABLET.equals(mode)) preferencesName = MotionConfig.SCREEN_PREFS;
        else if (MODE_RECORDING.equals(mode)) preferencesName = MotionConfig.RECORDING_PREFS;
        else throw modeFailure("invalid_mode", new IllegalArgumentException("unsupported mode"));

        Context application = context.getApplicationContext();
        Context target = application == null ? context : application;
        if (MODE_RECORDING.equals(mode) && enabled
                && !com.byd.extend.ui.motion.MotionRecordingModelKt
                        .motionRecordingStoragePermissionGranted(target))
            throw modeFailure("permission_required",
                    new SecurityException("Motion recording storage permission is not granted"));

        SharedPreferences preferences = target.getSharedPreferences(preferencesName, Context.MODE_PRIVATE);
        if (MODE_RECORDING.equals(mode)) return MotionRecordingMode.save(preferences,
                enabled ? MotionRecordingMode.ALWAYS : MotionRecordingMode.OFF);
        if (preferences.getBoolean(KEY_ENABLED, false) == enabled) return false;
        if (!preferences.edit().putBoolean(KEY_ENABLED, enabled).commit())
            throw modeFailure("persistence_failed",
                    new IllegalStateException("SharedPreferences commit returned false"));
        return true;
    }

    private static Bundle snapshot(Context context) {
        MotionConfig config = MotionConfig.readEffective(context);
        Bundle result = new Bundle();
        result.putBoolean("available", true);
        result.putBoolean("motionAvailable", MotionOemSupport.isAvailable(context));
        result.putBoolean("tabletEnabled", config.warningSelected);
        result.putBoolean("recordingEnabled", config.recordingEnabled);
        result.putInt(SETTING_RECORDING_MODE, config.recordingMode);
        result.putBoolean(SETTING_MIRROR_CABIN, context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, false));
        result.putInt(SETTING_RECORDING_SENSITIVITY, config.recordingSensitivity);
        SharedPreferences viewing = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        result.putInt(SETTING_VIEWING_QUALITY, viewing.getInt(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY, 0));
        result.putInt(SETTING_INITIAL_VIEW, viewing.getInt(RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY, 0));
        try {
            JSONObject status = MotionRuntime.applyStatus(config.toJson());
            result.putString("applyState", status.getString("applyState"));
            if (status.has("error")) result.putString("error", status.getString("error"));
            if (status.has("errorRef")) result.putString("errorRef", status.getString("errorRef"));
        } catch (JSONException failure) {
            throw new IllegalStateException("invalid Motion apply status", failure);
        }
        return result;
    }

    private Bundle connectBlindWindows(Bundle extras) {
        Context context = getContext();
        context.enforceCallingPermission(Manifest.permission.DUMP, "blind-window access requires DUMP");
        int pid = Binder.getCallingPid();
        if (Binder.getCallingUid() != 2000 || pid <= 0
                || android.os.Build.VERSION.SDK_INT != 29 || !CameraOverlayHost.legacyPlatform())
            throw new SecurityException("legacy blind-window caller denied");
        IBinder events = extras == null ? null : extras.getBinder("callback");
        if (events == null) throw new IllegalArgumentException("missing blind-window callback");
        // Authenticate against the current camera shell before constructing any app-owned window.
        try {
            IBinder shell = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, CameraShellProtocol.SERVICE_NAME);
            if (shell == null || TurnSignalController.readCameraHelperPid(shell) != pid)
                throw new SecurityException("caller is not the registered camera shell");
            Bundle result = new Bundle();
            result.putBinder("windows", CameraShellMain.ShellBinder.appWindows(context, pid, events));
            return result;
        } catch (Exception error) {
            Log.e(TAG, "connect tablet blind windows", error);
            throw new IllegalStateException("connect tablet blind windows", error);
        }
    }

    private IBinder registered(String service) throws Exception {
        return (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, service);
    }

    private void verifyRuntimeCaller() {
        getContext().enforceCallingPermission(Manifest.permission.DUMP, "widget requires DUMP");
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            if (Binder.getCallingUid() != 2000) throw new SecurityException("widget requires shell UID");
            IBinder helper = registered(TurnSignalShellProtocol.SERVICE_NAME);
            if (helper == null) throw new SecurityException("registered runtime missing");
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            if (!helper.transact(TurnSignalShellProtocol.TX_PING, data, reply, 0))
                throw new SecurityException("runtime identity ping rejected");
            reply.readException();
            int protocol = reply.readInt(), build = reply.readInt(), pid = reply.readInt();
            boolean apkMatches = CameraViewingShellProtocol.currentApkIdentity(getContext()).equals(reply.readString());
            if (protocol != TurnSignalShellProtocol.VERSION || build != BuildConfig.VERSION_CODE
                    || pid != Binder.getCallingPid() || !apkMatches || reply.dataAvail() != 0)
                throw new SecurityException("widget runtime identity mismatch: protocol=" + protocol
                        + " build=" + build + " registered_pid=" + pid + " caller_pid=" + Binder.getCallingPid()
                        + " apk_matches=" + apkMatches);
        } catch (Exception failure) {
            com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(getContext());
            com.byd.extend.remote.CameraViewingDiagnostics.failure("recording_widget_caller", "shared", failure);
            throw new SecurityException("widget caller verification failed", failure);
        }
        finally { data.recycle(); reply.recycle(); }
    }

    private void verifyMotionCaller() {
        getContext().enforceCallingPermission(Manifest.permission.DUMP, "recording completion requires DUMP");
        try {
            if (Binder.getCallingUid() != 2000) throw new SecurityException("recording completion requires shell UID");
            IBinder worker = registered(MotionDetectorProtocol.SERVICE_NAME);
            if (MotionDetectorClient.verifiedWorkerPid(worker,
                    CameraViewingShellProtocol.currentApkIdentity(getContext())) != Binder.getCallingPid())
                throw new SecurityException("recording completion worker mismatch");
        } catch (Exception failure) {
            com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(getContext());
            com.byd.extend.remote.CameraViewingDiagnostics.failure("recording_completion_caller", "shared", failure);
            throw new SecurityException("recording completion caller verification failed", failure);
        }
    }

    private void verifyCaller() {
        Context context = getContext();
        if (context == null) throw new IllegalStateException("camera mode provider is not attached");
        context.enforceCallingPermission(Manifest.permission.DUMP,
                "Camera mode access requires DUMP permission");
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();
        try {
            if (callingUid != 2000 || callingPid <= 0)
                throw new SecurityException("camera mode caller is not the shell viewing helper");
            ApplicationInfo app = context.getPackageManager().getApplicationInfo(
                    CameraViewingShellProtocol.OWNER_PACKAGE, 0);
            if (app.uid != Process.myUid())
                throw new SecurityException("Extend provider process UID does not match its package");
            String apkIdentity = CameraViewingShellProtocol.currentApkIdentity(context);
            IBinder current = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class)
                    .invoke(null, CameraViewingShellProtocol.SERVICE_NAME);
            CameraViewingShellProtocol.Identity identity = readCurrentHelperIdentity(current);
            if (!identity.matches(identity.pid, apkIdentity)
                    || identity.pid != callingPid)
                throw new SecurityException("camera mode caller does not match the current APK-verified viewing helper");
        } catch (Exception failure) {
            Log.w(TAG, "camera_mode_caller_denied uid=" + callingUid + " pid=" + callingPid, failure);
            if (failure instanceof SecurityException) throw (SecurityException) failure;
            throw new SecurityException("camera mode caller identity verification failed", failure);
        }
    }

    private static CameraViewingShellProtocol.Identity readCurrentHelperIdentity(IBinder helper)
            throws Exception {
        if (helper == null || !helper.isBinderAlive())
            throw new SecurityException("current viewing helper Binder is unavailable");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraViewingShellProtocol.DESCRIPTOR);
            if (!helper.transact(CameraViewingShellProtocol.TX_PING, data, reply, 0))
                throw new IllegalStateException("current viewing helper rejected identity ping");
            reply.readException();
            int protocol = reply.readInt();
            int build = reply.readInt();
            int uid = reply.readInt();
            int pid = reply.readInt();
            String helperApk = reply.readString();
            if (reply.dataAvail() != 0 || uid != 2000 || pid <= 0
                    || helperApk == null || helperApk.isEmpty())
                throw new SecurityException("current viewing helper returned an invalid identity");
            return new CameraViewingShellProtocol.Identity(protocol, build, uid, pid, helperApk);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static CameraModeClient.ModeException modeFailure(String code, Throwable cause) {
        return new CameraModeClient.ModeException(code, null, cause);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        throw new UnsupportedOperationException("camera mode provider supports call only");
    }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("camera mode provider supports call only");
    }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("camera mode provider supports call only");
    }
    @Override public int update(Uri uri, ContentValues values, String selection,
            String[] selectionArgs) {
        throw new UnsupportedOperationException("camera mode provider supports call only");
    }
}
