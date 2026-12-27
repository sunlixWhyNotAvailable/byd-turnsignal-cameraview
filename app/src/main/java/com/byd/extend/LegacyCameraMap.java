package com.byd.extend;

import android.os.Bundle;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only OEM metadata copied from the app into the installed legacy API's local cache. */
final class LegacyCameraMap {
    private static final String[] TAGS = {"rear", "front", "dms", "face", "rf", "rvs",
            "pano_h", "pano_l", "apa", "byd_apa", "d954_h_m", "d954_h_s", "d954_l_m", "d954_l_s", "cargo"};
    private static final String[] FIELDS = {"mRearCameraId", "mFrontCameraId", "mDmsCameraId",
            "mFaceCameraId", "mRFCameraId", "mRVSCameraId", "mPanoCameraHId", "mPanoCameraLId",
            "mPanoCameraAPAId", "mBYDAPACameraId", "mD954HMainCameraId", "mD954HSubCameraId",
            "mD954LMainCameraId", "mD954LSubCameraId", "mCargoCameraId"};

    static Bundle read(Class<?> info) throws Exception {
        int count = (Integer) MotionMediaProvider.invoke(info.getMethod("getCameraNumbers"), null);
        Bundle ids = new Bundle();
        for (String tag : TAGS) {
            int id = (Integer) MotionMediaProvider.invoke(info.getMethod("getCameraId", String.class), null, tag);
            if (id >= 0) ids.putInt(tag, id);
        }
        validate(ids);
        if (count <= 0 || ids.isEmpty()) throw new IllegalStateException("App-owned OEM camera map is empty; count=" + count);
        return ids;
    }

    static Map<String, Integer> validate(Bundle ids) {
        if (ids == null || ids.size() > TAGS.length) throw new IllegalArgumentException("invalid camera map size");
        Map<String, Integer> result = new LinkedHashMap<>();
        for (String tag : ids.keySet()) {
            if (!java.util.Arrays.asList(TAGS).contains(tag) || !(ids.get(tag) instanceof Integer))
                throw new IllegalArgumentException("invalid camera map entry: " + tag);
            int id = ids.getInt(tag);
            if (id < 0 || id > 10000) throw new IllegalArgumentException("invalid camera ID: " + id);
            result.put(tag, id); // Unsafe native IDs remain visible and are rejected by the existing open guard.
        }
        return result;
    }

    static final class UnsupportedLayout extends IllegalStateException {
        UnsupportedLayout(String message) { super(message); }
    }

    static void install(Class<?> info, Bundle ids) throws Exception {
        Map<String, Integer> values = validate(ids);
        if (values.isEmpty()) throw new IllegalArgumentException("empty camera map");
        Field[] fields = new Field[FIELDS.length];
        for (int i = 0; i < fields.length; i++) {
            try {
                fields[i] = info.getDeclaredField(FIELDS[i]);
            } catch (NoSuchFieldException missing) {
                // Dolphin AutoVideo has no cargo slot. Never drop an advertised camera.
                if ("cargo".equals(TAGS[i]) && !values.containsKey("cargo")) continue;
                throw missing;
            }
            if (fields[i].getType() != int.class || !java.lang.reflect.Modifier.isStatic(fields[i].getModifiers()))
                throw new UnsupportedLayout("unsupported OEM camera cache field: " + FIELDS[i]);
            fields[i].setAccessible(true);
        }
        Field valid = info.getDeclaredField("mValidCamera");
        valid.setAccessible(true);
        if (valid.getType() != ArrayList.class || !java.lang.reflect.Modifier.isStatic(valid.getModifiers()))
            throw new UnsupportedLayout("unsupported OEM camera tag cache");
        for (int i = 0; i < fields.length; i++) {
            if (fields[i] != null) fields[i].setInt(null, values.getOrDefault(TAGS[i], -1));
        }
        ArrayList<String> tags = new ArrayList<>();
        for (String tag : TAGS) if (values.containsKey(tag)) tags.add(tag);
        valid.set(null, tags);
        for (String tag : tags) {
            int actual = (Integer) MotionMediaProvider.invoke(info.getMethod("getCameraId", String.class), null, tag);
            if (actual != values.get(tag) || !Boolean.TRUE.equals(MotionMediaProvider.invoke(
                    info.getMethod("isValidCamera", int.class), null, actual)))
                throw new IllegalStateException("OEM camera cache readback failed: " + tag);
        }
    }
}
