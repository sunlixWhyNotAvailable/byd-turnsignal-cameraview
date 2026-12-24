package com.byd.extend;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import java.util.Arrays;

/** Hands BYD HUD a direct Binder to the running helper. After this exchange both sides talk without the app. */
public final class DashboardCoordinationService extends Service {
    static final String ACTION = "com.byd.apps.dashboard.COORDINATION";
    static final String READY = "com.byd.apps.dashboard.READY";

    private final Binder endpoint = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code != DashboardLink.CONNECT) return super.onTransact(code, data, reply, flags);
            int caller = Binder.getCallingUid();
            requireHud(caller);
            data.enforceInterface(DashboardLink.CONNECT_INTERFACE);
            Bundle request = data.readBundle(getClass().getClassLoader());
            IBinder hud = request == null ? null : request.getBinder("hud");
            Bundle answer = new Bundle();
            answer.putInt("protocol", DashboardLink.PROTOCOL);
            if (hud != null && request.getInt("protocol") == DashboardLink.PROTOCOL
                    && !GuardRecovery.isUserShutdownActive(DashboardCoordinationService.this)) {
                IBinder display = CameraRuntimeClient.connectDashboard(hud, caller);
                if (display != null) answer.putBinder("display", display);
            }
            reply.writeNoException();
            reply.writeBundle(answer);
            return true;
        }
    };

    private void requireHud(int uid) {
        PackageManager packages = getPackageManager();
        String[] names = packages.getPackagesForUid(uid);
        if (names == null || !Arrays.asList(names).contains(DashboardLink.HUD_PACKAGE)
                || packages.checkSignatures(Process.myUid(), uid) != PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("BYD HUD with the same signature required");
    }

    @Override public IBinder onBind(Intent intent) {
        return intent != null && ACTION.equals(intent.getAction()) ? endpoint : null;
    }
}
