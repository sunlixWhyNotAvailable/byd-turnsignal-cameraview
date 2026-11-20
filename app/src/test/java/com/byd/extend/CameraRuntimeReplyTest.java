package com.byd.extend;

import android.os.Parcel;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Tests only the actual Parcel codec, not remote admission or camera initialization. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, manifest = Config.NONE)
public final class CameraRuntimeReplyTest {
    @Test public void rejectionKeepsItsCodeAndDiagnosticReferenceAcrossParcel() {
        for (int code : new int[]{TurnSignalShellProtocol.CAMERA_INIT_TERMINAL,
                TurnSignalShellProtocol.MOTION_BIND_REJECTED,
                TurnSignalShellProtocol.MOTION_BIND_REJECTED_TERMINAL}) {
            Parcel parcel = Parcel.obtain();
            try {
                new CameraRuntimeFailure(code, "diagnostic=123-camera-init-4").writeReply(parcel);
                parcel.setDataPosition(0);
                CameraRuntimeFailure failure = assertThrows(CameraRuntimeFailure.class,
                        () -> CameraRuntimeFailure.readReply(parcel));
                assertEquals(code, failure.errorCode);
                assertEquals("diagnostic=123-camera-init-4", failure.getMessage());
                assertEquals(0, parcel.dataAvail());
            } finally { parcel.recycle(); }
        }
    }

    @Test public void successPreservesFollowingPayloadAndUnknownStatusIsRejected() {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeNoException(); parcel.writeInt(1); parcel.writeString("source-epoch");
            parcel.setDataPosition(0);
            assertEquals(1, CameraRuntimeFailure.readReply(parcel));
            assertEquals("source-epoch", parcel.readString());
            assertEquals(0, parcel.dataAvail());
            parcel.setDataPosition(0); parcel.setDataSize(0);
            parcel.writeNoException(); parcel.writeInt(-99);
            parcel.setDataPosition(0);
            assertThrows(IllegalStateException.class, () -> CameraRuntimeFailure.readReply(parcel));
        } finally { parcel.recycle(); }
    }
}
