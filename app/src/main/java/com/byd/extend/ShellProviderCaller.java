package com.byd.extend;

import android.content.Context;
import android.os.Process;

/** Select the platform's provider ABI without retrying an operation after an access denial. */
final class ShellProviderCaller {
    private static final java.util.concurrent.atomic.AtomicBoolean reported = new java.util.concurrent.atomic.AtomicBoolean();
    final Class<?> type;
    final Object value;
    final boolean legacy;
    final boolean tagged;

    ShellProviderCaller(Context context) throws Exception {
        if (Process.myUid() != 2000 || !"com.android.shell".equals(context.getPackageName()))
            throw new SecurityException("provider client requires real shell identity");
        Class<?> selected;
        try { selected = Class.forName("android.content.AttributionSource"); }
        catch (ClassNotFoundException absent) { selected = String.class; }
        type = selected;
        tagged = hasAttributionTag(type);
        legacy = type == String.class && !tagged;
        value = type == String.class ? context.getPackageName()
                : MotionMediaProvider.invoke(Context.class.getMethod("getAttributionSource"), context);
        if (value == null) throw new SecurityException("shell provider attribution unavailable");
        if (type != String.class && (Integer) MotionMediaProvider.invoke(type.getMethod("getUid"), value) != Process.myUid())
            throw new SecurityException("provider attribution UID does not match shell process");
        if (reported.compareAndSet(false, true))
            com.byd.extend.remote.CameraViewingDiagnostics.detail("shell_provider_api", "shared",
                    "caller_type=" + type.getName() + (tagged ? "+attributionTag" : "") + " uid=" + Process.myUid()
                            + " pid=" + Process.myPid() + " user=" + (Process.myUid() / 100000)
                            + " package=" + context.getPackageName());
    }

    static boolean hasAttributionTag(Class<?> callerType) throws ClassNotFoundException {
        if (callerType != String.class) return false;
        try {
            Class.forName("android.content.IContentProvider").getMethod("query", String.class,
                    String.class, android.net.Uri.class, String[].class, android.os.Bundle.class,
                    Class.forName("android.os.ICancellationSignal"));
            return true;
        } catch (NoSuchMethodException absent) { return false; }
    }

    java.lang.reflect.Method method(Class<?> provider, String name, Class<?>... body)
            throws NoSuchMethodException {
        return method(provider, name, type, tagged, body);
    }

    static java.lang.reflect.Method method(Class<?> provider, String name, Class<?> type,
            boolean tagged, Class<?>... body) throws NoSuchMethodException {
        int offset = tagged ? 2 : 1;
        Class<?>[] parameters = new Class<?>[body.length + offset];
        parameters[0] = type;
        if (tagged) parameters[1] = String.class;
        System.arraycopy(body, 0, parameters, offset, body.length);
        return provider.getMethod(name, parameters);
    }

    static Object[] arguments(boolean tagged, Object... values) {
        if (!tagged) return values;
        Object[] result = new Object[values.length + 1];
        result[0] = values[0]; // The shell Context has no custom attribution tag.
        System.arraycopy(values, 1, result, 2, values.length - 1);
        return result;
    }
}
