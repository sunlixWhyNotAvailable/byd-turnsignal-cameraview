package com.byd.extend;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Process;
import com.byd.extend.remote.CameraViewingDiagnostics;
import java.io.File;
import java.io.IOException;

/** Availability of the installed OEM detector, not a substitute motion algorithm. */
public final class MotionOemSupport {
    private static String lastFailure = "";

    private MotionOemSupport() {}

    static ApplicationInfo require(Context context) throws Exception {
        ApplicationInfo info = context.getPackageManager().getApplicationInfo(
                MotionDetectorProtocol.OEM_PACKAGE, 0);
        if (info.sourceDir == null || !new File(info.sourceDir).canRead())
            throw new IOException("OEM Motion APK is unreadable: " + info.sourceDir);
        if (info.nativeLibraryDir == null || info.nativeLibraryDir.isEmpty())
            throw new IOException("OEM Motion native library directory is missing");
        for (String name : new String[]{"libc++_shared.so", "libSNPE.so", "libnative-lib-motion.so"}) {
            File library = new File(info.nativeLibraryDir, name);
            if (!library.isFile() || !library.canRead())
                throw new IOException("OEM Motion library is missing or unreadable: " + library);
        }
        return info;
    }

    public static synchronized boolean isAvailable(Context context) {
        if (android.os.Build.VERSION.SDK_INT != 29) return true;
        try {
            require(context);
            lastFailure = "";
            return true;
        } catch (Exception failure) {
            String reason = failure.getClass().getName() + ":" + failure.getMessage();
            if (!reason.equals(lastFailure)) {
                lastFailure = reason;
                if (Process.myUid() != 2000) CameraViewingDiagnostics.initializeApp(context);
                CameraViewingDiagnostics.failure("motion_oem_unavailable_uid_" + Process.myUid(),
                        "capability", failure);
            }
            return false;
        }
    }

    static void checkLegacy(Context context) throws Exception {
        if (android.os.Build.VERSION.SDK_INT == 29) require(context);
    }

    static MotionConfig effective(Context context, MotionConfig desired) {
        return desired.motionEnabled() && !isAvailable(context)
                ? desired.withoutMotionDetection() : desired;
    }
}
