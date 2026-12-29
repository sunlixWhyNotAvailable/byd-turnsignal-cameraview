package com.byd.extend.sr;

import android.content.pm.PackageManager;
import android.os.Bundle;

/** Shared by the signed viewer and renderer. Surface lifecycle and frame data have separate messages. */
public final class SrWire {
    private SrWire() {}
    public static final String SR="com.byd.sr", APP="com.byd.extend", AUTH=SR+".extend.scene";
    public static final String TOKEN="com.byd.extend.distance.SR1";
    public static final int VERSION=2, ATTACH=1, FRAME=2, PARK=3, RELEASE=4, STATUS=5, PAINT=6, THEME=7;
    // Optional. Only send LOGGING to owners advertising LOG_MODE in open().
    public static final int LOGGING=8;
    public static final String LOG_MODE="srExtendedLogsV1";
    // Advertised in open(), opted into per ATTACH. STATUS reports the outgoing epoch.
    public static final String DETACH_ACK="srDetachAckV1";
    public static final int DETACHED=6;
    public static final int MAX_STROKE_DP=24;
    public static final String THEME_MODE="theme";
    public static final int WIDTH=1920, HEIGHT=1080;
    public static final int LOADING=1, READY=2, ERROR=3, RELOAD=4, HIDDEN=5;
    public static final int START_MS=30000, RESUME_MS=15000, STALL_MS=3000;
    // Optional ATTACH extension. A peer without the capability still exchanges a full frame.
    public static final String VIEWPORT = "srViewportV1";
    // Advertised by open(), requested only on light ATTACH. Absence keeps the legacy renderer.
    public static final String LIGHT_BACKGROUND = "srLightBackgroundV1";
    public static final String CONTOUR_DELTA = "srContourDeltaV1";
    public static final String SOURCE_CLAIM = "srSourceClaimV1";

    /** One ordered synchronous stream per ATTACH. Samples are immutable after submission. */
    public static final class Contour {
        public static final int FULL=0, SKIP=1, RENEW=2;
        private long epoch, revision, expiry;
        private int offset, stroke;
        private float[] samples;

        public void reset() { samples=null; revision=0; }
        public long revision() { return revision; }
        public int plan(long ticket, int off, int width, float[] data, long until, long now, boolean deltas) {
            if (epoch!=ticket || samples==null || offset!=off || stroke!=width ||
                    !java.util.Arrays.equals(samples,data)) return FULL;
            if (expiry==until || data.length==0) return SKIP;
            return deltas && now<expiry && now<until ? RENEW : FULL;
        }
        public void accepted(long ticket, long id, int off, int width, float[] data, long until) {
            epoch=ticket; revision=id; offset=off; stroke=width; samples=data; expiry=until;
        }
        public boolean canRenew(long ticket, long id, long now) {
            return samples!=null && samples.length!=0 && ticket==epoch && id>0 && id==revision && now<expiry;
        }
    }

    public static final class Viewport {
        public final int width, height, cropWidth, cropHeight, zoom, panX, panY;

        public Viewport(int width, int height, int cropWidth, int cropHeight, int zoom, int panX, int panY) {
            this.width = width;
            this.height = height;
            this.cropWidth = cropWidth;
            this.cropHeight = cropHeight;
            this.zoom = zoom;
            this.panX = panX;
            this.panY = panY;
            if (width <= 0 || height <= 0 || cropWidth < 1 || cropWidth > 100 ||
                    cropHeight < 1 || cropHeight > 100 || zoom < 20 || zoom > 200 ||
                    panX < -100 || panX > 100 || panY < -100 || panY > 100)
                throw new IllegalArgumentException("Invalid SR viewport " + this);
        }

        public void put(Bundle attach) {
            attach.putIntArray(VIEWPORT, new int[]{width, height, cropWidth, cropHeight, zoom, panX, panY});
        }

        public static Viewport read(Bundle attach) {
            if (!attach.containsKey(VIEWPORT)) return null;
            int[] a = attach.getIntArray(VIEWPORT);
            if (a == null || a.length != 7) throw new IllegalArgumentException("Malformed SR viewport");
            return new Viewport(a[0], a[1], a[2], a[3], a[4], a[5], a[6]);
        }

        // Original 16:9 clip coordinates -> visible window. Android Y increases downwards.
        public float scaleX() { return (float) zoom / cropWidth; }
        public float scaleY() { return (float) zoom / cropHeight; }
        public float shiftX() { return (float) panX / cropWidth; }
        public float shiftY() { return -(float) panY / cropHeight; }

        @Override public String toString() {
            return width + "x" + height + " crop=" + cropWidth + "x" + cropHeight +
                    "% zoom=" + zoom + "% pan=" + panX + "," + panY;
        }
    }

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
    public static Bundle lighting(long generation, String mode) {
        Bundle data=identify(generation);
        data.putString(THEME_MODE,mode);
        return data;
    }
    public static Bundle attachment(long generation, String mode, boolean light, boolean supportsLight) {
        Bundle data=lighting(generation,mode);
        if(light && supportsLight) data.putBoolean(LIGHT_BACKGROUND,true);
        return data;
    }
    public static void check(Bundle data) {
        if(data==null || data.getInt("protocol")!=VERSION || data.getLong("epoch")<=0)
            throw new IllegalArgumentException("Incompatible SR protocol or invalid owner generation");
    }
}
