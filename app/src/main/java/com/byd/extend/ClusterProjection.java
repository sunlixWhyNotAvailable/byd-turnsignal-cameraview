package com.byd.extend;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import java.io.IOException;

/** Fixed read and projection operations. Runs only on the helper's own worker thread. */
final class ClusterProjection {
    private static final String DESCRIPTOR = "android.os.IAutoContainer";
    private static final int NAVIGATION_TYPE = 0x40C03032;
    static final int SHOW = 16, END = 18;
    static final int PARTIAL = 17; // only BYD HUD sends it

    private static void requireShell() {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != Process.myUid())
            throw new SecurityException("cluster command requires the shell worker");
    }

    static int readNavigation() throws Exception {
        requireShell();
        Class<?> ids = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds$Instrument");
        if (ids.getField("INSTRUMENT_NAVI_TYPE").getInt(null) != NAVIGATION_TYPE)
            throw new UnsupportedOperationException("different INSTRUMENT_NAVI_TYPE");
        IBinder service = AvasAutoService.resolve(null);
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(service.getInterfaceDescriptor());
            data.writeInt(1007);
            data.writeInt(NAVIGATION_TYPE);
            if (!service.transact(5, data, reply, 0))
                throw new IOException("INSTRUMENT_NAVI_TYPE GET transaction 5 rejected");
            return navigationMode(reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static int navigationMode(Parcel reply) throws IOException {
        if (reply.dataAvail() < 4)
            throw new IOException("INSTRUMENT_NAVI_TYPE GET reply incomplete: " + reply.dataAvail() + " bytes");
        int status = reply.readInt();
        if (reply.dataAvail() < 4)
            throw new IOException("INSTRUMENT_NAVI_TYPE GET reply incomplete: status=" + status + "; mode missing");
        int mode = reply.readInt();
        if (status != 0)
            throw new IOException("INSTRUMENT_NAVI_TYPE GET status=" + status + " value=" + mode);
        if (mode < 1 || mode > 4) throw new IllegalStateException("INSTRUMENT_NAVI_TYPE=" + mode);
        return mode;
    }

    // Service availability does not establish who currently owns a projection.
    static IBinder service() throws Exception {
        requireShell();
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("checkService", String.class).invoke(null, "auto_container");
        if (binder == null) throw new IOException("checkService(auto_container) returned null");
        String descriptor = binder.getInterfaceDescriptor();
        if (!DESCRIPTOR.equals(descriptor)) throw new IOException("auto_container descriptor=" + descriptor);
        return binder;
    }

    static ClusterFullscreenProtocol.Result send(IBinder service, int command) {
        if (command != SHOW && command != END) throw new IllegalArgumentException("projection " + command);
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        boolean submitted = false;
        try {
            requireShell();
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(1000);
            data.writeInt(command);
            data.writeString("");
            submitted = true;
            if (!service.transact(2, data, reply, 0))
                return new ClusterFullscreenProtocol.Result("auto_container transaction 2 rejected", false, false);
            reply.readException();
            if (reply.dataAvail() < 4) throw new IOException("auto_container missing result");
            int rc = reply.readInt();
            return new ClusterFullscreenProtocol.Result(rc == 1 ? "" : "auto_container rc=" + rc,
                    false, rc > 1);
        } catch (Exception error) {
            return new ClusterFullscreenProtocol.Result(ClusterFullscreenProtocol.stackTrace(error),
                    false, submitted && !(error instanceof SecurityException));
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
