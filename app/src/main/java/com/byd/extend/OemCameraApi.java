package com.byd.extend;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Process;
import dalvik.system.PathClassLoader;
import java.io.File;
import com.byd.extend.remote.CameraViewingDiagnostics;

/** Resolves the camera family once; native and permission failures never select another backend. */
final class OemCameraApi {
    private static final String STOCK = "com.byd.avc";
    private static ClassLoader loader;
    private static UnsupportedApi failure;
    private static String packageIdentity;
    private static android.os.Bundle appMetadata;
    private static boolean metadataApplied;

    static final class MetadataUnavailable extends Exception {
        MetadataUnavailable(String message, Throwable cause) { super(message, cause); }
    }

    static android.os.Bundle captureMetadata(Context context) throws UnsupportedApi {
        return captureMetadata(context, false);
    }

    static synchronized android.os.Bundle captureMetadata(Context context, boolean retry) throws UnsupportedApi {
        android.os.Bundle result = new android.os.Bundle();
        try {
            refresh(context);
            Class<?> info = load(context, "android.hardware.BmmCameraInfo");
            if (packageIdentity == null) return result; // Framework API keeps its existing discovery path.
            result.putString("package", installedIdentity(context));
            result.putBundle("ids", LegacyCameraMap.read(info));
        } catch (Exception error) {
            CameraViewingDiagnostics.failure("camera_map_app_read", "shared", error);
            // Initial attachment must still reach a host that can use the framework API.
            if (retry && error instanceof SecurityException) throw (SecurityException) error;
            if (retry && error instanceof UnsupportedApi) throw (UnsupportedApi) error;
            result.putString("error", CameraViewingDiagnostics.describe(error));
        }
        return result;
    }

    static synchronized boolean acceptMetadata(Context context, android.os.Bundle metadata) throws Exception {
        if (metadata == null || metadata.size() > 3) throw new IllegalArgumentException("invalid camera metadata");
        String identity = metadata.getString("package");
        if (identity != null && !identity.equals(installedIdentity(context)))
            throw new IllegalStateException("camera metadata belongs to a different AutoVideo package");
        android.os.Bundle ids = metadata.getBundle("ids");
        if (ids != null) LegacyCameraMap.validate(ids);
        String error = metadata.getString("error");
        if (error != null && error.length() > 32768) throw new IllegalArgumentException("camera metadata error too large");
        boolean changed = appMetadata == null || !java.util.Objects.equals(identity, appMetadata.getString("package"))
                || !java.util.Objects.equals(error, appMetadata.getString("error"))
                || !java.util.Objects.equals(ids == null ? null : LegacyCameraMap.validate(ids),
                        appMetadata.getBundle("ids") == null ? null : LegacyCameraMap.validate(appMetadata.getBundle("ids")));
        appMetadata = new android.os.Bundle(metadata);
        if (changed) metadataApplied = false;
        return changed;
    }

    static final class UnsupportedApi extends Exception {
        UnsupportedApi(String message, Throwable cause) { super(message, cause); }
    }

    static synchronized void invalidateFailure() {
        if (failure == null) return;
        loader = null;
        failure = null;
        packageIdentity = null;
        metadataApplied = false;
    }

    static String installedIdentity(Context context) throws Exception {
        try { return identity(context.getPackageManager().getPackageInfo(STOCK, 0)); }
        catch (android.content.pm.PackageManager.NameNotFoundException absent) { return "missing"; }
    }

    static synchronized void refresh(Context context) throws Exception {
        if (packageIdentity == null) return;
        String current;
        try { current = identity(context.getPackageManager().getPackageInfo(STOCK, 0)); }
        catch (android.content.pm.PackageManager.NameNotFoundException absent) { current = "missing"; }
        if (!current.equals(packageIdentity)) {
            loader = null;
            failure = null;
            packageIdentity = null;
            metadataApplied = false;
        }
    }

