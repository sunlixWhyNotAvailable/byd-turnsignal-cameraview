package com.byd.extend;

import android.os.IBinder;

final class TurnSignalShellProtocol {
    static final String SERVICE_NAME = "byd_extend_guard";
    static final String PROCESS_NAME = "bydextend_helper";
    static final String HELPER_CLASS =
            "com.byd.extend.TurnSignalShellMain";
    static final String DESCRIPTOR =
            "com.byd.extend.ITurnSignalShell";
    static final String CALLBACK_DESCRIPTOR =
            "com.byd.extend.ITurnSignalShellCallback";
    static final String LOCK_PATH = "/data/local/tmp/bydextend_helper.lock";
    static final String LOG_PATH = "/data/local/tmp/bydextend_helper.log";
    static final int VERSION = 79;
    static final int CAMERA_INIT_TERMINAL = -1001;
    static final int MOTION_BIND_REJECTED = -1002;
    static final int MOTION_BIND_REJECTED_TERMINAL = -1003;

    static final int TX_PING = IBinder.FIRST_CALL_TRANSACTION;
    static final int TX_REGISTER_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 1;
    static final int TX_CONFIGURE_GUARD = IBinder.FIRST_CALL_TRANSACTION + 2;
    static final int TX_SET_MANUAL_STATE = IBinder.FIRST_CALL_TRANSACTION + 3;
    static final int TX_REPORT_STATUS = IBinder.FIRST_CALL_TRANSACTION + 4;
    static final int TX_ATTACH_CONTROLLER = IBinder.FIRST_CALL_TRANSACTION + 5;
    static final int TX_SHUTDOWN = IBinder.FIRST_CALL_TRANSACTION + 6;
    static final int TX_CONFIGURE_MUSIC = IBinder.FIRST_CALL_TRANSACTION + 7;
    static final int TX_CONFIGURE_PARKING_RADAR = IBinder.FIRST_CALL_TRANSACTION + 8;
    static final int TX_CONFIGURE_AVAS = IBinder.FIRST_CALL_TRANSACTION + 9;
    static final int TX_INSTALL_AVAS_ASSET = IBinder.FIRST_CALL_TRANSACTION + 10;
    static final int TX_INSTALL_ENGINE_PACK = IBinder.FIRST_CALL_TRANSACTION + 33;
    static final int TX_LOG_SHARE = IBinder.FIRST_CALL_TRANSACTION + 34;
    static final int TX_REPLAY_STEERING_KEY = IBinder.FIRST_CALL_TRANSACTION + 35;
    static final int TX_LEGACY_ACCESSIBILITY_RESTART = IBinder.FIRST_CALL_TRANSACTION + 36;
    static final int TX_RECORDING_WIDGET_REFRESH = IBinder.FIRST_CALL_TRANSACTION + 37;
    static final int TX_TPMS_READ = IBinder.FIRST_CALL_TRANSACTION + 38;
    static final int TX_TPMS_WRITE = IBinder.FIRST_CALL_TRANSACTION + 39;
    static final int TX_TPMS_RESTORE = IBinder.FIRST_CALL_TRANSACTION + 40;
    static final int TX_TPMS_STATUS = IBinder.FIRST_CALL_TRANSACTION + 41;
    static final int TX_TPMS_CHECK_VEHICLE = IBinder.FIRST_CALL_TRANSACTION + 42;
    static final int TX_ADAS_PACKAGE = IBinder.FIRST_CALL_TRANSACTION + 43;
    static final int TX_DASHBOARD_CONNECT = IBinder.FIRST_CALL_TRANSACTION + 44;
    static final int TX_TASK_BACKGROUND = IBinder.FIRST_CALL_TRANSACTION + 45;
    static final int TX_TASK_WATCH = IBinder.FIRST_CALL_TRANSACTION + 46;
    static final int TX_START_AVAS_MANUAL = IBinder.FIRST_CALL_TRANSACTION + 11;
    static final int TX_STOP_AVAS_MANUAL = IBinder.FIRST_CALL_TRANSACTION + 12;
    static final int TX_REPORT_AVAS_STATUS = IBinder.FIRST_CALL_TRANSACTION + 13;
    static final int TX_SHUTDOWN_KEEPING_AVAS = IBinder.FIRST_CALL_TRANSACTION + 14;
    static final int TX_START_AVAS_AUDITION = IBinder.FIRST_CALL_TRANSACTION + 15;
    static final int TX_STOP_AVAS_AUDITION = IBinder.FIRST_CALL_TRANSACTION + 16;
    static final int TX_CONFIGURE_LOGGING = IBinder.FIRST_CALL_TRANSACTION + 17;
    static final int TX_START_AVAS_MICROPHONE = IBinder.FIRST_CALL_TRANSACTION + 18;
    static final int TX_STOP_AVAS_MICROPHONE = IBinder.FIRST_CALL_TRANSACTION + 19;
    static final int TX_SET_AVAS_MICROPHONE_VOLUME = IBinder.FIRST_CALL_TRANSACTION + 20;
    static final int TX_START_AVAS_ENGINE = IBinder.FIRST_CALL_TRANSACTION + 21;
    static final int TX_STOP_AVAS_ENGINE = IBinder.FIRST_CALL_TRANSACTION + 22;
    static final int TX_DISPATCH_MUSIC_KEY = IBinder.FIRST_CALL_TRANSACTION + 23;
    static final int TX_MUSIC_FOREGROUND = IBinder.FIRST_CALL_TRANSACTION + 24;
    static final int TX_TOGGLE_AVAS_ENGINE = IBinder.FIRST_CALL_TRANSACTION + 25;
    static final int TX_CONFIGURE_REVERSE_STEERING = IBinder.FIRST_CALL_TRANSACTION + 26;
    static final int TX_CAMERA_RUNTIME = IBinder.FIRST_CALL_TRANSACTION + 27;
    static final int TX_READ_CAMERA_RENDERER_MARKER = IBinder.FIRST_CALL_TRANSACTION + 28;
    static final int TX_CONFIGURE_RESCUE = IBinder.FIRST_CALL_TRANSACTION + 29;
    static final int TX_SET_MOTION_TELEMETRY = IBinder.FIRST_CALL_TRANSACTION + 30;
    static final int TX_CONFIGURE_HAZARD_THANKS = IBinder.FIRST_CALL_TRANSACTION + 31;
    static final int TX_START_HAZARD_THANKS = IBinder.FIRST_CALL_TRANSACTION + 32;
    static final int CB_EVENT = IBinder.FIRST_CALL_TRANSACTION;

