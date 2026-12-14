package com.byd.extend.sr;

import android.content.pm.PackageManager;
import android.os.Bundle;

/** Shared by the signed viewer and renderer. Surface lifecycle and frame data have separate messages. */
public final class SrWire {
    private SrWire() {}
    public static final String SR="com.byd.sr", APP="com.byd.extend", AUTH=SR+".extend.scene";
    public static final String TOKEN="com.byd.extend.distance.SR1";
    public static final int VERSION=1, ATTACH=1, FRAME=2, PARK=3, RELEASE=4, STATUS=5, PAINT=6;
    public static final int WIDTH=1920, HEIGHT=1080;
    public static final int LOADING=1, READY=2, ERROR=3, RELOAD=4, HIDDEN=5;
    public static final int START_MS=30000, RESUME_MS=15000, STALL_MS=3000;
    public static int requirePair(PackageManager pm) throws PackageManager.NameNotFoundException {
        int app=pm.getApplicationInfo(APP,0).uid, sr=pm.getApplicationInfo(SR,0).uid;
        if(app==sr || sr/100000!=app/100000 || pm.checkSignatures(APP,SR)!=PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("Extend/SR user or certificate mismatch uid="+app+"/"+sr);
        return sr;
    }
    public static Bundle identify(long generation) {
        Bundle data=new Bundle();
        data.putInt("protocol",VERSION);
        data.putLong("epoch",generation);
        return data;
    }
    public static void check(Bundle data) {
        if(data==null || data.getInt("protocol")!=VERSION || data.getLong("epoch")<=0)
            throw new IllegalArgumentException("Incompatible SR protocol or invalid owner generation");
    }
}
