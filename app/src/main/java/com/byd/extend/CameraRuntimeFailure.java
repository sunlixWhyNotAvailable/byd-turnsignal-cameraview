package com.byd.extend;

import android.os.Parcel;

/** Explicit initialization result; the full cause is journaled under its diagnostic reference. */
final class CameraRuntimeFailure extends IllegalStateException {
    final int errorCode;

    CameraRuntimeFailure(int errorCode, String diagnostic) {
        super(diagnostic);
        this.errorCode = errorCode;
    }

    void writeReply(Parcel reply) {
        reply.writeNoException();
        reply.writeInt(errorCode);
        reply.writeString(getMessage());
    }

    static int readReply(Parcel reply) {
        reply.readException();
        int result = reply.readInt();
        if (result == TurnSignalShellProtocol.CAMERA_INIT_TERMINAL
                || result == TurnSignalShellProtocol.MOTION_BIND_REJECTED
                || result == TurnSignalShellProtocol.MOTION_BIND_REJECTED_TERMINAL)
            throw new CameraRuntimeFailure(result, reply.readString());
        if (result != 0 && result != 1)
            throw new IllegalStateException("invalid camera runtime result: " + result);
        return result;
    }
}
