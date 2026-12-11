package com.byd.extend;

import android.os.Parcel;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public class AvasRecoveryControlParcelTest {
    @Test public void optionalControlMetadataRoundTripsAndAbsentTailRemainsUnknown() {
        Parcel data = Parcel.obtain();
        try {
            data.writeInt(1);
            data.writeInt(0);
            data.writeInt(1);
            new AvasRecoveryDaemonProtocol.Control("operation-7", "user_logcat_toggle", 7L).writeTo(data);
            data.setDataPosition(0);
            assertEquals(1, data.readInt());
            assertEquals(0, data.readInt());
            assertEquals(1, data.readInt());
            AvasRecoveryDaemonProtocol.Control decoded = AvasRecoveryDaemonProtocol.Control.readFrom(data);
            assertEquals("operation-7", decoded.id);
            assertEquals("user_logcat_toggle", decoded.reason);
            assertEquals(7L, decoded.generation);
            assertEquals(0, data.dataAvail());
            AvasRecoveryDaemonProtocol.Control legacy = AvasRecoveryDaemonProtocol.Control.readFrom(data);
            assertEquals("unknown", legacy.id);
            assertEquals("legacy_unknown", legacy.reason);
            assertEquals(-1L, legacy.generation);
        } finally { data.recycle(); }
    }
}
