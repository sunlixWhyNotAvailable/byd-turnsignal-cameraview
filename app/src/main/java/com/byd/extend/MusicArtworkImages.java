package com.byd.extend;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadata;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.UserHandle;
import com.byd.extend.artwork.MusicArtworkPolicy;
import com.byd.extend.remote.CameraViewingDiagnostics;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;

import static com.byd.extend.MotionMediaProvider.invoke;

/** Image work stays on the artwork broker, never the metadata/lighting handler. */
final class MusicArtworkImages {
    static final int SIDE = 480;
    private final Context context;
    private final BiConsumer<String, Throwable> errors;
    private boolean fontsReady;
    private String iconPackage;
    private int iconUid = -1;
    private Bitmap icon;
    boolean iconFallback;

    MusicArtworkImages(Context context, BiConsumer<String, Throwable> errors) {
        this.context = context; this.errors = errors;
    }

    Bitmap image(String packageName, MediaMetadata metadata, int sessionUid,
            boolean showArtwork, boolean showPlayerIcon) {
        Bitmap cover = showArtwork ? artwork(packageName, metadata, sessionUid) : null;
        iconFallback = cover == null;
        if (!showPlayerIcon) return cover;
        try {
            if (!fontsReady) { CameraShellMain.initializeSystemFontsForShell(); fontsReady = true; }
            if (!packageName.equals(iconPackage) || iconUid != sessionUid) {
                icon = null;
                Context playerContext = userContext(sessionUid);
                ApplicationInfo info = playerContext.getPackageManager().getApplicationInfo(packageName, 0);
                if (info.icon != 0) {
                    // BYD's icon decoration requires an Application context absent in the shell helper.
                    Drawable drawable = playerContext.getPackageManager().getResourcesForApplication(info)
                            .getDrawable(info.icon, null);
                    Bitmap rendered = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888);
                    drawable.setBounds(0, 0, SIDE, SIDE);
                    drawable.draw(new Canvas(rendered));
                    icon = rendered;
                }
                iconPackage = packageName;
                iconUid = sessionUid;
            }
        } catch (Throwable failure) {
            errors.accept("player_icon", failure);
        }
        if (!fontsReady || icon == null) return cover;
        try { return compose(cover, icon); }
        catch (Throwable failure) { errors.accept("compose_cover", failure); return cover; }
    }

    static Bitmap compose(Bitmap cover, Bitmap icon) {
        if (cover == null) return icon; // The player icon IS the cover; no duplicate badge.
        if (icon == null) return cover;
        Bitmap result = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(result);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        // Match OEM Stretch once, before adding a square badge (also for rectangular artwork).
        canvas.drawBitmap(cover, null, new Rect(0, 0, SIDE, SIDE), paint);
        int edge = SIDE - MusicArtworkPolicy.badgeInset(SIDE);
        int size = MusicArtworkPolicy.badgeSize(SIDE);
        canvas.drawBitmap(icon, null, new Rect(edge - size, edge - size, edge, edge), paint);
        return result;
    }

    Bitmap artwork(String packageName, MediaMetadata metadata, int sessionUid) {
        if (metadata == null) return null;
        for (String key : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART,
                MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            try { Bitmap bitmap = metadata.getBitmap(key); if (bitmap != null) return bitmap; }
            catch (Throwable failure) { errors.accept("artwork_" + key, failure); }
        }
        for (String key : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI}) {
            Uri uri = null;
            try {
                String value = metadata.getString(key);
                if (value == null || value.isEmpty()) continue;
                uri = Uri.parse(value);
                validateUri(uri);
                Context reader = userContext(sessionUid);
                ApplicationInfo player = reader.getPackageManager().getApplicationInfo(packageName, 0);
                if (player.uid != sessionUid) throw new SecurityException("MediaSession/package UID mismatch");
                ProviderInfo provider = reader.getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
                if (provider == null || provider.applicationInfo == null)
                    throw new IOException("Artwork provider unavailable");
                if (!UserHandle.getUserHandleForUid(provider.applicationInfo.uid).equals(UserHandle.getUserHandleForUid(sessionUid)))
                    throw new SecurityException("Artwork provider belongs to another Android user");
                // This deliberately excludes access based solely on general provider permissions.
                if (provider.applicationInfo.uid != sessionUid && reader.checkUriPermission(uri, -1, sessionUid,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
                    throw new SecurityException("Player has neither provider ownership nor explicit URI read grant");
                return readCover(uri, provider.applicationInfo.uid);
            } catch (Throwable failure) {
                // Some providers report only the cache path in FileNotFoundException.
                errors.accept("artwork_uri_" + key, new IOException("player=" + packageName
                        + " session_uid=" + sessionUid + " " + CameraViewingDiagnostics.describe(failure,
                        uri == null ? null : uri.toString(), uri == null ? null : uri.getPath(),
                        uri == null ? null : uri.getQuery())));
            }
        }
        return null;
    }

    // app_process has no registered application thread. Keep one external reference for both reads.
    private Bitmap readCover(Uri uri, int providerUid) throws Exception {
        ShellProviderCaller caller = new ShellProviderCaller(context);
        ProviderApi api = new ProviderApi(caller.type, caller.tagged);
        int user = providerUid / 100_000;
        if (api.release.getParameterCount() == 2 && user != android.os.Process.myUid() / 100_000)
            throw new SecurityException("Cannot release artwork provider for another user on this platform");
        Object manager = invoke(Class.forName("android.app.ActivityManager").getMethod("getService"), null);
        String authority = uri.getAuthority();
        IBinder token = new Binder();
        Object holder = api.acquire.getParameterCount() == 3
                ? invoke(api.acquire, manager, authority, user, token)
                : invoke(api.acquire, manager, authority, user, token, "byd-extend-artwork");
        if (holder == null) throw new IOException("getContentProviderExternal returned no artwork provider");
        try (AutoCloseable lease = () -> {
            if (api.release.getParameterCount() == 2) invoke(api.release, manager, authority, token);
            else invoke(api.release, manager, authority, token, user);
        }) {
            ProviderInfo info = (ProviderInfo) holder.getClass().getField("info").get(holder);
            if (info == null || info.applicationInfo == null || info.applicationInfo.uid != providerUid)
                throw new SecurityException("Artwork provider UID changed after validation");
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) throw new IOException("Artwork provider has no Binder");
            // Match ContentResolver.openInputStream for content URIs.
            Object[] args = ShellProviderCaller.arguments(caller.tagged, caller.value, uri, "*/*", null, null);
            return decodeCover(() -> (AssetFileDescriptor) invoke(api.open, provider, args));
        }
    }

    // Reopen for the second pass. A player may return a pipe or a slice of a larger file.
    static Bitmap decodeCover(Callable<AssetFileDescriptor> open) throws Exception {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        decodePass(open.call(), options);
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > SIDE * 2)
            options.inSampleSize *= 2;
        Bitmap decoded = decodePass(open.call(), options);
        if (decoded == null) throw new IOException("Local artwork decode returned null");
        return decoded;
    }

    private static Bitmap decodePass(AssetFileDescriptor asset, BitmapFactory.Options options) throws IOException {
        if (asset == null) throw new IOException("openTypedAssetFile returned no artwork asset");
        try (asset; InputStream input = asset.createInputStream()) {
            return BitmapFactory.decodeStream(input, null, options);
        }
    }

    static final class ProviderApi {
        final Method acquire, release, open;

        ProviderApi(Class<?> callerType, boolean tagged) throws ReflectiveOperationException {
            Class<?> manager = Class.forName("android.app.IActivityManager");
            Method get, remove;
            try {
                get = manager.getMethod("getContentProviderExternal", String.class, int.class,
                        IBinder.class, String.class);
            } catch (NoSuchMethodException legacy) {
                get = manager.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class);
            }
            try {
                remove = manager.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class);
            } catch (NoSuchMethodException legacy) {
                remove = manager.getMethod("removeContentProviderExternal", String.class, IBinder.class);
            }
            acquire = get;
            release = remove;
            open = ShellProviderCaller.method(Class.forName("android.content.IContentProvider"),
                    "openTypedAssetFile", callerType, tagged, Uri.class, String.class, Bundle.class,
                    Class.forName("android.os.ICancellationSignal"));
        }
    }

    static void validateUri(Uri uri) {
        if (!"content".equals(uri.getScheme())) throw new SecurityException("Artwork requires a content URI");
        String authority = uri.getAuthority();
        if (authority == null || authority.isEmpty() || authority.contains("@"))
            throw new SecurityException("Artwork requires an unqualified provider in the session's Android user");
    }

    private Context userContext(int uid) throws Exception {
        if (uid < 0) throw new SecurityException("MediaSession UID unavailable");
        UserHandle user = UserHandle.getUserHandleForUid(uid);
        if (user.equals(android.os.Process.myUserHandle())) return context;
        Method create;
        try {
            create = Context.class.getMethod("createContextAsUser", UserHandle.class, int.class);
        } catch (NoSuchMethodException legacy) {
            // Android 10 can scope the shell package to a user without changing the caller UID.
            return (Context) invoke(Context.class.getMethod("createPackageContextAsUser",
                    String.class, int.class, UserHandle.class), context, context.getPackageName(), 0, user);
        }
        return (Context) invoke(create, context, user, 0);
    }
}
