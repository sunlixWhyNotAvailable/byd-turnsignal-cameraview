package com.byd.extend;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.view.Surface;
import java.util.Map;
import java.util.function.BiConsumer;
import static com.byd.extend.StockAvmPreview.*;

final class PiStockAvm {
    private final BiConsumer<String, String> stages;
    private Object api;
    private Surface input;
    private boolean displayRequested;

    PiStockAvm(BiConsumer<String, String> stages) { this.stages = stages; }

    Surface open(Context stock, Config config, Surface output, int view, boolean horizontal) throws Exception {
        int selected = nativeView(view, horizontal);
        ClassLoader loader = stock.getClassLoader();
        String operation = "resolve_resources";
        try {
            String suffix = (String) invokeStatic(loader, "com.byd.avc.util.PanoResourceController",
                    "getCarParamPath", new Class<?>[]{Context.class}, stock);
            if (!config.carType.matches("[A-Za-z0-9_-]+") || suffix == null
                    || !(suffix.isEmpty() || suffix.matches("/[A-Za-z0-9_-]+")))
                throw new IllegalArgumentException("invalid PI resource path " + config.carType + suffix);
            String res = resolutionDirectory(resolution(config.panoramaState, config.panoHeight));
            long generation = stock.getPackageManager().getPackageInfo("com.byd.avc", 0).lastUpdateTime;
            String cache = "/data/local/tmp/bydextend_avm/pi/" + generation + "/" + config.carType
                    + suffix + "/" + res;
            String assets = "resource_pi/" + config.carType;
            boolean threeD = (Boolean) invokeStatic(loader, "com.byd.avc.util.devicestates.CarStatus",
                    "is3DMode", new Class<?>[]{Context.class}, stock);
            copyAssetDirectory(loader, stock, assets + "/CarModel" + suffix, cache + "/model");
            copyAssetDirectory(loader, stock, assets + "/" + res, cache + "/parameters");
            copyAssetDirectory(loader, stock, threeD ? "pano_3d_resources/" + config.carType : "pano_resources",
                    cache + "/panorama");
            stages.accept("pi_resources_ready", "model=" + config.carType + ";resolution=" + res
                    + ";calibration=" + (config.intrinsic != null));
            operation = "camera_configuration";
            String setting = "com.byd.avc.util.devicestates.CarSetting";
            boolean board = (Boolean) invokeStatic(loader, "com.byd.avc.util.devicestates.CarStatus", "isBootBoard7325L");
            String supplier = (String) invokeStatic(loader, setting, "getCameraSupplier");
            Map<?, ?> suppliers = (Map<?, ?>) getStaticField(loader,
                    "com.byd.avc.autostudy.utils.CameraAutoStudyMap", "FUNCTION_DOMAIN_CONTROLLER_SUPPLIER_MAP");
            boolean domain = board || supplier != null && !supplier.isEmpty() && suppliers.containsValue(supplier);
            int cameraType = (Integer) invokeStatic(loader, setting, "getPanoCameraType");
            invokeStatic(loader, "com.byd.avc.util.CarBodyColorController", "getCarBodyColor");
            String color = (String) invokeStatic(loader, "com.byd.avc.util.CarBodyColorController", "getCurrentColor");
            operation = "initialize";
            api = Class.forName("com.pi.vehiclepano.PanoAPI", true, loader).getConstructor().newInstance();
            Class<?>[] fourStrings = {String.class, String.class, String.class, String.class};
            invoke(api, "setCameraIndex", fourStrings, "rear", "left", domain ? "right" : "front", domain ? "front" : "right");
            if (supplier != null && !supplier.isEmpty()) {
                int platform = supplier.equals(suppliers.get(12)) ? 0
                        : supplier.equals(suppliers.get(8)) || supplier.equals(suppliers.get(14)) ? 2 : -1;
                invoke(api, "setPlatformConfig", new Class<?>[]{int.class}, platform);
            }
            Enum<?> ui = (Enum<?>) invokeStatic(loader, "com.byd.avc.util.devicestates.DevControler", "getUiType");
            if ("UI_TYPE_5X".equals(ui.name())) invoke(api, "setLayoutVerison", new Class<?>[]{String.class}, "5.x");
            invoke(api, "initialize", new Class<?>[]{String.class, int.class, int.class, String.class, Context.class},
                    cache + "/model", config.panoWidth, config.panoHeight, cache + "/parameters", stock);
            invoke(api, "setCameraType", new Class<?>[]{int.class, int.class}, cameraType, 0);
            invoke(api, "setAutomaticCalibrationStr", new Class<?>[]{String.class}, config.intrinsic);
            invoke(api, "setCarResources", fourStrings, config.carType, config.subCarType, color, cache + "/panorama");
            operation = "init_display";
            displayRequested = true;
            if (!Boolean.TRUE.equals(invoke(api, "initDisplay", new Class<?>[]{Context.class, Surface.class}, null, output)))
                throw new IllegalStateException("PI initDisplay returned false");
            operation = "set_viewpoint";
            invoke(api, "setViewpoint", new Class<?>[]{int.class}, selected);
            operation = "get_input_texture";
            long deadline = SystemClock.elapsedRealtime() + 500;
            SurfaceTexture texture;
            while ((texture = (SurfaceTexture) invoke(api, "getCameraSurfaceTexture", new Class<?>[0])) == null) {
                if (SystemClock.elapsedRealtime() >= deadline) throw new IllegalStateException("PI input texture unavailable after 500 ms");
                SystemClock.sleep(20);
            }
            input = new Surface(texture);
            if (!input.isValid()) throw new IllegalStateException("invalid PI input Surface");
            stages.accept("pi_input_ready", "viewpoint=" + selected + ";size=" + config.panoWidth + "x" + config.panoHeight);
            return input;
        } catch (Exception | LinkageError failure) {
            throw new IllegalStateException("PI operation=" + operation + ";uid=" + android.os.Process.myUid(), failure);
        }
    }

    void setViewpoint(int view, boolean horizontal) throws Exception {
        invoke(api, "setViewpoint", new Class<?>[]{int.class}, nativeView(view, horizontal));
    }

    static int nativeView(int view, boolean horizontal) {
        int position;
        switch (layoutName(view)) {
            case "VIEW_2D_FRONT": position = 0; break;
            case "VIEW_2D_REAR": position = 1; break;
            case "VIEW_2D_FRONT_WHEELS": position = 4; break;
            case "VIEW_2D_REAR_WHEELS": position = 5; break;
            case "VIEW_2D_FRONT_FULL": position = 6; break;
            case "VIEW_2D_REAR_FULL": position = 7; break;
            case "VIEW_3D_FRONT": position = 16; break;
            case "VIEW_3D_REAR": position = 17; break;
            case "VIEW_3D_LEFT_FRONT": position = 18; break;
            case "VIEW_3D_RIGHT_FRONT": position = 19; break;
            case "VIEW_3D_LEFT_REAR": position = 20; break;
            case "VIEW_3D_RIGHT_REAR": position = 21; break;
            case "VIEW_3D_TOP": position = 22; break;
            default: throw new UnsupportedOperationException("unsupported PI viewpoint " + layoutName(view));
        }
        return horizontal ? position : 4864 + position;
    }

    void close() throws Exception {
        if (api == null) return;
        Exception failure = null;
        try { if (displayRequested) invoke(api, "freeDisplay", new Class<?>[0]); }
        catch (Exception error) { failure = error; }
        try { invoke(api, "terminate", new Class<?>[0]); }
        catch (Exception error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        if (input != null) input.release();
        if (failure != null) throw failure;
    }
}
