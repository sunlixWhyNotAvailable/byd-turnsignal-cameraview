package com.byd.extend;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.SystemClock;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import static com.byd.extend.StockAvmPreview.*;

final class PiStockAvm {
    private static final String[] PARAMETER_FILES = {"param.txt", "enparam.txt"};
    private static final int MAX_PARAMETER_BYTES = 1024 * 1024;
    private final BiConsumer<String, String> stages;
    private Object api;
    private Surface input;
    private boolean displayRequested;
    private Path activeParameters;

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
            boolean useActiveCalibration = songPlusLowSource(loader, config);
            boolean threeD = (Boolean) invokeStatic(loader, "com.byd.avc.util.devicestates.CarStatus",
                    "is3DMode", new Class<?>[]{Context.class}, stock);
            copyAssetDirectory(loader, stock, assets + "/CarModel" + suffix, cache + "/model");
            String parameters = cache + "/parameters";
            if (!useActiveCalibration) copyAssetDirectory(loader, stock, assets + "/" + res, parameters);
            copyAssetDirectory(loader, stock, threeD ? "pano_3d_resources/" + config.carType : "pano_resources",
                    cache + "/panorama");
            if (useActiveCalibration) {
                operation = "prepare_song_plus_calibration";
                parameters = prepareSongPlusCalibration(Paths.get(cache));
            }
            stages.accept("pi_resources_ready", "model=" + config.carType + ";resolution=" + res
                    + (useActiveCalibration ? ";parameter_source=oem_active;intrinsic_json=" : ";calibration=")
                    + (config.intrinsic != null));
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
            if (useActiveCalibration) {
                operation = "verify_song_plus_serial_access";
                verifySongPlusSerialAccess();
            }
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
                    cache + "/model", config.panoWidth, config.panoHeight, parameters, stock);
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

    static boolean isSongPlus960p(Config config) {
        return config.modelValue == 243 && "ocean".equals(config.carSeries)
                && "sa3ev".equals(config.carType) && "sa3ev".equals(config.subCarType)
                && config.panoramaState == 4 && config.panoWidth == 1280 && config.panoHeight == 960;
    }

    private static boolean songPlusLowSource(ClassLoader loader, Config config) throws ConfigurationException {
        if (!isSongPlus960p(config)) return false;
        try {
            Class<?>[] tagType = {String.class};
            String lookupClass = "android.hardware.BmmCameraInfo";
            // Match the camera owner's priority without opening a second producer.
            int high = (Integer) invokeStatic(loader, lookupClass, "getCameraId", tagType, PanoramaSource.HIGH);
            if (high >= 0) return false;
            int low = (Integer) invokeStatic(loader, lookupClass, "getCameraId", tagType, PanoramaSource.LOW);
            return low >= 0;
        } catch (Exception | LinkageError failure) {
            throw new ConfigurationException("Song Plus PI panorama tag lookup failed", failure);
        }
    }

    // This runs as the verified shell package; the app manifest does not describe its grants.
    @SuppressLint("MissingPermission")
    private void verifySongPlusSerialAccess() throws ConfigurationException {
        Context shell;
        try {
            shell = ShellCameraAttribution.initialize(StockAvmShellProtocol.PROCESS_NAME);
            String serial = Build.getSerial();
            if (serial == null || serial.isEmpty() || Build.UNKNOWN.equals(serial))
                throw new IllegalStateException("Build.getSerial returned no usable value");
        } catch (Exception | LinkageError failure) {
            throw new ConfigurationException("Song Plus PI serial access failed", failure);
        }
        stages.accept("pi_serial_ready", "uid=" + android.os.Process.myUid() + ";package=" + shell.getPackageName());
    }

    private String prepareSongPlusCalibration(Path cache) throws ConfigurationException {
        String detail;
        try {
            activeParameters = Files.createTempDirectory(cache, "active-calibration-");
            detail = copyActiveParameters(Paths.get("/collect2/autovideo/resource_pi/sa3ev/960P"), activeParameters);
        } catch (Exception failure) {
            throw new ConfigurationException("Song Plus PI active calibration snapshot failed", failure);
        }
        stages.accept("pi_active_calibration_ready", detail);
        return activeParameters.toString();
    }

    static String copyActiveParameters(Path source, Path destination) throws Exception {
        byte[][] parameters = new byte[PARAMETER_FILES.length][];
        for (int i = 0; i < parameters.length; i++) {
            parameters[i] = readParameter(source.resolve(PARAMETER_FILES[i]));
        }
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        StringBuilder detail = new StringBuilder("source=").append(source);
        for (int i = 0; i < parameters.length; i++) {
            String name = PARAMETER_FILES[i];
            byte[] bytes = parameters[i];
            Files.write(destination.resolve(name), bytes, StandardOpenOption.CREATE_NEW);
            detail.append(';').append(name).append("_bytes=").append(bytes.length)
                    .append(';').append(name).append("_sha256=");
            for (byte b : sha256.digest(bytes)) detail.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        return detail.toString();
    }

    private static byte[] readParameter(Path file) throws IOException {
        BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() < 1 || before.size() > MAX_PARAMETER_BYTES)
            throw new IOException("invalid PI parameter file: " + file + ";bytes=" + before.size());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) before.size());
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[4096];
            for (int count; (count = in.read(buffer)) != -1; ) {
                if (bytes.size() + count > before.size())
                    throw new IOException("PI parameter grew during read: " + file);
                bytes.write(buffer, 0, count);
            }
        }
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (bytes.size() != before.size() || after.size() != before.size()
                || !after.lastModifiedTime().equals(before.lastModifiedTime())
                || !Objects.equals(after.fileKey(), before.fileKey()))
            throw new IOException("PI parameter changed during read: " + file);
        return bytes.toByteArray();
    }

    static final class ConfigurationException extends Exception {
        ConfigurationException(String operation, Throwable cause) { super(operation, cause); }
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
        Exception failure = null;
        try {
            if (api != null) {
                try { if (displayRequested) invoke(api, "freeDisplay", new Class<?>[0]); }
                catch (Exception error) { failure = error; }
                try { invoke(api, "terminate", new Class<?>[0]); }
                catch (Exception error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
                if (input != null) input.release();
            }
        } finally {
            if (activeParameters != null) {
                try {
                    for (String name : PARAMETER_FILES) Files.deleteIfExists(activeParameters.resolve(name));
                    Files.deleteIfExists(activeParameters);
                } catch (IOException | SecurityException cleanup) {
                    stages.accept("pi_calibration_cleanup_failed", StockAvmShellProtocol.diagnostic(cleanup));
                }
            }
        }
        if (failure != null) throw failure;
    }
}