    static synchronized Class<?> load(Context context, String name) throws Exception {
        if (failure != null) throw failure;
        try {
            if (loader == null) resolve(context);
            Class<?> type = Class.forName(name, true, loader);
            if (Process.myUid() == 2000 && packageIdentity != null
                    && "android.hardware.BmmCameraInfo".equals(name) && !metadataApplied) {
                try {
                    if (appMetadata == null || !packageIdentity.equals(appMetadata.getString("package"))
                            || appMetadata.getString("error") != null || appMetadata.getBundle("ids") == null)
                        throw new IllegalStateException("App-owned camera metadata unavailable: "
                                + (appMetadata == null ? "not received" : appMetadata.getString("error", "map missing")));
                    installMetadata(type, appMetadata.getBundle("ids"));
                    metadataApplied = true;
                    CameraViewingDiagnostics.detail("camera_map_installed", "shared",
                            "uid=" + Process.myUid() + " package=" + packageIdentity
                                    + " ids=" + LegacyCameraMap.validate(appMetadata.getBundle("ids")));
                } catch (UnsupportedApi incompatible) { throw incompatible; }
                catch (Exception error) { throw new MetadataUnavailable("Legacy camera metadata not ready", error); }
            }
            return type;
        }
        catch (LinkageError linkage) {
            failure = new UnsupportedApi("Installed camera API cannot link " + name, linkage);
            CameraViewingDiagnostics.failure("camera_api_linkage", "shared", failure);
            throw failure;
        }
    }

    static void installMetadata(Class<?> info, android.os.Bundle ids) throws Exception {
        try { LegacyCameraMap.install(info, ids); }
        catch (NoSuchFieldException | NoSuchMethodException | IllegalAccessException
                | LegacyCameraMap.UnsupportedLayout | SecurityException error) {
            throw new UnsupportedApi("Cannot install the AutoVideo camera map", error);
        }
    }

    private static void resolve(Context context) throws Exception {
        ClassLoader framework = OemCameraApi.class.getClassLoader();
        try {
            verify(framework);
            loader = framework;
            CameraViewingDiagnostics.detail("camera_api_selected", "shared", "source=framework uid=" + Process.myUid());
            return;
        } catch (ClassNotFoundException | NoSuchMethodException unavailable) {
            try {
                PackageInfo pkg = context.getPackageManager().getPackageInfo(STOCK, 0);
                packageIdentity = identity(pkg);
                ApplicationInfo app = context.getPackageManager().getApplicationInfo(STOCK, 0);
                String code = app.sourceDir;
                if (app.splitSourceDirs != null) for (String split : app.splitSourceDirs)
                    code += File.pathSeparator + split;
                String nativePath = app.nativeLibraryDir + File.pathSeparator
                        + app.sourceDir + "!/lib/" + (Process.is64Bit() ? "arm64-v8a" : "armeabi-v7a") + File.pathSeparator
                        + (Process.is64Bit() ? "/system/lib64:/vendor/lib64" : "/system/lib:/vendor/lib");
                ClassLoader stock = new PathClassLoader(code, nativePath, framework);
                verify(stock);
                loader = stock;
                CameraViewingDiagnostics.detail("camera_api_selected", "shared",
                        "source=installed_autovideo package=" + packageIdentity + " apk=" + code
                                + " native=" + nativePath + " uid=" + Process.myUid());
            } catch (ClassNotFoundException | NoSuchMethodException
                    | android.content.pm.PackageManager.NameNotFoundException missing) {
                if (packageIdentity == null) packageIdentity = "missing";
                missing.addSuppressed(unavailable);
                failure = new UnsupportedApi("No compatible installed BMM camera API", missing);
                CameraViewingDiagnostics.failure("camera_api_resolution", "shared", failure);
                throw failure;
            }
        }
    }

    private static void verify(ClassLoader candidate) throws Exception {
        Class<?> info = Class.forName("android.hardware.BmmCameraInfo", false, candidate);
        info.getMethod("getCameraId", String.class);
        info.getMethod("getCameraNumbers");
        info.getMethod("getValidCameraTag");
        Class<?> camera = Class.forName("android.hardware.AVMCamera", false, candidate);
        Class<?> callback = Class.forName("android.hardware.AVMCamera$IEventCallback", false, candidate);
        camera.getMethod("open", int.class);
        camera.getMethod("setEventCallback", callback);
        camera.getMethod("addPreviewSurface", android.view.Surface.class, int.class);
        camera.getMethod("setPreviewSurface", android.view.Surface.class, int.class);
        camera.getMethod("rmPreviewSurface", android.view.Surface.class, int.class);
        camera.getMethod("startPreview");
        camera.getMethod("stopPreview");
        camera.getMethod("close");
    }

    private static String identity(PackageInfo pkg) {
        long version = android.os.Build.VERSION.SDK_INT >= 28 ? pkg.getLongVersionCode() : pkg.versionCode;
        return version + ":" + pkg.lastUpdateTime + ":" + pkg.applicationInfo.sourceDir;
    }
}
