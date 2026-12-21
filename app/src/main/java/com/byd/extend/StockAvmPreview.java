package com.byd.extend;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Parcel;
import android.view.Surface;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class StockAvmPreview {
    static final int VIEW_REAR_DUAL = 2018;
    static final int VIEW_REAR_LEFT = 2031;
    static final int VIEW_REAR_RIGHT = 2033;
    private static final int DIAGNOSTIC_VIEW_BASE = 10_000;
    static final int VIEW_BLIND_SPOT_LEFT = DIAGNOSTIC_VIEW_BASE + 8;
    static final int VIEW_BLIND_SPOT_RIGHT = DIAGNOSTIC_VIEW_BASE + 9;
    static final int VIEW_REAR_LEFT_CLAIRVOYANCE = 11_000;
    static final int VIEW_REAR_RIGHT_CLAIRVOYANCE = 11_001;
    static final float NORMAL_CAMERA_TILE_START_X = 0.433121019f;
    private static final String[] HORIZONTAL_LAYOUTS = {
            "VIEW_2D_TOP",
            "VIEW_2D_TOP_FULL",
            "VIEW_2D_FRONT",
            "VIEW_2D_REAR",
            "VIEW_2D_FRONT_FULL",
            "VIEW_2D_REAR_FULL",
            "VIEW_2D_LEFT_FRONT",
            "VIEW_2D_RIGHT_FRONT",
            "VIEW_2D_LEFT_REAR",
            "VIEW_2D_RIGHT_REAR",
            "VIEW_2D_FRONT_WHEELS",
            "VIEW_2D_REAR_WHEELS",
            "VIEW_2D_ALL_WHEELS",
            "VIEW_2D_ALL_WHEELS_OVER_SIZE",
            "VIEW_2D_FRONT_TOP",
            "VIEW_2D_REAR_TOP",
            "VIEW_3D_FRONT",
            "VIEW_3D_REAR",
            "VIEW_3D_LEFT",
            "VIEW_3D_RIGHT",
            "VIEW_3D_LEFT_FRONT",
            "VIEW_3D_RIGHT_FRONT",
            "VIEW_3D_LEFT_REAR",
            "VIEW_3D_RIGHT_REAR",
            "VIEW_3D_FREE_MODE",
            "VIEW_AHEAD_LEFT",
            "VIEW_AHEAD_RIGHT",
            "VIEW_TRANSPARENT_FRONT",
            "VIEW_TRANSPARENT_REAR",
            "VIEW_TURN_LEFT",
            "VIEW_TURN_RIGHT",
            "VIEW_3D_UAV",
            "VIEW_3D_OVERLOOK_VEHICLE_HEAD_ZOOM_IN",
            "VIEW_3D_OVERLOOK_VEHICLE_REAR_ZOOM_IN",
            "VIEW_2D_FRONT_APA",
            "VIEW_2D_REAR_APA",
            "VIEW_2D_FRONT_SINGLE_APA",
            "VIEW_2D_REAR_SINGLE_APA",
            "VIEW_2D_FRONT_FULL_APA",
            "VIEW_2D_REAR_FULL_APA",
            "VIEW_3D_TOP",
            "VIEW_3D_SUPER_TOP",
            "VIEW_2D_MECANUM",
            "VIEW_2D_IN_PLACE",
            "VIEW_CALI",
            "VIEW_2D_REAR_LEFT_AND_RIGHT",
            "VIEW_2D_FRONT_LEFT_AND_RIGHT",
            "VIEW_2D_FRONT_CLAIRVOYANCE",
            "VIEW_2D_REAR_CLAIRVOYANCE",
            "VIEW_2D_LEFT_CLAIRVOYANCE",
            "VIEW_2D_RIGHT_CLAIRVOYANCE"
    };

    static final String STOCK_PACKAGE = "com.byd.avc";
    private static final String STOCK_SDK_API = "com.byd.avc.panosdk.TSAPI";
    private static final String RESOURCE_CACHE = "/data/local/tmp/bydextend_avm";
    private static final long DISPLAY_READY_TIMEOUT_MS = 3_000;
    private static final long DISPLAY_STATUS_POLL_MS = 20;
    private static final long INPUT_SURFACE_READY_TIMEOUT_MS = 500;

    private final Context baseContext;
    private final BiConsumer<String, String> stageSink;
    private Object panoApi;
    private BydStockAvm byd;
    private LegacyStockAvm legacy;
    private PiStockAvm pi;
    private Surface surface;
    private Surface inputSurface;
    private int viewpoint = -1;

    StockAvmPreview(Context context, BiConsumer<String, String> stageSink) {
        baseContext = context;
        this.stageSink = stageSink;
    }

    static Config readConfig(Context context, BiConsumer<String, String> stageSink)
            throws Exception {
        String currentStage = "config_package_context";
        try {
            Context stockContext = context.createPackageContext(
                    STOCK_PACKAGE, Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            ClassLoader loader = stockContext.getClassLoader();
            stageSink.accept(currentStage, stockContext.getApplicationInfo().sourceDir);
            if (LegacyStockAvm.available(loader)) {
                currentStage = "config_legacy_pi";
                Context legacyContext = LegacyStockAvm.context(stockContext, context);
                Config config = LegacyStockAvm.readPreviewConfig(legacyContext);
                stageSink.accept(currentStage, config.detail());
                return config;
            }

            currentStage = "config_set_stock_context";
            invokeStatic(loader, "com.byd.avc.util.devicestates.DeviceStates", "setAVCContext",
                    new Class<?>[]{Context.class}, stockContext);
            stageSink.accept(currentStage, "ok");

            currentStage = "config_init_boot_board";
            invokeStatic(loader, "com.byd.avc.util.devicestates.CarStatus", "initBootBoard");
            stageSink.accept(currentStage, "ok");

            currentStage = "config_init_panorama_state";
            invokeStatic(loader, "com.byd.avc.util.devicestates.CarSetting",
                    "initPanoramaState", new Class<?>[]{Context.class}, stockContext);
            stageSink.accept(currentStage, "ok");

            currentStage = "config_init_panorama_db_state";
            int panoramaState = (Integer) invokeStatic(loader,
                    "android.provider.CarSettings$Config", "getInt",
                    new Class<?>[]{ContentResolver.class, String.class},
                    stockContext.getContentResolver(), "panorama_type");
            applyPanoramaState(loader, panoramaState);
            stageSink.accept(currentStage, "ok");

            currentStage = "config_init_car_body_type";
            invokeStatic(loader, "com.byd.avc.util.devicestates.CarStatus",
                    "initCarBodyTypeValue", new Class<?>[]{Context.class}, stockContext);
            stageSink.accept(currentStage, "ok");

            currentStage = "config_read_values";
            int panoWidth = (Integer) invokeStatic(loader,
                    "com.byd.avc.util.devicestates.CarSetting", "getPanoWidth");
            int panoHeight = (Integer) invokeStatic(loader,
                    "com.byd.avc.util.devicestates.CarSetting", "getPanoHeight");
            int modelValue = (Integer) invokeStatic(loader,
                    "com.byd.avc.util.devicestates.CarStatus", "getCarBodyTypeValue",
                    new Class<?>[]{Context.class}, stockContext);
            String carSeries = (String) invokeStatic(loader,
                    "com.byd.avc.util.devicestates.CarStatus", "getCarSeries");
            String carType = (String) invokeStatic(loader,
                    "com.byd.avc.util.devicestates.CarStatus", "getCarBodyType",
                    new Class<?>[]{Context.class}, stockContext);
            String subCarType = (String) invokeStatic(loader,
                    "com.byd.avc.util.devicestates.CarStatus", "getSubCarType",
                    new Class<?>[]{Context.class}, stockContext);
            Config config = new Config(panoramaState, modelValue, panoWidth, panoHeight,
                    carSeries, carType, subCarType);
            String[] bydAssets = stockContext.getAssets().list("resource_byd/" + carType);
            String[] piAssets = stockContext.getAssets().list("resource_pi/" + carType);
            if ((bydAssets != null && bydAssets.length > 0) || (piAssets != null && piAssets.length > 0)) {
                // Vehicle-identity validation must stay in the real application, not the shell.
                try {
                    config.intrinsic = (String) invokeStatic(loader,
                            "com.byd.avc.resources.InternalParameters", "getInCamParam");
                } catch (Exception unavailable) {
                    stageSink.accept("config_avm_intrinsic", StockAvmShellProtocol.diagnostic(unavailable));
                }
            }
            config.validate();
            stageSink.accept(currentStage, config.detail());
            return config;
        } catch (Throwable error) {
            throw new StageException(currentStage, error);
        }
    }

    synchronized boolean open(
            Surface requestedSurface, int requestedViewpoint, Config config,
            boolean horizontal, boolean stockDewarp) throws Exception {
        if (!isAllowedViewpoint(requestedViewpoint)) {
            requestedSurface.release();
            throw new IllegalArgumentException("Unsupported stock AVM viewpoint: "
                    + requestedViewpoint);
        }
        config.validate();
        if (!requestedSurface.isValid()) {
            requestedSurface.release();
            throw new IllegalArgumentException("Surface is invalid");
        }
        if (surface != null && (byd != null || pi != null || legacy != null || panoApi != null)) {
            try {
                if (legacy != null) {
                    legacy.setViewpoint(requestedViewpoint, horizontal);
                    viewpoint = requestedViewpoint;
                    return false;
                }
                if (pi != null) {
                    pi.setViewpoint(requestedViewpoint, horizontal);
                    viewpoint = requestedViewpoint;
                    return false;
                }
                if (byd != null) {
                    byd.setViewpoint(requestedViewpoint, horizontal);
                    viewpoint = requestedViewpoint;
                    return false;
                }
                applyOrientation(panoApi, horizontal);
                int result = applyViewpoint(panoApi, requestedViewpoint);
                viewpoint = requestedViewpoint;
                stage("set_viewpoint", requestedViewpoint + ";layout="
                        + layoutName(requestedViewpoint) + ";orientation="
                        + orientationName(horizontal) + ";result=" + result);
                return false;
            } finally {
                requestedSurface.release();
            }
        }

        Object openedApi = null;
        String currentStage = "package_context";
        try {
            Context stockContext = baseContext.createPackageContext(
                    STOCK_PACKAGE, Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            ClassLoader loader = stockContext.getClassLoader();
            ApplicationInfo info = stockContext.getApplicationInfo();
            stage(currentStage, "base=" + baseContext.getPackageName()
                    + ";base_op=" + opPackageName(baseContext)
                    + ";stock=" + stockContext.getPackageName()
                    + ";stock_op=" + opPackageName(stockContext)
                    + ";source=" + info.sourceDir + ";native=" + info.nativeLibraryDir);

            if (LegacyStockAvm.available(loader)) {
                currentStage = "initialize_legacy_pi";
                stage("select_renderer", "PI;source=installed_autovideo");
                legacy = new LegacyStockAvm();
                legacy.open(LegacyStockAvm.context(stockContext, baseContext), config,
                        requestedSurface, requestedViewpoint, horizontal);
                inputSurface = legacy.input();
                surface = requestedSurface;
                viewpoint = requestedViewpoint;
                return true;
            }

            currentStage = "set_stock_context";
            invokeStatic(loader, "com.byd.avc.util.devicestates.DeviceStates", "setAVCContext",
                    new Class<?>[]{Context.class}, stockContext);
            stage(currentStage, "ok");

            currentStage = "init_boot_board";
            invokeStatic(loader, "com.byd.avc.util.devicestates.CarStatus", "initBootBoard");
            stage(currentStage, "ok");

            currentStage = "init_panorama_state";
            invokeStatic(loader, "com.byd.avc.util.devicestates.CarSetting",
                    "initPanoramaState", new Class<?>[]{Context.class}, stockContext);
            stage(currentStage, "ok");

            currentStage = "apply_vehicle_config";
            applyConfig(loader, stockContext, config);
            stage(currentStage, config.detail());

            currentStage = "set_screen_density";
            invokeStatic(loader, "com.byd.avc.util.devicestates.DevControler", "initDev");
            invokeStatic(loader, "com.byd.avc.util.devicestates.DeviceStates$ScreenStatus",
                    "setDensity");
            stage(currentStage, "ok");

            currentStage = "select_renderer";
            String sdk = null;
            Throwable lookupFailure = null;
            try {
                sdk = rendererName(loader, stockContext, config);
            } catch (Exception | LinkageError failure) {
                lookupFailure = failure;
                stage("renderer_lookup_error", android.util.Log.getStackTraceString(failure));
            }
            ReverseSteeringModelConfig.RendererMarker marker = sdk == null && !config.usesLegacyTsRenderer()
                    ? ReverseSteeringModelConfig.readRendererMarkerFromApp() : null;
            ReverseSteeringModelConfig.RendererResolution renderer;
            try {
                renderer = config.stockRenderer(sdk, marker);
            } catch (Exception selectionError) {
                if (lookupFailure != null) selectionError.addSuppressed(lookupFailure);
                throw selectionError;
            }
            stage(currentStage, renderer.renderer + ";source=" + renderer.source + ";marker=" + renderer.markerStatus);
            if ("PI".equals(renderer.renderer)) {
                currentStage = "initialize_pi";
                pi = new PiStockAvm(stageSink);
                inputSurface = pi.open(stockContext, config, requestedSurface, requestedViewpoint, horizontal);
                surface = requestedSurface;
                viewpoint = requestedViewpoint;
                return true;
            }
            if ("BYD".equals(renderer.renderer)) {
                ReverseSteeringModelConfig.Selection selection = new ReverseSteeringModelConfig.PreparedModel(
                        stockContext, stockContext.getPackageManager().getPackageInfo(STOCK_PACKAGE, 0),
                        config.carType + "/" + config.subCarType, config.modelValue,
                        config.carType, config.subCarType).resolveResources(renderer);
                currentStage = "initialize_byd";
                if (byd == null) byd = new BydStockAvm(stageSink);
                byd.open(stockContext, config, selection, requestedSurface, requestedViewpoint, horizontal);
                inputSurface = byd.input();
                surface = requestedSurface;
                viewpoint = requestedViewpoint;
                return true;
            }

            currentStage = "set_sub_car_type";
            invokeStatic(loader, "com.byd.avc.util.devicestates.CarStatus",
                    "setSettingSubCarType");
            stage(currentStage, "ok");

            currentStage = "init_device_controller";
            invokeStatic(loader, "com.byd.avc.util.devicestates.DevControler", "initDev");
            stage(currentStage, "ok");

            currentStage = "read_car_color";
            invokeStatic(loader, "com.byd.avc.util.CarBodyColorController", "getCarBodyColor");
            stage(currentStage, "ok");

            currentStage = "use_existing_resources";
            Class<?> resources = Class.forName(
                    "com.byd.avc.resources.ResourcesManager", true, loader);
            resources.getField("isAllPanoResourceOK").setBoolean(null, true);
            resources.getField("isAllCarModelResourceOK").setBoolean(null, true);
            resources.getField("isZMResResourceOK").setBoolean(null, true);
            stage(currentStage, "stock_resources_already_present");

            currentStage = "resolve_sdk_config";
            SdkConfig sdkConfig = resolveSdkConfig(loader, stockContext, config);
            stage(currentStage, sdkConfig.detail());

            currentStage = "configure_stock_dewarp";
            String selectedViewConfig = stockDewarp
                    ? selectedViewConfigName(loader, config.panoHeight) : "not_resolved";
            String standardName = "SViewConfig_" + config.panoHeight + ".json";
            String cepsName = "CEPS_" + standardName;
            File standardConfig = new File(sdkConfig.resourcePath, standardName);
            File cepsConfig = new File(sdkConfig.resourcePath, cepsName);
            if (stockDewarp) {
                boolean standardChanged = configureRearSideDewarp(standardConfig, true);
                boolean cepsChanged = configureRearSideDewarp(cepsConfig, true);
                stage(currentStage, "enabled=true;selected=" + selectedViewConfig
                        + ";standard_changed=" + standardChanged
                        + ";ceps_changed=" + cepsChanged);
            } else {
                boolean standardPatched = isRearSideDewarpEnabled(standardConfig);
                boolean cepsPatched = isRearSideDewarpEnabled(cepsConfig);
                int removedViewConfigs = 0;
                if (standardPatched || cepsPatched) {
                    removedViewConfigs = resetCachedViewConfigs(
                            new File(sdkConfig.resourcePath), config.panoHeight);
                    copyAssetDirectory(loader, stockContext,
                            "resource_ts/" + config.carType + "/CarModel/" + config.subCarType,
                            sdkConfig.resourcePath);
                    if (isRearSideDewarpEnabled(standardConfig)
                            || isRearSideDewarpEnabled(cepsConfig)) {
                        throw new IllegalStateException("stock SView restore retained dewarp");
                    }
                }
                stage(currentStage, "enabled=false;selected=" + selectedViewConfig
                        + ";standard_patched=" + standardPatched
                        + ";ceps_patched=" + cepsPatched
                        + ";restored=" + (removedViewConfigs > 0)
                        + ";removed=" + removedViewConfigs);
            }

            currentStage = "disable_sdk_debug";
            boolean debugChanged = disableSdkDebug(
                    new File(sdkConfig.resourcePath, "Vehicle_Configuration.json"));
            stage(currentStage, debugChanged ? "changed_to_false" : "already_false");

            currentStage = "patch_rear_clairvoyance";
            boolean clairvoyanceChanged = patchRearClairvoyance(
                    new File(sdkConfig.resourcePath, "Vehicle_Configuration.json"));
            stage(currentStage, clairvoyanceChanged
                    ? "rear_ids_14_15_single_applied" : "already_applied");

            currentStage = "set_camera_index";
            invokeStatic(loader, "com.byd.avc.panobase.PanoCameraIndex", "setDirections",
                    new Class<?>[]{String.class}, sdkConfig.cameraDirections);
            stage(currentStage, sdkConfig.cameraDirections);

            currentStage = "get_panosdk_api";
            Class<?> apiClass = Class.forName(STOCK_SDK_API, true, loader);
            Method getInstance = apiClass.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            openedApi = getInstance.invoke(null);
            if (openedApi == null) {
                throw new IllegalStateException("panosdk.TSAPI.getInstance returned null");
            }
            stage(currentStage, openedApi.getClass().getName());

            currentStage = "initialize_panosdk";
            Object initialized = invoke(openedApi, "initialize",
                    new Class<?>[]{Context.class, String.class, String.class, String.class,
                            String.class, String.class, String.class, String.class, String.class,
                            int.class, int.class, int.class, int.class, int.class, String.class,
                            int.class, int.class},
                    stockContext, config.carType, config.subCarType, config.subCarType,
                    String.valueOf(sdkConfig.resolution), sdkConfig.carBodyColor,
                    sdkConfig.resourcePath, sdkConfig.parameterPath, sdkConfig.panoResourcePath,
                    config.panoWidth, config.panoHeight,
                    sdkConfig.screenWidth, sdkConfig.screenHeight, 0,
                    sdkConfig.commonPath, sdkConfig.cameraType, 0);
            if (!Boolean.TRUE.equals(initialized)) {
                throw new IllegalStateException("panosdk.TSAPI.initialize returned "
                        + initialized);
            }
            stage(currentStage, "ok");

            currentStage = "set_screen_rotation";
            applyOrientation(openedApi, horizontal);
            stage(currentStage, orientationName(horizontal));

            currentStage = "verify_initialize_status";
            Object statusOwner = invokeStatic(loader,
                    "com.ts.avm.bydsdk.CameraSdkStatus", "getInstance");
            String sdkStatus = String.valueOf(invoke(
                    statusOwner, "getStatus", new Class<?>[0]));
            if (!"Initialized".equals(sdkStatus) && !"Configured".equals(sdkStatus)
                    && !"Started".equals(sdkStatus)) {
                throw new IllegalStateException("camera SDK status is " + sdkStatus);
            }
            stage(currentStage, sdkStatus);

            currentStage = "init_display";
            Object displayReady = invoke(openedApi, "initDisplay",
                    new Class<?>[]{Surface.class}, requestedSurface);
            if (!Boolean.TRUE.equals(displayReady)) {
                throw new IllegalStateException("panosdk.TSAPI.initDisplay returned "
                        + displayReady);
            }
            stage(currentStage, "ok");

            currentStage = "verify_display_status";
            String displayStatus = awaitDisplayReady(loader);
            if (!isDisplayReadyStatus(displayStatus)) {
                throw new IllegalStateException("camera SDK display status is " + displayStatus);
            }
            stage(currentStage, displayStatus);

            currentStage = "set_viewpoint";
            int layoutResult = applyViewpoint(openedApi, requestedViewpoint);
            stage(currentStage, requestedViewpoint + ";layout="
                    + layoutName(requestedViewpoint) + ";result=" + layoutResult);

            currentStage = "get_camera_input_surface";
            Surface openedInput = awaitInputSurface(openedApi);
            if (openedInput == null || !openedInput.isValid()) {
                throw new IllegalStateException("AVM input Surface is invalid");
            }
            stage(currentStage, "valid");

            panoApi = openedApi;
            surface = requestedSurface;
            inputSurface = openedInput;
            viewpoint = requestedViewpoint;
            return true;
        } catch (Throwable error) {
            // Shell cleanup owns partial opens too; acknowledge output only after detach succeeds.
            panoApi = openedApi;
            surface = requestedSurface;
            throw new StageException(error instanceof BydStockAvm.CloudConfigStatException
                    ? "byd_cloud_config_stat" : currentStage, error);
        }
    }

    private static String opPackageName(Context context) {
        return Build.VERSION.SDK_INT >= 29
                ? context.getOpPackageName() : context.getPackageName();
    }

    synchronized boolean isOpen() {
        return surface != null;
    }

    synchronized int getViewpoint() {
        return viewpoint;
    }

    synchronized Surface getInputSurface() {
        if (inputSurface == null || !inputSurface.isValid()) {
            throw new IllegalStateException("AVM input Surface is unavailable");
        }
        return inputSurface;
    }

    synchronized void close() throws Exception {
        Object activeApi = panoApi;
        Surface activeSurface = surface;
        panoApi = null;
        surface = null;
        inputSurface = null;
        viewpoint = -1;
        Throwable failure = terminate(activeApi);
        if (pi != null) {
            try { pi.close(); } catch (Throwable error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
            pi = null;
        }
        if (byd != null) {
            try { byd.close(); } catch (Throwable error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        if (legacy != null) {
            try { legacy.close(); legacy = null; } catch (Throwable error) {
                if (failure == null) failure = error; else failure.addSuppressed(error);
            }
        }
        if (failure == null && activeSurface != null) activeSurface.release();
        // AvmController retains this exact Surface in a static cache across SDK sessions.
        stage("closed", failure == null ? "ok" : summary(failure));
        if (failure != null) throw new Exception(failure);
    }

    static boolean isAllowedViewpoint(int viewpoint) {
        return viewpoint == VIEW_REAR_DUAL
                || viewpoint == VIEW_REAR_LEFT
                || viewpoint == VIEW_REAR_RIGHT
                || viewpoint == VIEW_REAR_LEFT_CLAIRVOYANCE
                || viewpoint == VIEW_REAR_RIGHT_CLAIRVOYANCE
                || isDiagnosticViewpoint(viewpoint);
    }

    static String viewName(int viewpoint) {
        switch (viewpoint) {
            case VIEW_REAR_DUAL: return "rear_dual_2018";
            case VIEW_REAR_LEFT: return "rear_left_2031";
            case VIEW_REAR_RIGHT: return "rear_right_2033";
            case VIEW_REAR_LEFT_CLAIRVOYANCE: return "rear_left_clairvoyance_test";
            case VIEW_REAR_RIGHT_CLAIRVOYANCE: return "rear_right_clairvoyance_test";
            default:
                if (isDiagnosticViewpoint(viewpoint)) return layoutName(viewpoint);
                throw new IllegalArgumentException("Unsupported viewpoint: " + viewpoint);
        }
    }

    static String layoutName(int viewpoint) {
        switch (viewpoint) {
            case VIEW_REAR_DUAL: return "VIEW_2D_REAR_WHEELS";
            case VIEW_REAR_LEFT:
            case VIEW_REAR_RIGHT:
                return "VIEW_2D_REAR_WHEELS";
            case VIEW_REAR_LEFT_CLAIRVOYANCE: return "VIEW_2D_REAR_LEFT";
            case VIEW_REAR_RIGHT_CLAIRVOYANCE: return "VIEW_2D_REAR_RIGHT";
            default:
                int index = viewpoint - DIAGNOSTIC_VIEW_BASE;
                if (index >= 0 && index < HORIZONTAL_LAYOUTS.length) {
                    return HORIZONTAL_LAYOUTS[index];
                }
                throw new IllegalArgumentException("Unsupported viewpoint: " + viewpoint);
        }
    }

    static int horizontalLayoutCount() {
        return HORIZONTAL_LAYOUTS.length;
    }

    static int horizontalViewpoint(int index) {
        if (index < 0 || index >= HORIZONTAL_LAYOUTS.length) {
            throw new IllegalArgumentException("Unsupported horizontal layout index: " + index);
        }
        return DIAGNOSTIC_VIEW_BASE + index;
    }

    static String horizontalLayoutName(int index) {
        return layoutName(horizontalViewpoint(index));
    }

    static boolean usesTopCameraTileCrop(int viewpoint) {
        String layout = layoutName(viewpoint);
        return "VIEW_2D_LEFT_REAR".equals(layout)
                || "VIEW_2D_RIGHT_REAR".equals(layout);
    }

    static float focusedTileStartX(int viewpoint) {
        return usesTopCameraTileCrop(viewpoint) ? NORMAL_CAMERA_TILE_START_X : 0.0f;
    }

    private static boolean isDiagnosticViewpoint(int viewpoint) {
        int index = viewpoint - DIAGNOSTIC_VIEW_BASE;
        return index >= 0 && index < HORIZONTAL_LAYOUTS.length;
    }

    private void stage(String name, String detail) {
        stageSink.accept(name, detail);
    }

    private static String rendererName(ClassLoader loader, Context stock, Config config) throws Exception {
        if (config.panoramaState == 5) return "APA";
        String cars = "com.byd.avc.util.devicestates.car.";
        Object manager = invokeStatic(loader, cars + "CarManager", "getInstance");
        // Use the OEM model dispatcher without starting its unrelated CarBusManager.
        invokeStatic(loader, cars + "config.CarInfoUtils", "initCarInfo", new Class<?>[]{Context.class}, stock);
        java.lang.reflect.Method select = manager.getClass().getDeclaredMethod("initCar");
        select.setAccessible(true);
        select.invoke(manager);
        Object car = invoke(manager, "getCurCar", new Class<?>[0]);
        if (car == null || car.getClass().getName().equals(cars + "series.DefaultCar"))
            throw new IllegalStateException("OEM car dispatcher did not recognize " + config.detail());
        Object sdk = invokeStatic(loader, "com.byd.avc.sdk.RenderSdkHelper", "getInstance");
        Object name = invoke(sdk, "getSDKTypeName", new Class<?>[0]);
        if (!(name instanceof String) || ((String) name).trim().isEmpty())
            throw new IllegalStateException("OEM renderer name missing for " + car.getClass().getName());
        return ((String) name).trim();
    }

    private static void applyConfig(ClassLoader loader, Context stockContext, Config config)
            throws Exception {
        config.validate();
        applyPanoramaState(loader, config.panoramaState);
        setStaticField(loader, "com.byd.avc.util.devicestates.CarStatus",
                "modelValue", config.modelValue);
        setStaticField(loader, "com.byd.avc.util.devicestates.CarStatus",
                "mCarSeries", config.carSeries);

        int width = (Integer) invokeStatic(loader,
                "com.byd.avc.util.devicestates.CarSetting", "getPanoWidth");
        int height = (Integer) invokeStatic(loader,
                "com.byd.avc.util.devicestates.CarSetting", "getPanoHeight");
        String carType = (String) invokeStatic(loader,
                "com.byd.avc.util.devicestates.CarStatus", "getCarBodyType",
                new Class<?>[]{Context.class}, stockContext);
        String subCarType = (String) invokeStatic(loader,
                "com.byd.avc.util.devicestates.CarStatus", "getSubCarType",
                new Class<?>[]{Context.class}, stockContext);
        if (width != config.panoWidth || height != config.panoHeight) {
            throw new IllegalStateException("pano dimensions changed: " + width + "x" + height);
        }
        if (!config.carType.equals(carType) || !config.subCarType.equals(subCarType)) {
            throw new IllegalStateException("vehicle config mismatch: "
                    + carType + "/" + subCarType);
        }
    }

    private static void applyPanoramaState(ClassLoader loader, int panoramaState)
            throws Exception {
        validatePanoramaState(panoramaState);
        setStaticField(loader, "com.byd.avc.util.devicestates.CarSetting",
                "panoramaState", panoramaState);
        invokeStatic(loader, "com.byd.avc.BYDAutoPanoService.PanoramaDevices",
                "setPanoramaState", new Class<?>[]{int.class}, panoramaState);
    }

    private static void validatePanoramaState(int panoramaState) {
        if (panoramaState != 1 && panoramaState != 4 && panoramaState != 5) {
            throw new IllegalArgumentException("unsupported panorama state: "
                    + panoramaState);
        }
    }

    private static SdkConfig resolveSdkConfig(
            ClassLoader loader, Context stockContext, Config config) throws Exception {
        int resolution = resolution(config.panoramaState, config.panoHeight);
        String resolutionDir = resolutionDirectory(resolution);
        boolean mode3d = (Boolean) invokeStatic(loader,
                "com.byd.avc.util.devicestates.CarStatus", "is3DMode",
                new Class<?>[]{Context.class}, stockContext);
        String resourcePath = RESOURCE_CACHE + "/model";
        String parameterPath = RESOURCE_CACHE + "/parameters";
        String panoResourcePath = RESOURCE_CACHE + "/pano";
        String commonPath = RESOURCE_CACHE + "/common";
        copyAssetDirectory(loader, stockContext,
                "resource_ts/" + config.carType + "/CarModel/" + config.subCarType,
                resourcePath);
        copyAssetDirectory(loader, stockContext,
                "resource_ts/" + config.carType + "/" + resolutionDir,
                parameterPath);
        copyAssetDirectory(loader, stockContext,
                mode3d ? "pano_3d_resources/" + config.carType : "pano_resources",
                panoResourcePath);
        copyAssetDirectory(loader, stockContext, "resource_ts/common", commonPath);

        int screenWidth = Math.round((Float) invokeStatic(loader,
                "com.byd.avc.util.devicestates.DeviceStates$ScreenStatus", "getPadWidth"));
        int screenHeight = Math.round((Float) invokeStatic(loader,
                "com.byd.avc.util.devicestates.DeviceStates$ScreenStatus", "getPadHeight"));
        String carBodyColor = (String) invokeStatic(loader,
                "com.byd.avc.util.CarBodyColorController", "getCurrentColor");
        int cameraType = (Integer) invokeStatic(loader,
                "com.byd.avc.util.devicestates.CarSetting", "getPanoCameraType");
        String supplier = (String) invokeStatic(loader,
                "com.byd.avc.util.devicestates.CarSetting", "getCameraSupplier");
        Map<?, ?> functionDomainSuppliers = (Map<?, ?>) getStaticField(loader,
                "com.byd.avc.autostudy.utils.CameraAutoStudyMap",
                "FUNCTION_DOMAIN_CONTROLLER_SUPPLIER_MAP");
        String cameraDirections = supplier != null && !supplier.isEmpty()
                && functionDomainSuppliers.containsValue(supplier)
                ? "rear_left_right_front" : "rear_left_front_right";

        requireDirectory("resourcePath", resourcePath);
        if (screenWidth < 320 || screenWidth > 4096
                || screenHeight < 240 || screenHeight > 4096) {
            throw new IllegalStateException("invalid screen dimensions: "
                    + screenWidth + "x" + screenHeight);
        }
        return new SdkConfig(resolution, resourcePath, parameterPath, panoResourcePath,
                commonPath, screenWidth, screenHeight,
                carBodyColor == null ? "" : carBodyColor, cameraType,
                cameraDirections, supplier == null ? "" : supplier);
    }

    static void copyAssetDirectory(
            ClassLoader loader, Context stockContext, String assetPath, String destination)
            throws Exception {
        Object copied = invokeStatic(loader, "com.byd.avc.resources.ResourcesManager",
                "copyFilesFromAssets", new Class<?>[]{Context.class, String.class, String.class},
                stockContext, assetPath, destination);
        if (!Boolean.TRUE.equals(copied)) {
            throw new IllegalStateException("asset copy failed: " + assetPath);
        }
        requireDirectory(assetPath, destination);
        String[] files = new File(destination).list();
        if (files == null || files.length == 0) {
            throw new IllegalStateException("asset directory is empty: " + assetPath);
        }
    }

    static int resolution(int panoramaState, int panoHeight) {
        if (panoramaState == 1) return panoHeight == 1200 ? 3 : 4;
        return 2;
    }

    static String resolutionDirectory(int resolution) {
        switch (resolution) {
            case 4: return "1300P";
            case 3: return "1200P";
            case 2: return "960P";
            case 1: return "720P";
            case 0: return "480P";
            default: throw new IllegalArgumentException("unsupported resolution: " + resolution);
        }
    }

    private static void requireDirectory(String name, String path) {
        File directory = new File(path);
        if (!directory.isDirectory()) {
            throw new IllegalStateException(name + " is missing: " + path);
        }
    }

    static boolean disableSdkDebug(File configFile) throws Exception {
        String text = new String(Files.readAllBytes(configFile.toPath()),
                StandardCharsets.UTF_8);
        Matcher enabled = Pattern.compile("\\\"isDebug\\\"\\s*:\\s*true").matcher(text);
        if (!enabled.find()) {
            if (Pattern.compile("\\\"isDebug\\\"\\s*:\\s*false").matcher(text).find()) {
                return false;
            }
            throw new IllegalStateException("isDebug is missing: " + configFile);
        }
        String patched = enabled.replaceFirst("\"isDebug\": false");
        if (Pattern.compile("\\\"isDebug\\\"\\s*:\\s*true").matcher(patched).find()) {
            throw new IllegalStateException("multiple enabled isDebug values: " + configFile);
        }
        Files.write(configFile.toPath(), patched.getBytes(StandardCharsets.UTF_8));
        return true;
    }

    static boolean patchRearClairvoyance(File configFile) throws Exception {
        String text = new String(Files.readAllBytes(configFile.toPath()),
                StandardCharsets.UTF_8);
        Pattern existing = Pattern.compile(
                "(?m)^(\\s*)\\\"VIEW_2D_REAR_(LEFT|RIGHT)\\\"\\s*:[^\\r\\n]*$");
        Matcher existingMatcher = existing.matcher(text);
        int existingCount = countMatches(existingMatcher);
        if (existingCount == 4) {
            existingMatcher.reset();
            StringBuffer migrated = new StringBuffer();
            int mappingIndex = 0;
            while (existingMatcher.find()) {
                boolean horizontal = mappingIndex++ < 2;
                String area = "LEFT".equals(existingMatcher.group(2)) ? "14" : "15";
                String trailingComma = existingMatcher.group(0).trim().endsWith(",")
                        ? "," : "";
                String replacement = existingMatcher.group(1) + "\"VIEW_2D_REAR_"
                        + existingMatcher.group(2) + "\": [" + (horizontal ? "15" : "0")
                        + ",[" + area + ",-1,-1,0,65535]]" + trailingComma;
                existingMatcher.appendReplacement(
                        migrated, Matcher.quoteReplacement(replacement));
            }
            existingMatcher.appendTail(migrated);
            String patched = migrated.toString();
            if (patched.equals(text)) return false;
            Files.write(configFile.toPath(), patched.getBytes(StandardCharsets.UTF_8));
            return true;
        }
        if (existingCount != 0) {
            throw new IllegalStateException("partial rear clairvoyance mapping");
        }

        Pattern anchor = Pattern.compile(
                "(?m)^(\\s*)\\\"VIEW_2D_RIGHT_CLAIRVOYANCE\\\"\\s*:\\s*"
                        + "\\[(7|8),([^\\r\\n]*)$");
        Matcher matcher = anchor.matcher(text);
        StringBuffer output = new StringBuffer();
        int replacements = 0;
        while (matcher.find()) {
            String indent = matcher.group(1);
            String layout = "8".equals(matcher.group(2)) ? "15" : "0";
            String replacement = matcher.group(0) + ",\n"
                    + indent + "\"VIEW_2D_REAR_LEFT\": [" + layout
                    + ",[14,-1,-1,0,65535]],\n"
                    + indent + "\"VIEW_2D_REAR_RIGHT\": [" + layout
                    + ",[15,-1,-1,0,65535]]";
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
            replacements++;
        }
        matcher.appendTail(output);
        if (replacements != 2) {
            throw new IllegalStateException("expected H/V clairvoyance anchors, found "
                    + replacements);
        }
        String patched = output.toString();
        if (patched.equals(text)) return false;
        Files.write(configFile.toPath(), patched.getBytes(StandardCharsets.UTF_8));
        return true;
    }

    static boolean configureRearSideDewarp(File configFile, boolean enabled) throws Exception {
        if (!enabled) return false;
        if (!configFile.isFile()) {
            throw new IllegalStateException("stock SView config is missing: " + configFile);
        }
        String original = new String(Files.readAllBytes(configFile.toPath()),
                StandardCharsets.UTF_8);
        String patched = patchRearSideDewarpBlock(original, "LEFT", 1);
        patched = patchRearSideDewarpBlock(patched, "RIGHT", 3);
        if (patched.equals(original)) return false;
        Files.write(configFile.toPath(), patched.getBytes(StandardCharsets.UTF_8));
        return true;
    }

    static boolean isRearSideDewarpEnabled(File configFile) throws Exception {
        if (!configFile.isFile()) {
            throw new IllegalStateException("stock SView config is missing: " + configFile);
        }
        String original = new String(Files.readAllBytes(configFile.toPath()),
                StandardCharsets.UTF_8);
        boolean leftEnabled = patchRearSideDewarpBlock(original, "LEFT", 1).equals(original);
        boolean rightEnabled = patchRearSideDewarpBlock(original, "RIGHT", 3).equals(original);
        if (leftEnabled != rightEnabled) {
            throw new IllegalStateException("partial stock rear-side dewarp: " + configFile);
        }
        return leftEnabled;
    }

    static int resetCachedViewConfigs(File resourcePath, int panoHeight) throws Exception {
        int removed = 0;
        String standardName = "SViewConfig_" + panoHeight + ".json";
        if (Files.deleteIfExists(new File(resourcePath, standardName).toPath())) removed++;
        if (Files.deleteIfExists(new File(resourcePath, "CEPS_" + standardName).toPath())) {
            removed++;
        }
        return removed;
    }

    private static String patchRearSideDewarpBlock(
            String text, String side, int expectedCameraIndex) {
        String areaName = "AREA_ID_2D_" + side + "_BACK";
        Pattern areaPattern = Pattern.compile(
                "(?s)(\\{[^{}]*\\\"NAME\\\"\\s*:\\s*\\\""
                        + areaName + "\\\"[^{}]*\\})");
        Matcher areaMatcher = areaPattern.matcher(text);
        if (!areaMatcher.find()) {
            throw new IllegalStateException("missing stock area: " + areaName);
        }
        int areaStart = areaMatcher.start(1);
        int areaEnd = areaMatcher.end(1);
        String area = areaMatcher.group(1);
        if (areaMatcher.find()) {
            throw new IllegalStateException("duplicate stock area: " + areaName);
        }

        Matcher indexMatcher = Pattern.compile(
                "\\\"INPUT_CAM_IDX\\\"\\s*:\\s*(-?\\d+)").matcher(area);
        if (!indexMatcher.find() || Integer.parseInt(indexMatcher.group(1)) != expectedCameraIndex
                || indexMatcher.find()) {
            throw new IllegalStateException("unexpected camera index for " + areaName);
        }

        Matcher typeMatcher = Pattern.compile(
                "\\\"TYPE\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"").matcher(area);
        if (!typeMatcher.find()) {
            throw new IllegalStateException("missing stock type for " + areaName);
        }
        String type = typeMatcher.group(1);
        if (typeMatcher.find()) {
            throw new IllegalStateException("duplicate stock type for " + areaName);
        }

        Matcher strengthMatcher = Pattern.compile(
                "\\\"DEWARP_STRENGTH\\\"\\s*:\\s*([0-9.]+)").matcher(area);
        boolean hasStrength = strengthMatcher.find();
        String strength = hasStrength ? strengthMatcher.group(1) : null;
        if (hasStrength && strengthMatcher.find()) {
            throw new IllegalStateException("duplicate dewarp strength for " + areaName);
        }
        if ("INPUT_CAM_CROPPED".equals(type)) {
            if (!hasStrength || Float.parseFloat(strength) != 1.0f) {
                throw new IllegalStateException("unexpected dewarp strength for " + areaName);
            }
            return text;
        }
        if (!"SINGLE_CAM_TETHERED_REAR".equals(type) || hasStrength) {
            throw new IllegalStateException("unexpected stock dewarp state for " + areaName);
        }

        Pattern typeLinePattern = Pattern.compile(
                "(?m)^([ \\t]*)(\\\"TYPE\\\"[ \\t]*:[ \\t]*)"
                        + "\\\"SINGLE_CAM_TETHERED_REAR\\\"([ \\t]*,[ \\t]*)(\\r?\\n)");
        Matcher typeLine = typeLinePattern.matcher(area);
        if (!typeLine.find()) {
            throw new IllegalStateException("unsupported stock type line for " + areaName);
        }
        String replacement = typeLine.group(1) + typeLine.group(2)
                + "\"INPUT_CAM_CROPPED\"" + typeLine.group(3) + typeLine.group(4)
                + typeLine.group(1) + "\"DEWARP_STRENGTH\" : 1," + typeLine.group(4);
        String patchedArea = typeLine.replaceFirst(Matcher.quoteReplacement(replacement));
        return text.substring(0, areaStart) + patchedArea + text.substring(areaEnd);
    }

    private static String selectedViewConfigName(ClassLoader loader, int panoHeight)
            throws Exception {
        Object carConfig = invokeStatic(loader, "com.ts.avm.bydsdk.CarConfigData", "getInstance");
        Object epsType = invoke(carConfig, "getEPSType", new Class<?>[0]);
        String prefix = "C_EPS".equals(String.valueOf(epsType)) ? "CEPS_" : "";
        return prefix + "SViewConfig_" + panoHeight + ".json";
    }

    private static int countMatches(Matcher matcher) {
        int count = 0;
        while (matcher.find()) count++;
        return count;
    }

    private static void applyOrientation(Object api, boolean horizontal) throws Exception {
        ClassLoader loader = api.getClass().getClassLoader();
        Object controller = invokeStatic(loader,
                "com.ts.avm.bydsdk.AvmController", "getInstance");
        invoke(controller, "setScreenRotation", new Class<?>[]{int.class}, horizontal ? 1 : 0);
    }

    private static String orientationName(boolean horizontal) {
        return horizontal ? "horizontal=1" : "vertical=0";
    }

    static Object getStaticField(ClassLoader loader, String className, String field)
            throws Exception {
        Field value = Class.forName(className, true, loader).getDeclaredField(field);
        value.setAccessible(true);
        return value.get(null);
    }

    private static void setStaticField(
            ClassLoader loader, String className, String field, Object newValue) throws Exception {
        Field value = Class.forName(className, true, loader).getDeclaredField(field);
        value.setAccessible(true);
        value.set(null, newValue);
    }

    static Object invoke(Object target, String method, Class<?>[] types, Object... args)
            throws Exception {
        return target.getClass().getMethod(method, types).invoke(target, args);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int applyViewpoint(Object api, int viewpoint) throws Exception {
        ClassLoader loader = api.getClass().getClassLoader();
        Class<?> controllerType = Class.forName(
                "com.ts.avm.bydsdk.AvmController", true, loader);
        Class<?> viewType = Class.forName(
                "com.ts.avm.bydsdk.AvmController$vehicleModelView", true, loader);
        Object controller = controllerType.getMethod("getInstance").invoke(null);
        Object view = Enum.valueOf((Class) viewType, layoutName(viewpoint));
        Object result = controllerType.getMethod(
                "setLayout", viewType, boolean.class).invoke(controller, view, false);
        return ((Number) result).intValue();
    }

    static Object invokeStatic(ClassLoader loader, String className, String method)
            throws Exception {
        return invokeStatic(loader, className, method, new Class<?>[0]);
    }

    static Object invokeStatic(
            ClassLoader loader, String className, String method, Class<?>[] types, Object... args)
            throws Exception {
        return Class.forName(className, true, loader).getMethod(method, types).invoke(null, args);
    }

    static Throwable terminate(Object api) {
        if (api == null) return null;
        Throwable first = null;
        for (String method : new String[]{"freeDisplay", "terminate"}) {
            try {
                invoke(api, method, new Class<?>[0]);
            } catch (Throwable error) {
                StageException failure = new StageException(method, error);
                if (first == null) first = failure;
                else first.addSuppressed(failure);
            }
        }
        return first;
    }

    private static String cameraSdkStatus(ClassLoader loader) throws Exception {
        Object owner = invokeStatic(loader, "com.ts.avm.bydsdk.CameraSdkStatus", "getInstance");
        return String.valueOf(invoke(owner, "getStatus", new Class<?>[0]));
    }

    private static String awaitDisplayReady(ClassLoader loader) throws Exception {
        long deadline = System.nanoTime() + DISPLAY_READY_TIMEOUT_MS * 1_000_000L;
        String status;
        do {
            status = cameraSdkStatus(loader);
            if (isDisplayReadyStatus(status)) return status;
            Thread.sleep(DISPLAY_STATUS_POLL_MS);
        } while (System.nanoTime() < deadline);
        return status;
    }

    private static Surface awaitInputSurface(Object api) throws Exception {
        long deadline = System.nanoTime() + INPUT_SURFACE_READY_TIMEOUT_MS * 1_000_000L;
        Surface value = null;
        do {
            if (value == null) {
                value = (Surface) invoke(api, "getCameraSurface", new Class<?>[0]);
            }
            if (value != null && value.isValid()) return value;
            Thread.sleep(DISPLAY_STATUS_POLL_MS);
        } while (System.nanoTime() < deadline);
        return value;
    }

    static boolean isDisplayReadyStatus(String status) {
        return "Configured".equals(status) || "Started".equals(status);
    }

    private static Throwable root(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && (current instanceof InvocationTargetException
                || current instanceof ExceptionInInitializerError
                || current instanceof NoClassDefFoundError)) {
            current = current.getCause();
        }
        return current;
    }

    private static String summary(Throwable error) {
        Throwable root = root(error);
        String message = root.getMessage();
        return root.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    static final class StageException extends Exception {
        final String stage;

        StageException(String stage, Throwable cause) {
            super(summary(cause), cause);
            this.stage = stage;
        }
    }

    private static final class SdkConfig {
        final int resolution;
        final String resourcePath;
        final String parameterPath;
        final String panoResourcePath;
        final String commonPath;
        final int screenWidth;
        final int screenHeight;
        final String carBodyColor;
        final int cameraType;
        final String cameraDirections;
        final String cameraSupplier;

        SdkConfig(int resolution, String resourcePath, String parameterPath,
                String panoResourcePath, String commonPath, int screenWidth, int screenHeight,
                String carBodyColor, int cameraType, String cameraDirections,
                String cameraSupplier) {
            this.resolution = resolution;
            this.resourcePath = resourcePath;
            this.parameterPath = parameterPath;
            this.panoResourcePath = panoResourcePath;
            this.commonPath = commonPath;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.carBodyColor = carBodyColor;
            this.cameraType = cameraType;
            this.cameraDirections = cameraDirections;
            this.cameraSupplier = cameraSupplier;
        }

        String detail() {
            return "resolution=" + resolution
                    + ";resource=" + resourcePath
                    + ";parameters=" + parameterPath
                    + ";pano=" + panoResourcePath
                    + ";common=" + commonPath
                    + ";screen=" + screenWidth + "x" + screenHeight
                    + ";camera_type=" + cameraType
                    + ";supplier=" + cameraSupplier
                    + ";directions=" + cameraDirections;
        }
    }

    static final class Config {
        final int panoramaState;
        final int modelValue;
        final int panoWidth;
        final int panoHeight;
        final String carSeries;
        final String carType;
        final String subCarType;
        String intrinsic;
        LegacyStockAvm.Snapshot legacyPi;

        Config(
                int panoramaState,
                int modelValue,
                int panoWidth,
                int panoHeight,
                String carSeries,
                String carType,
                String subCarType) {
            this.panoramaState = panoramaState;
            this.modelValue = modelValue;
            this.panoWidth = panoWidth;
            this.panoHeight = panoHeight;
            this.carSeries = carSeries;
            this.carType = carType;
            this.subCarType = subCarType;
            validate();
        }

        boolean usesPiRenderer(ReverseSteeringModelConfig.RendererMarker marker) {
            if ("ok".equals(marker.status)) return "PI".equals(marker.renderer);
            return ("missing".equals(marker.status) || "denied".equals(marker.status))
                    && modelValue == 243 && "sa3ev".equals(carType) && "sa3ev".equals(subCarType);
        }

        ReverseSteeringModelConfig.RendererResolution stockRenderer(String sdk,
                ReverseSteeringModelConfig.RendererMarker marker) throws java.io.IOException {
            if (sdk != null) {
                if (!"TS".equals(sdk) && !"PI".equals(sdk) && !"BYD".equals(sdk))
                    throw new IllegalStateException("unsupported OEM renderer " + sdk + "; " + detail());
                return new ReverseSteeringModelConfig.RendererResolution(sdk, "oem_sdk", "unused", "");
            }
            if (usesLegacyTsRenderer()) return new ReverseSteeringModelConfig.RendererResolution(
                    "TS", "legacy_uked_286", "unused", "");
            if (marker != null && usesPiRenderer(marker)) return new ReverseSteeringModelConfig.RendererResolution(
                    "PI", "ok".equals(marker.status) ? "marker" : "oem_model_fallback", marker.status, marker.path);
            return ReverseSteeringModelConfig.resolveRenderer(marker, carType, subCarType,
                    carType + "/" + subCarType, modelValue);
        }

        boolean usesLegacyTsRenderer() {
            return modelValue == 286 && "uked".equals(carType) && "uked".equals(subCarType);
        }

        void writeToParcel(Parcel parcel) {
            parcel.writeInt(panoramaState);
            parcel.writeInt(modelValue);
            parcel.writeInt(panoWidth);
            parcel.writeInt(panoHeight);
            parcel.writeString(carSeries);
            parcel.writeString(carType);
            parcel.writeString(subCarType);
            parcel.writeString(intrinsic);
            parcel.writeInt(legacyPi == null ? 0 : 1);
            if (legacyPi != null) legacyPi.writeToParcel(parcel);
        }

        static Config readFromParcel(Parcel parcel) {
            Config config = new Config(parcel.readInt(), parcel.readInt(), parcel.readInt(),
                    parcel.readInt(), parcel.readString(), parcel.readString(),
                    parcel.readString());
            config.intrinsic = parcel.readString();
            int legacy = parcel.readInt();
            if (legacy != 0 && legacy != 1) throw new IllegalArgumentException("invalid PI snapshot marker");
            if (legacy == 1) config.legacyPi = LegacyStockAvm.Snapshot.readFromParcel(parcel, config.panoHeight);
            config.validate();
            return config;
        }

        void validate() {
            validatePanoramaState(panoramaState);
            if (modelValue < 0 || modelValue > 10_000) {
                throw new IllegalArgumentException("invalid model values");
            }
            if (panoWidth < 320 || panoWidth > 4096 || panoHeight < 240 || panoHeight > 2160) {
                throw new IllegalArgumentException("invalid pano dimensions");
            }
            if (!"denza".equals(carSeries) && !"dynasty".equals(carSeries)
                    && !"ocean".equals(carSeries) && !"F".equals(carSeries)
                    && !"legacy_pi".equals(carSeries) && !"legacy_apa".equals(carSeries)) {
                throw new IllegalArgumentException("unsupported car series: " + carSeries);
            }
            requireText("carType", carType);
            requireText("subCarType", subCarType);
            if (intrinsic != null && intrinsic.length() > 65_536)
                throw new IllegalArgumentException("intrinsic camera parameters too large");
            if (legacyPi != null) {
                if (!"legacy_pi".equals(carSeries) && !"legacy_apa".equals(carSeries))
                    throw new IllegalArgumentException("PI snapshot supplied for another renderer");
                legacyPi.validate();
                if (legacyPi.profile == null && panoHeight == 720)
                    throw new IllegalArgumentException("720p legacy PI snapshot missing camera profile");
                if (legacyPi.profile != null && (!"legacy_pi".equals(carSeries)
                        || !LegacyPiProfile.target(panoramaState, carType, subCarType)
                        || panoWidth != 1280 || panoHeight != legacyPi.profile.height))
                    throw new IllegalArgumentException("PI profile does not match model or dimensions");
            }
        }

        String detail() {
            return "panorama=" + panoramaState
                    + ";model=" + modelValue
                    + ";series=" + carSeries
                    + ";car=" + carType
                    + ";sub=" + subCarType
                    + ";pano=" + panoWidth + "x" + panoHeight
                    + (legacyPi == null || legacyPi.profile == null ? "" :
                    ";camera_type=" + legacyPi.profile.cameraType + ";parameter_type=" + legacyPi.profile.parameterType);
        }

        private static void requireText(String name, String value) {
            if (value == null || value.isEmpty() || value.length() > 64) {
                throw new IllegalArgumentException("invalid " + name);
            }
        }
    }
}
