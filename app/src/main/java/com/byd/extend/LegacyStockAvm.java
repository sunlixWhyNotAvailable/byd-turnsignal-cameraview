package com.byd.extend;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Map;

/** Installed PI software renderer. APA hardware panorama control is deliberately not invoked. */
public final class LegacyStockAvm {
    private static final String STATES = "com.byd.avc.util.DeviceStates";
    private static final String STATUS = STATES + "$CarStatus";
    private Object api;
    private Surface input;

    static Context context(Context stock, Context caller) {
        // Code/assets are OEM-owned; resolver attribution and services keep the executing identity.
        Context app = caller.getApplicationContext();
        return new android.content.ContextWrapper(app == null ? caller : app) {
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return stock.getClassLoader(); }
            @Override public android.content.res.Resources getResources() { return stock.getResources(); }
            @Override public android.content.res.AssetManager getAssets() { return stock.getAssets(); }
        };
    }

    static boolean available(ClassLoader loader) throws Exception {
        try { Class.forName("com.byd.avc.util.devicestates.DeviceStates", false, loader); return false; }
        catch (ClassNotFoundException absent) {
            Class.forName(STATES, false, loader);
            return true;
        }
    }

    static StockAvmPreview.Config readConfig(Context stock) throws Exception {
        ClassLoader loader = stock.getClassLoader();
        call(loader, STATES, "setAVCContext", new Class<?>[]{Context.class}, stock);
        int model = (Integer) call(loader, STATUS, "getCarBodyTypeValue", new Class<?>[]{Context.class}, stock);
        // initPanoramaState also reads privileged radar audio and initializes APA hardware.
        int state = (Integer) call(loader, "android.provider.CarSettings$UserTableData", "getSystemInt",
                new Class<?>[]{android.content.ContentResolver.class, String.class},
                stock.getContentResolver(), "panorama_online");
        String car = (String) call(loader, STATUS, "getCarBodyType", new Class<?>[]{Context.class}, stock);
        String sub = (String) call(loader, STATUS, "getSubCarType", new Class<?>[]{Context.class}, stock);
        requirePath(car); requirePath(sub);
        return new StockAvmPreview.Config(state, model, state == 1 ? 1280 : 640,
                state == 1 ? 960 : 480, state == 5 ? "legacy_apa" : "legacy_pi", car, sub);
    }

    static String resourceSuffix(Context stock) throws Exception {
        String suffix = (String) call(stock.getClassLoader(), "com.byd.avc.util.PanoResourceController",
                "getCarParamPath", new Class<?>[]{Context.class}, stock);
        if (suffix == null || (!suffix.isEmpty() && !suffix.matches("/[A-Za-z0-9_-]+")))
            throw new IllegalArgumentException("invalid PI model resource suffix: " + suffix);
        return suffix;
    }

    static StockAvmPreview.Config readPreviewConfig(Context stock) throws Exception {
        String identity = oemIdentity(stock);
        StockAvmPreview.Config config = readConfig(stock);
        LegacyPiProfile profile = LegacyPiProfile.target(config.panoramaState, config.carType, config.subCarType)
                && LegacyPiProfile.supported(stock.getClassLoader()) ? LegacyPiProfile.read(null) : null;
        String suffix = resourceSuffix(stock);
        boolean threeD = (Boolean) call(stock.getClassLoader(), STATUS, "is3DMode",
                new Class<?>[]{Context.class}, stock);
        String[] colors = readColors(stock);
        if (!config.detail().equals(readConfig(stock).detail()) || !identity.equals(oemIdentity(stock)))
            throw new IllegalStateException("PI configuration changed while reading snapshot");
        if (profile != null) config = new StockAvmPreview.Config(config.panoramaState, config.modelValue,
                1280, profile.height, config.carSeries, config.carType, config.subCarType);
        config.legacyPi = new Snapshot(identity, suffix, threeD, colors, profile);
        config.validate();
        return config;
    }

    private static String oemIdentity(Context context) throws Exception {
        android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo("com.byd.avc", 0);
        long version = android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        return info.applicationInfo.sourceDir + ":" + info.lastUpdateTime + ":" + version;
    }

    void open(Context stock, StockAvmPreview.Config config, Surface output, int view, boolean horizontal) throws Exception {
        final int selected;
        final String resources, parameters, panorama, color, optics;
        try {
            if (config.panoramaState == 5) throw new UnsupportedOperationException("APA hardware panorama control is deferred");
            Snapshot snapshot = config.legacyPi;
            if (snapshot == null) throw new IllegalStateException("app-owned PI snapshot missing");
            snapshot.validate();
            requirePath(config.carType); requirePath(config.subCarType);
            if (!snapshot.oemIdentity.equals(oemIdentity(stock)))
                throw new IllegalStateException("PI OEM package changed since app configuration read");
            selected = viewpoint(view, horizontal);
            String model = "resource_pi/" + config.carType;
            String carModel = model + "/CarModel" + snapshot.resourceSuffix;
            int height = snapshot.profile == null ? (config.panoramaState == 1 ? 960 : 480) : snapshot.profile.height;
            String resolution = model + "/" + height + "P";
            Path cache = resourceCache(snapshot.oemIdentity + "|" + carModel + "|" + resolution);
            String graphics = snapshot.threeD
                    ? "pano_3d_resources/" + config.carType : "pano_resources";
            String graphicsTarget = snapshot.threeD
                    ? "pano_3d_resources/resources/" + config.carType : "pano_resources/resources";
            resources = prepareAssets(stock, cache, carModel, carModel + "/resource").toString();
            panorama = prepareAssets(stock, cache, graphics, graphicsTarget).toString();
            parameters = prepareParameters(stock, cache, resolution, snapshot.profile != null);
            optics = loggingOnlyOptics(stock, config) ? null : prepareOptics(cache);
            if (snapshot.profile != null) {
                com.byd.extend.remote.CameraViewingDiagnostics.detail("legacy_pi_profile", "shared",
                        config.detail() + ";parameters=" + parameters + ";optics="
                                + (optics == null ? "logging_only" : optics.startsWith("/collect2/")
                                        ? optics : "/proc/camera_vehicle/optics"));
            }
            color = readColor(new File("/collect2/autovideo/carbody_color_record.json"),
                    config.modelValue, snapshot.colors);
        } catch (Exception failure) {
            throw new ConfigurationException("PI configuration preflight failed", failure);
        }
        ClassLoader loader = stock.getClassLoader();
        api = Class.forName("com.pi.vehiclepano.PanoAPI", true, loader).getConstructor().newInstance();
        invoke("initialize", new Class<?>[]{String.class, int.class, int.class, String.class, Context.class},
                resources, config.panoWidth, config.panoHeight, parameters, stock);
        LegacyPiProfile profile = config.legacyPi.profile;
        invoke("setCameraType", new Class<?>[]{int.class, int.class},
                profile != null ? profile.cameraType : cameraType(property("vehicle.config.pano_cam", "SONY_19")),
                profile != null ? profile.parameterType : cameraParameterType(property("vehicle.config.pano_l_cam", "OV_480P_01")));
        applyCountryCode(Class.forName(STATUS, true, loader), api);
        if (optics != null) invoke("setAutomaticCalibrationStr", new Class<?>[]{String.class}, optics);
        invoke("setCarResources", new Class<?>[]{String.class, String.class, String.class, String.class},
                config.carType, config.subCarType, color, panorama);
        if (!Boolean.TRUE.equals(invoke("initDisplay", new Class<?>[]{Context.class, Surface.class}, null, output)))
            throw new IllegalStateException("PI initDisplay rejected output");
        SurfaceTexture texture = (SurfaceTexture) invoke("getCameraSurfaceTexture", new Class<?>[0]);
        if (texture == null) throw new IllegalStateException("PI input SurfaceTexture missing");
        input = new Surface(texture);
        if (!input.isValid()) throw new IllegalStateException("PI input Surface invalid");
        invoke("setViewpoint", new Class<?>[]{int.class}, selected);
        com.byd.extend.remote.CameraViewingDiagnostics.detail("stock_pi_initialized", "shared",
                config.detail() + ";resource=" + resources + ";parameter=" + parameters + ";optics=" + optics
                        + ";uid=" + android.os.Process.myUid() + ";pid=" + android.os.Process.myPid());
    }

    static void applyCountryCode(Class<?> status, Object pano) throws Exception {
        Method init = null, get = null, set = null;
        NoSuchMethodException missing = null;
        try { init = status.getMethod("initCountryCode"); }
        catch (NoSuchMethodException absent) { missing = absent; }
        try { get = status.getMethod("getCountryCode"); }
        catch (NoSuchMethodException absent) {
            if (missing == null) missing = absent;
            else missing.addSuppressed(absent);
        }
        try { set = pano.getClass().getMethod("setCountryCode", String.class); }
        catch (NoSuchMethodException absent) {
            if (missing == null) missing = absent;
            else missing.addSuppressed(absent);
        }
        // Older PI builds omit this entire step. A partial API is still an error.
        if (init == null && get == null && set == null) return;
        if (missing != null) throw missing;
        MotionMediaProvider.invoke(init, null);
        MotionMediaProvider.invoke(set, pano, MotionMediaProvider.invoke(get, null));
    }

    private static String hex(byte[] digest) {
        StringBuilder key = new StringBuilder();
        for (byte value : digest) key.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return key.toString();
    }

    private static Path resourceCache(String identity) throws Exception {
        String key = hex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
        Path directory = new File("/data/local/tmp/bydextend_avm/legacy-pi-" + key).toPath();
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || android.system.Os.stat(directory.toString()).st_uid != android.os.Process.myUid())
            throw new SecurityException("unexpected PI cache owner: " + directory);
        android.system.Os.chmod(directory.toString(), 0700);
        return directory;
    }

    private static Path prepareAssets(Context stock, Path cache, String assets, String relative) throws Exception {
        Path destination = cache.resolve(relative);
        Path ready = destination.resolveSibling(destination.getFileName() + ".extend-assets-ready");
        if (Files.isRegularFile(ready) && Files.isDirectory(destination)) return destination;
        StockAvmPreview.copyAssetDirectory(stock.getClassLoader(), stock, assets, destination.toString());
        Files.write(ready, new byte[0]);
        return destination;
    }

    static boolean usePackagedParameters(IOException failure, boolean directory, boolean dolphin) {
        if (!(failure.getCause() instanceof android.system.ErrnoException)) return false;
        int errno = ((android.system.ErrnoException) failure.getCause()).errno;
        return (directory && errno == android.system.OsConstants.ENOENT)
                || (dolphin && errno == android.system.OsConstants.EACCES);
    }

    private static String prepareParameters(Context stock, Path cache, String resolution, boolean dolphin)
            throws Exception {
        String path = "/collect2/autovideo/" + resolution;
        boolean directory = true;
        try {
            requireResourceDirectory(path);
            directory = false;
            checkParameterPair(path);
            return path;
        } catch (IOException failure) {
            if (!usePackagedParameters(failure, directory, dolphin)) throw failure;
            try {
                String packaged = prepareAssets(stock, cache, resolution, resolution).toString();
                if (dolphin) {
                    checkParameterPair(packaged);
                    com.byd.extend.remote.CameraViewingDiagnostics.failure(
                            "legacy_pi_parameters_from_apk", "shared", failure);
                }
                return packaged;
            } catch (Exception secondary) {
                failure.addSuppressed(secondary);
                throw failure;
            }
        }
    }

    private static void checkParameterPair(String path) throws IOException {
        for (String name : new String[]{"param.txt", "enparam.txt"}) {
            try (InputStream in = openCalibration(path + "/" + name)) {
                if (in.read() == -1) throw new IOException("empty PI parameter: " + path + "/" + name);
            }
        }
    }

    // This particular VehiclePano setter only prints the supplied path. Other PI versions
    // may consume real calibration data, so a model or firmware name alone is insufficient.
    private static boolean loggingOnlyOptics(Context stock, StockAvmPreview.Config config) {
        LegacyPiProfile profile = config.legacyPi.profile;
        if (profile == null || !LegacyPiProfile.target(config.panoramaState, config.carType, config.subCarType)
                || config.panoWidth != 1280 || config.panoHeight != 960 || profile.height != 960
                || profile.cameraType != 4 || profile.parameterType != 0) return false;
        try {
            ClassLoader owner = Class.forName("com.pi.vehiclepano.PanoAPI", false,
                    stock.getClassLoader()).getClassLoader();
            if (!(owner instanceof dalvik.system.BaseDexClassLoader))
                throw new IllegalStateException("PI class loader does not expose library resolution: " + owner);
            String path = ((dalvik.system.BaseDexClassLoader) owner).findLibrary("VehiclePano");
            if (path == null) throw new IOException("VehiclePano library not resolved");
            return loggingOnlyLibrary(new File(path).toPath());
        } catch (Exception | LinkageError failure) {
            com.byd.extend.remote.CameraViewingDiagnostics.failure(
                    "legacy_pi_library_identity", "shared", failure);
            return false;
        }
    }

    static boolean loggingOnlyLibrary(Path library) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(library)) {
            byte[] buffer = new byte[32 * 1024];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        return "8c1d275c98df9af72922c12fac3ba58b1609a6198d2b261e0906fddce5ecda72"
                .equals(hex(digest.digest()));
    }

    private static String prepareOptics(Path cache) throws Exception {
        String current = "/collect2/autovideo/InternalParameters.txt";
        try (InputStream in = openCalibration(current)) {
            readOptics(in, current);
            return current;
        } catch (IOException primary) {
            String device = "/proc/camera_vehicle/optics";
            try (InputStream in = openCalibration(device)) {
                byte[] optics = readOptics(in, device);
                Path temp = Files.createTempFile(cache, "optics-", ".tmp");
                try {
                    Files.write(temp, optics);
                    Path destination = Files.move(temp, cache.resolve("InternalParameters.txt"),
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    com.byd.extend.remote.CameraViewingDiagnostics.failure(
                            "legacy_pi_optics_oem_file_unavailable", "shared", primary);
                    return destination.toString();
                } catch (IOException failure) {
                    try { Files.deleteIfExists(temp); }
                    catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                    throw failure;
                }
            } catch (IOException secondary) {
                primary.addSuppressed(secondary);
                throw primary;
            }
        }
    }

    private static InputStream openCalibration(String path) throws IOException {
        try {
            return new java.io.FileInputStream(android.system.Os.open(path,
                    android.system.OsConstants.O_RDONLY, 0));
        } catch (android.system.ErrnoException failure) {
            throw new IOException("PI calibration open failed: " + path + ";errno=" + failure.errno, failure);
        }
    }

    static byte[] readOptics(InputStream in, String path) throws IOException {
        byte[] bytes = new byte[112];
        int count = 0;
        while (count < bytes.length) {
            int read = in.read(bytes, count, bytes.length - count);
            if (read == -1) break;
            count += read;
        }
        if (count != bytes.length || in.read() != -1)
            throw new IOException("unexpected PI optics format: " + path + ";bytes_read=" + count);
        return bytes;
    }

    static void requireResourceDirectory(String path) throws java.io.IOException {
        String operation = "stat";
        try {
            android.system.StructStat stat = android.system.Os.stat(path);
            if (!android.system.OsConstants.S_ISDIR(stat.st_mode))
                throw new java.io.IOException("PI resource is not a directory: path=" + path
                        + ";mode=" + stat.st_mode);
            // open retains the kernel errno; access() may return only false for a denied read.
            operation = "open(O_RDONLY)";
            int flags = android.system.OsConstants.O_RDONLY;
            if (android.os.Build.VERSION.SDK_INT >= 27) flags |= android.system.OsConstants.O_CLOEXEC;
            java.io.FileDescriptor directory = android.system.Os.open(path, flags, 0);
            operation = "close(directory)";
            android.system.Os.close(directory);
        } catch (android.system.ErrnoException failure) {
            throw new java.io.IOException("PI resource " + operation + " failed: path=" + path
                    + ";uid=" + android.os.Process.myUid() + ";pid=" + android.os.Process.myPid()
                    + ";errno=" + failure.errno + ";errno_name=" + StockAvmShellProtocol.errnoName(failure.errno), failure);
        }
    }

    Surface input() { return input; }

    // These defaults and numeric types are the installed legacy AutoVideo contract.
    static int cameraType(String value) {
        if ("OV_0X1F".equals(value)) return 8;
        if ("TVI".equals(value)) return 3;
        if ("AHD".equals(value)) return 4;
        if ("SC120AT_960".equals(value)) return 10;
        if ("LIUBU_BF314C_960".equals(value)) return 11;
        if ("JUNGE_0X1F_960".equals(value)) return 12;
        return 1;
    }

    static int cameraParameterType(String value) { return "OV_480P_02".equals(value) ? 1 : 0; }

    static String property(String key, String fallback) throws Exception {
        return (String) MotionMediaProvider.invoke(Class.forName("android.os.SystemProperties")
                .getMethod("get", String.class, String.class), null, key, fallback);
    }

    private static String[] readColors(Context stock) throws Exception {
        Class<?> colors = Class.forName("com.byd.avc.util.CarBodyColorController", true, stock.getClassLoader());
        java.lang.reflect.Method init = colors.getDeclaredMethod("initCarBodyColors");
        init.setAccessible(true);
        MotionMediaProvider.invoke(init, null);
        java.lang.reflect.Field palette = colors.getDeclaredField("carBodyColors");
        palette.setAccessible(true);
        int[] values = (int[]) palette.get(null);
        if (values == null || values.length < 2 || values.length > 64)
            throw new IllegalArgumentException("invalid PI model color palette");
        java.lang.reflect.Method select = colors.getDeclaredMethod("setCarColorStrFromValue", int.class);
        select.setAccessible(true);
        String[] names = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            MotionMediaProvider.invoke(select, null, values[i]);
            names[i] = (String) MotionMediaProvider.invoke(colors.getMethod("getCurrentColor"), null);
        }
        return names;
    }

    static String readColor(File saved, int model, String[] colors) throws Exception {
        int index = 1; // OEM's default when no saved color belongs to the active model.
        if (saved.exists()) {
            if (saved.length() > 4096) throw new java.io.IOException("PI saved color is too large");
            org.json.JSONObject value = new org.json.JSONObject(new String(
                    java.nio.file.Files.readAllBytes(saved.toPath()), java.nio.charset.StandardCharsets.UTF_8));
            if (value.getInt("currentCarTypeValue") == model) index = value.getInt("currentCarbodyColorValue");
        }
        if (index < 0 || index >= colors.length)
            throw new IllegalArgumentException("invalid PI saved color index: " + index);
        return colors[index];
    }

    static final class ConfigurationException extends Exception {
        ConfigurationException(String message, Throwable cause) { super(message, cause); }
    }

    /** Provider-derived values; only the app reads them, shell retains file/native ownership. */
    static final class Snapshot {
        final String oemIdentity, resourceSuffix;
        final boolean threeD;
        final String[] colors;
        final LegacyPiProfile profile;

        Snapshot(String oemIdentity, String resourceSuffix, boolean threeD, String[] colors) {
            this(oemIdentity, resourceSuffix, threeD, colors, null);
        }

        Snapshot(String oemIdentity, String resourceSuffix, boolean threeD, String[] colors, LegacyPiProfile profile) {
            this.oemIdentity = oemIdentity;
            this.resourceSuffix = resourceSuffix;
            this.threeD = threeD;
            this.colors = colors == null ? null : colors.clone();
            this.profile = profile;
            validate();
        }

        void validate() {
            if (oemIdentity == null || oemIdentity.isEmpty() || oemIdentity.length() > 2048)
                throw new IllegalArgumentException("invalid PI OEM identity");
            if (resourceSuffix == null || resourceSuffix.length() > 64
                    || (!resourceSuffix.isEmpty() && !resourceSuffix.matches("/[A-Za-z0-9_-]+")))
                throw new IllegalArgumentException("invalid PI resource suffix");
            if (colors == null || colors.length < 2 || colors.length > 64)
                throw new IllegalArgumentException("invalid PI color palette size");
            for (String color : colors) {
                requirePath(color);
                if (color.length() > 64) throw new IllegalArgumentException("PI color name too long");
            }
        }

        void writeToParcel(android.os.Parcel parcel) {
            validate();
            parcel.writeString(oemIdentity); parcel.writeString(resourceSuffix);
            parcel.writeInt(threeD ? 1 : 0); parcel.writeInt(colors.length);
            for (String color : colors) parcel.writeString(color);
            parcel.writeInt(profile == null ? 0 : profile.cameraType);
            if (profile != null) parcel.writeInt(profile.parameterType);
        }

        static Snapshot readFromParcel(android.os.Parcel parcel, int height) {
            String identity = parcel.readString(), suffix = parcel.readString();
            int mode = parcel.readInt(), count = parcel.readInt();
            if ((mode != 0 && mode != 1) || count < 2 || count > 64)
                throw new IllegalArgumentException("invalid PI snapshot header");
            String[] colors = new String[count];
            for (int i = 0; i < count; i++) colors[i] = parcel.readString();
            if (parcel.dataAvail() < 4) throw new IllegalArgumentException("missing PI camera type");
            int type = parcel.readInt();
            if (type != 0 && parcel.dataAvail() < 4)
                throw new IllegalArgumentException("missing PI camera parameter type");
            return new Snapshot(identity, suffix, mode == 1, colors,
                    type == 0 ? null : new LegacyPiProfile(height, type, parcel.readInt()));
        }
    }

    void setViewpoint(int view, boolean horizontal) throws Exception {
        invoke("setViewpoint", new Class<?>[]{int.class}, viewpoint(view, horizontal));
    }
    void close() throws Exception {
        if (api == null) return;
        Throwable failure = null;
        try { invoke("freeDisplay", new Class<?>[0]); } catch (Throwable error) { failure = error; }
        try { invoke("terminate", new Class<?>[0]); }
        catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        try { if (input != null) input.release(); }
        catch (Throwable cleanup) {
            if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
        } finally { input = null; api = null; }
        if (failure != null) throw new Exception("PI cleanup failed", failure);
    }

    static int viewpoint(int view, boolean horizontal) {
        String layout = StockAvmPreview.layoutName(view);
        Integer value = nativeView(layout, horizontal);
        if (value == null) throw new UnsupportedOperationException("PI has no equivalent view: " + layout);
        return value;
    }

    /** The same installed PI view contract drives rendering and UI admission. */
    public static Integer nativeView(String layout, boolean horizontal) {
        int nativeView;
        switch (layout) {
            case "VIEW_2D_REAR_WHEELS": nativeView = 5; break;
            case "VIEW_2D_FRONT_WHEELS": nativeView = 4; break;
            case "VIEW_2D_FRONT": nativeView = 0; break;
            case "VIEW_2D_REAR": nativeView = 1; break;
            case "VIEW_2D_FRONT_FULL": nativeView = 6; break;
            case "VIEW_2D_REAR_FULL": nativeView = 7; break;
            case "VIEW_3D_FRONT": nativeView = 16; break;
            case "VIEW_3D_REAR": nativeView = 17; break;
            case "VIEW_3D_LEFT_FRONT": nativeView = 18; break;
            case "VIEW_3D_RIGHT_FRONT": nativeView = 19; break;
            case "VIEW_3D_LEFT_REAR": nativeView = 20; break;
            case "VIEW_3D_RIGHT_REAR": nativeView = 21; break;
            case "VIEW_3D_TOP": nativeView = 22; break;
            default: return null;
        }
        return horizontal ? nativeView : 4864 + nativeView;
    }

    static ReverseSteeringModelConfig.Bounds steeringBounds(String csv, String model, Map<String, String> raw) {
        String[] types = null, values = null;
        for (String line : csv.split("[\\r\\n]+")) {
            String[] fields = line.split(",", -1);
            if ("Type".equals(fields[0])) {
                if (types != null) throw new IllegalArgumentException("duplicate PI Type row");
                types = fields;
            } else if ("SteeringWheelMax".equals(fields[0])) {
                if (values != null) throw new IllegalArgumentException("duplicate PI steering row");
                values = fields;
            }
        }
        if (types == null || values == null || values.length != types.length)
            throw new IllegalArgumentException("PI steering configuration is incomplete");
        int column = -1;
        for (int i = 1; i < types.length; i++) if (model.equals(types[i].trim())) {
            if (column != -1) throw new IllegalArgumentException("duplicate PI model column");
            column = i;
        }
        if (column == -1) throw new IllegalArgumentException("PI model column missing: " + model);
        float maximum = Float.parseFloat(values[column].trim());
        if (!ReverseSteeringShift.hasValidBounds(-maximum, maximum))
            throw new IllegalArgumentException("invalid PI SteeringWheelMax: " + maximum);
        raw.put("Type", model); raw.put("SteeringWheelMax", values[column].trim());
        return new ReverseSteeringModelConfig.Bounds(-maximum, maximum);
    }

    private static void requirePath(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("invalid PI model: " + value);
    }
    private Object invoke(String method, Class<?>[] types, Object... args) throws Exception {
        return MotionMediaProvider.invoke(api.getClass().getMethod(method, types), api, args);
    }
    private static Object call(ClassLoader loader, String type, String method, Class<?>[] types, Object... args) throws Exception {
        return MotionMediaProvider.invoke(Class.forName(type, true, loader).getMethod(method, types), null, args);
    }
}
