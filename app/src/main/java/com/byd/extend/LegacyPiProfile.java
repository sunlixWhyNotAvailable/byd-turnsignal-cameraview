package com.byd.extend;

import java.util.Map;

/** Dolphin AutoVideo CarSetting, without the side effects of initPanoramaState. */
final class LegacyPiProfile {
    final int height, cameraType, parameterType;

    LegacyPiProfile(int height, int cameraType, int parameterType) {
        boolean validType = height == 720 ? cameraType == 1 || cameraType == 2
                : height == 960 && cameraType >= 2 && cameraType <= 8;
        if (!validType || (parameterType != 0 && parameterType != 1))
            throw new IllegalArgumentException("invalid PI profile height=" + height
                    + " type=" + cameraType + " parameter=" + parameterType);
        this.height = height;
        this.cameraType = cameraType;
        this.parameterType = parameterType;
    }

    static boolean target(int state, String car, String sub) {
        return state == 1 && "stf".equals(car) && "stfb".equals(sub);
    }

    static boolean supported(ClassLoader loader) {
        try {
            Class<?> setting = Class.forName("com.byd.avc.util.DeviceStates$CarSetting", false, loader);
            return setting.getMethod("isAHDBoard").getReturnType() == boolean.class
                    && setting.getMethod("isCameraPreviewSize960").getReturnType() == boolean.class
                    && setting.getField("CAMERA_TYPE_SONY19_960").getType() == int.class
                    && setting.getField("CAMERA_TYPE_OV0x1F_960").getType() == int.class;
        } catch (ClassNotFoundException | NoSuchMethodException | NoSuchFieldException olderAutoVideo) {
            return false;
        }
    }

    static LegacyPiProfile read(Map<String, String> evidence) throws Exception {
        String sort = readProperty("vehicle.config.cam_sort", evidence);
        String camera = readProperty("vehicle.config.pano_cam", evidence);
        String low = readProperty("vehicle.config.pano_l_cam", evidence);
        LegacyPiProfile profile = resolve(sort, camera, low);
        if (evidence != null) {
            evidence.put("resolution", "1280x" + profile.height);
            evidence.put("camera_type", Integer.toString(profile.cameraType));
            evidence.put("parameter_type", Integer.toString(profile.parameterType));
            evidence.put("resource", "resource_pi/stf/" + profile.height + "P");
        }
        return profile;
    }

    private static String readProperty(String key, Map<String, String> evidence) throws Exception {
        try {
            String value = LegacyStockAvm.property(key, "");
            if (evidence != null) evidence.put(key, value);
            return value;
        } catch (Exception failure) {
            throw new IllegalStateException("PI property read failed: " + key, failure);
        }
    }

    static LegacyPiProfile resolve(String sort, String camera, String low) {
        if (sort == null || sort.trim().isEmpty())
            throw new IllegalArgumentException("PI vehicle.config.cam_sort empty, AHD board unknown");
        boolean ahd = sort.contains("vc0");
        int type;
        // OEM checks OV 720 before the board type. AHD still requires a 960-line input.
        if ("OV_0X1F_720".equals(camera)) type = 2;
        else if (ahd) {
            if ("TVI".equals(camera)) type = 3;
            else if ("AHD_0X1F_GD_L1".equals(camera)) type = 4;
            else if ("AHD_120AT_HK_L1".equals(camera)) type = 6;
            else type = 5; // AutoVideo defaults to AHD_120AT_BYD_L1.
        } else if ("SONY_19_960".equals(camera)) type = 7;
        else if ("OV_0X1F_960".equals(camera)) type = 8;
        else type = 1; // AutoVideo defaults to SONY_19_720.
        return new LegacyPiProfile(ahd || type >= 7 ? 960 : 720, type,
                LegacyStockAvm.cameraParameterType(low));
    }
}
