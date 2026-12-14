package android.hardware.bydauto.mqtt;

import android.hardware.bydauto.BYDAutoEventValue;

// Compile-only signature. Excluded from the device payload.
public abstract class AbsBYDAutoMqttListener {
    public abstract void onDataEventChanged(int type, BYDAutoEventValue value);
    public void onError(int code, String message) { }
}