    static final int AVAS_MIC_FORMAT_PCM_S16LE_MONO_16KHZ = 1;

    private TurnSignalShellProtocol() {}

    static String compatibilityError(int protocol, int build) {
        if (protocol != VERSION) return "protocol_mismatch";
        if (build != BuildConfig.VERSION_CODE) return "build_mismatch";
        return "";
    }

    static boolean isCallerAllowed(int actualUid, int appUid) {
        return actualUid == appUid;
    }

    static boolean isPayloadAllowed(int payload) {
        return payload >= 0 && payload <= 3;
    }

    static boolean isAvasProfileAllowed(String profileId) {
        return AvasConfig.PROFILE_IDS.contains(profileId);
    }

    static boolean isAvasAssetAllowed(String assetId) {
        return assetId != null && assetId.matches("[0-9a-f]{32}");
    }

    static boolean isAvasSessionAllowed(String sessionId) {
        return sessionId != null && sessionId.matches("[0-9a-f]{32}");
    }

    static boolean isAvasMicrophoneFormatAllowed(int format) {
        return format == AVAS_MIC_FORMAT_PCM_S16LE_MONO_16KHZ;
    }

    static boolean isAvasMicrophoneVolumeAllowed(int volume) {
        return volume >= 0 && volume <= 100;
    }
}
