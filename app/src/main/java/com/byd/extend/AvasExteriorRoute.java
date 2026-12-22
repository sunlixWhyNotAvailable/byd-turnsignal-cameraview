package com.byd.extend;

import android.content.Context;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.IBinder;
import android.os.Parcel;

import org.json.JSONObject;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;

/** Fixed device-3 exterior route; no caller-selected vehicle operations. */
final class AvasExteriorRoute {
    private static final int NO_PRIMARY_DEVICE = -1;
    static final int EXTERIOR_DEVICE = 3;
    private static final int CHANNEL0_DEVICE = 1000;
    static final long ROUTE_SETTLE_MS = 50;
    private static final int POSITION_FID = 0xAA000282;
    private static final int NAV_STATE_DEVICE = 1002;
    private static final int NAV_MUTE_FID = 1108344867;
    private static final int NAV_SOURCE_FID = 1281359901;
    private static final int NAV_VOLUME_STATE_FID = 0x4FD00014;
    private static final String SDK = "android.hardware.bydauto.";
    private static final int[][] HAL = {{449, 14}, {433, 67}, {850, 4150}};

    private final Context context;
    private final AudioManager manager;
    private final Consumer<JSONObject> log;
    private IBinder autoservice;
    private boolean naviFocusResolved;
    private boolean naviFocusUnavailableLogged;
    private Method requestNaviFocus;
    private Method abandonNaviFocus;

    AvasExteriorRoute(Context context, Consumer<JSONObject> log) {
        this.context = context;
        this.log = log;
        manager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    }

    void naviFocus(boolean on) { naviFocus(on, null); }

    Exception naviFocus(boolean on, AvasAudioDiagnostics.Context diagnostics) {
        resolveNaviFocus(diagnostics);
        Method method = on ? requestNaviFocus : abandonNaviFocus;
        if (method == null) return null;
        try {
            Object result = method.invoke(manager);
            event(diagnostics, "avas_route_call", "class", manager.getClass().getName(),
                    "method", method.getName(), "args", "[]", "result", String.valueOf(result));
            return null;
        } catch (Exception failure) {
            unavailable(diagnostics, manager.getClass().getName() + "." + method.getName(), failure);
            return failure;
        }
    }

    void mute(int navStream, boolean on, AvasAudioDiagnostics.Context diagnostics) throws Exception {
        if (call(diagnostics, manager, "setStreamMute", navStream, on) == null) {
            throw new IllegalStateException("NAV mute operation unavailable");
        }
        event(diagnostics, "avas_mute_command", "muted", on);
    }

    void prepare(AudioFocusRequest focus, AvasAudioDiagnostics.Context diagnostics,
            AvasNavigationRecovery.Marker marker)
            throws Exception {
        acquirePrimary(marker, () -> write(EXTERIOR_DEVICE, POSITION_FID, 1, "prepare", diagnostics));
        Thread.sleep(ROUTE_SETTLE_MS);
        boolean optional = exteriorPath(true, diagnostics);
        naviFocus(true, diagnostics);
        // Continuous engine output shares the route without repeatedly taking exclusive focus.
        int focusResult = focus == null ? AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                : manager.requestAudioFocus(focus);
        event(diagnostics, "avas_focus_request", "result", focusResult, "phase", "post_route",
                "requested", focus != null);
        Thread.sleep(ROUTE_SETTLE_MS);
        // Command acceptance only; physical amplifier readiness is not observable here.
        event(diagnostics, "avas_route_ready", "primary", true,
                "optionalSdkAccepted", optional, "focus_result", focusResult,
                "accepted", true, "amplifier_ready", "unknown");
    }

    void logNavigationState(AvasAudioDiagnostics.Context diagnostics, String phase) {
        if (!DiagnosticLogPolicy.extended()) return;
        // The owner AudioFlinger reads this OEM value, not Android's stream index.
        // Read status matters: a failed GET must not be mistaken for physical mute.
        logNavigationState(diagnostics, phase, "NAV_VOLUME_STATE", NAV_VOLUME_STATE_FID);
        logNavigationState(diagnostics, phase, "NAV_MUTE", NAV_MUTE_FID);
        logNavigationState(diagnostics, phase, "NAV_SOURCE", NAV_SOURCE_FID);
    }

    private void logNavigationState(AvasAudioDiagnostics.Context diagnostics, String phase,
            String parameter, int fid) {
        long started = android.os.SystemClock.elapsedRealtime();
        int status = Integer.MIN_VALUE;
        int value = Integer.MIN_VALUE;
        String error = null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            IBinder service = service();
            data.writeInterfaceToken(service.getInterfaceDescriptor());
            data.writeInt(NAV_STATE_DEVICE);
            data.writeInt(fid);
            if (!service.transact(5, data, reply, 0)) {
                error = "transact_false";
            } else if (reply.dataAvail() < 8) {
                error = "short_reply:" + reply.dataAvail();
            } else {
                status = reply.readInt();
                value = reply.readInt();
            }
        } catch (Throwable failure) {
            error = failure.toString();
        } finally {
            data.recycle();
            reply.recycle();
        }
        long finished = android.os.SystemClock.elapsedRealtime();
        event(diagnostics, "avas_nav_state", "phase", phase, "parameter", parameter,
                "device", NAV_STATE_DEVICE,
                "fid", "0x" + Integer.toHexString(fid).toUpperCase(Locale.ROOT),
                "status", status, "value", value, "error", error,
                "value_valid", error == null && status >= 0,
                "read_started_ms", started, "read_finished_ms", finished,
                "read_duration_ms", finished - started);
    }

    static final int UNAVAILABLE = -10011;

    static final class Rejected extends IllegalStateException {
        final int status;
        boolean restored;

        Rejected(int status) {
            super("Exterior route rejected: device=3 fid=0xAA000282 status=" + status);
            this.status = status;
        }
    }

    static void acquirePrimary(AvasNavigationRecovery.Marker marker,
            AvasNavigationRecovery.Command command) throws Exception {
        // A missing reply must retain the recovery marker. Only a definite refusal releases it.
        marker.write(AvasShellSettings.EXTERIOR_DEVICE3_DIRTY);
        checkPrimaryStatus(marker, command.run());
    }

    static void checkPrimaryStatus(AvasNavigationRecovery.Marker marker, int status) throws Exception {
        if (status == Integer.MIN_VALUE)
            throw new IllegalStateException("Exterior route result uncertain: device=3 fid=0xAA000282 status=" + status);
        if (status < 0) {
            Rejected rejection = new Rejected(status);
            try { marker.write(AvasShellSettings.EXTERIOR_UNACQUIRED); }
            catch (Exception failure) { rejection.addSuppressed(failure); }
            throw rejection;
        }
    }

    static int writePrimary(AvasNavigationRecovery.Command command) throws Exception {
        boolean uncertain = false;
        int status = Integer.MIN_VALUE;
        // Retain the existing single retry of the identical fixed primary command.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                status = command.run();
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception missingReply) {
                status = Integer.MIN_VALUE;
            }
            if (status >= 0) return status;
            uncertain |= status == Integer.MIN_VALUE;
        }
        return uncertain ? Integer.MIN_VALUE : status;
    }

    private synchronized void resolveNaviFocus(AvasAudioDiagnostics.Context diagnostics) {
        if (naviFocusResolved) return;
        naviFocusResolved = true;
        requestNaviFocus = findMethod(manager, "requestAudioNaviFocus");
        abandonNaviFocus = findMethod(manager, "abandonAudioNaviFocus");
        if (requestNaviFocus == null || abandonNaviFocus == null) {
            requestNaviFocus = null;
            abandonNaviFocus = null;
            if (!naviFocusUnavailableLogged) {
                naviFocusUnavailableLogged = true;
                event(diagnostics, "avas_route_call_unavailable", "operation",
                        "AudioManager navigation focus", "error", "method absent");
            }
        }
    }

    private static Method findMethod(Object target, String name) {
        if (target == null) return null;
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Method method = type.getDeclaredMethod(name);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException | SecurityException ignored) {
            }
        }
        return null;
    }

    void release(AudioFocusRequest focus, AvasAudioDiagnostics.Context diagnostics, int dirty)
            throws Exception {
        Exception failure = null;
        boolean interrupted = false;
        int primaryDevice = releasePrimaryDevice(dirty);
        if (primaryDevice != NO_PRIMARY_DEVICE) {
            try {
                int status = dirty == AvasShellSettings.EXTERIOR_CHANNEL0_DIRTY
                        || dirty == AvasShellSettings.EXTERIOR_DEVICE3_DIRTY
                        ? writePrimary(() -> tryWrite(primaryDevice, POSITION_FID, 0,
                                "release", diagnostics))
                        : write(primaryDevice, POSITION_FID, 0, "release", diagnostics);
                if (status < 0) {
                    failure = new IllegalStateException("Exterior primary teardown failed: device="
                            + primaryDevice + " fid=0xAA000282 status=" + status);
                }
            } catch (Exception error) {
                failure = error;
            }
        }
        if (dirty != AvasShellSettings.EXTERIOR_UNACQUIRED) {
            interrupted |= sleep(180);
            exteriorPath(false, diagnostics);
            interrupted |= sleep(60);
        }
        Exception navFailure = naviFocus(false, diagnostics);
        // Cabin playback after a refusal requires a clean NAV release.
        if (dirty == AvasShellSettings.EXTERIOR_UNACQUIRED) failure = navFailure;
        try {
            if (focus != null) manager.abandonAudioFocusRequest(focus);
        } catch (Exception error) {
            if (failure == null) failure = error;
            else failure.addSuppressed(error);
        }
        if (dirty != AvasShellSettings.EXTERIOR_UNACQUIRED) {
            interrupted |= sleep(800);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
            InterruptedException error = new InterruptedException("Interrupted during exterior teardown");
            if (failure == null) failure = error;
            else failure.addSuppressed(error);
        }
        if (failure != null) throw failure;
    }

    static int releasePrimaryDevice(int dirty) {
        if (dirty == AvasShellSettings.EXTERIOR_DIRTY
                || dirty == AvasShellSettings.EXTERIOR_DEVICE3_DIRTY) return EXTERIOR_DEVICE;
        if (dirty == AvasShellSettings.EXTERIOR_CHANNEL0_DIRTY) return CHANNEL0_DEVICE;
        if (dirty == AvasShellSettings.EXTERIOR_UNACQUIRED
                || dirty == AvasShellSettings.EXTERIOR_SHARED) return NO_PRIMARY_DEVICE;
        throw new IllegalArgumentException("Invalid exterior route marker " + dirty);
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return false;
        } catch (InterruptedException ignored) {
            return true;
        }
    }

    private boolean exteriorPath(boolean on, AvasAudioDiagnostics.Context diagnostics) {
        int state = on ? 1 : 0;
        boolean confirmed = false;
        Object audio = device("audio.BYDAutoAudioDevice", diagnostics);
        for (int[] tuple : HAL) confirmed |= accepted(call(diagnostics, audio, "set", tuple[0], tuple[1], state));
        confirmed |= accepted(call(diagnostics, audio, "setChannel", on ? 2 : 1));
        Object special = device("special.BYDAutoSpecialDevice", diagnostics);
        for (int[] tuple : HAL) call(diagnostics, special, "postEvent", tuple[0], tuple[1], state, null);
        return confirmed;
    }

    private int tryWrite(int device, int fid, int value, String phase,
            AvasAudioDiagnostics.Context diagnostics) {
        try {
            return write(device, fid, value, phase, diagnostics);
        } catch (Exception failure) {
            event(diagnostics, "avas_route_write_error", "phase", phase, "device", device,
                    "fid", fid, "value", value, "error", stackTrace(failure));
            return Integer.MIN_VALUE;
        }
    }

    private int write(int device, int fid, int value, String phase,
            AvasAudioDiagnostics.Context diagnostics) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            IBinder service = service();
            data.writeInterfaceToken(service.getInterfaceDescriptor());
            data.writeInt(device);
            data.writeInt(fid);
            data.writeInt(value);
            if (!service.transact(6, data, reply, 0) || reply.dataAvail() < 4) {
                throw new IllegalStateException("Empty exterior route reply");
            }
            int status = reply.readInt();
            event(diagnostics, "avas_route_write", "phase", phase, "device", device,
                    "fid", "0x" + Integer.toHexString(fid).toUpperCase(Locale.ROOT),
                    "value", value, "status", status);
            return status;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private synchronized IBinder service() throws Exception {
        return autoservice = AvasAutoService.resolve(autoservice);
    }

    private Object device(String name, AvasAudioDiagnostics.Context diagnostics) {
        try {
            Class<?> type = Class.forName(SDK + name);
            try {
                return type.getMethod("getInstance", Context.class).invoke(null, context);
            } catch (NoSuchMethodException ignored) {
                return type.getMethod("getInstance").invoke(null);
            }
        } catch (Exception failure) {
            unavailable(diagnostics, name, failure);
            return null;
        }
    }

    private Object call(Object target, String method, Object... arguments) {
        return call(null, target, method, arguments);
    }

    private Object call(AvasAudioDiagnostics.Context diagnostics, Object target,
            String method, Object... arguments) {
        if (target == null) return null;
        try {
            Method found = null;
            for (Class<?> type = target.getClass(); type != null && found == null; type = type.getSuperclass()) {
                for (Method candidate : type.getDeclaredMethods()) {
                    if (candidate.getName().equals(method) && matches(candidate.getParameterTypes(), arguments)) {
                        found = candidate;
                        break;
                    }
                }
            }
            if (found == null) throw new NoSuchMethodException(method);
            found.setAccessible(true);
            Object result = found.invoke(target, arguments);
            if (DiagnosticLogPolicy.extended())
                event(diagnostics, "avas_route_call", "class", target.getClass().getName(), "method", method,
                        "args", Arrays.toString(arguments), "result", String.valueOf(result));
            return found.getReturnType() == void.class ? Boolean.TRUE : result;
        } catch (Exception failure) {
            unavailable(diagnostics, target.getClass().getName() + "." + method, failure);
            return null;
        }
    }

    private static boolean matches(Class<?>[] parameters, Object[] arguments) {
        if (parameters.length != arguments.length) return false;
        for (int i = 0; i < parameters.length; i++) {
            if (arguments[i] == null) continue;
            if (parameters[i] == int.class && arguments[i] instanceof Integer) continue;
            if (parameters[i] == boolean.class && arguments[i] instanceof Boolean) continue;
            if (!parameters[i].isInstance(arguments[i])) return false;
        }
        return true;
    }

    private static boolean accepted(Object value) {
        return value instanceof Number ? ((Number) value).intValue() >= 0 : Boolean.TRUE.equals(value);
    }

    private void unavailable(String operation, Exception failure) {
        unavailable(null, operation, failure);
    }

    private void unavailable(AvasAudioDiagnostics.Context diagnostics, String operation,
            Exception failure) {
        Throwable cause = failure instanceof InvocationTargetException && failure.getCause() != null
                ? failure.getCause() : failure;
        event(diagnostics, "avas_route_call_unavailable", "operation", operation,
                "error", String.valueOf(cause), "exception_class", cause.getClass().getName(),
                "exception_message", String.valueOf(cause.getMessage()),
                "stack_trace", stackTrace(failure));
    }

    private static String stackTrace(Throwable failure) {
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

    private void event(String kind, Object... fields) {
        event((AvasAudioDiagnostics.Context) null, kind, fields);
    }

    private void event(AvasAudioDiagnostics.Context diagnostics, String kind, Object... fields) {
        if (diagnostics != null) diagnostics.record(android.os.SystemClock.elapsedRealtime(), kind, fields);
        if (!DiagnosticLogPolicy.shouldProduce(kind)) return;
        if (log == null) return;
        try {
            JSONObject event = new JSONObject().put("kind", kind);
            if (diagnostics != null) {
                event.put("request", diagnostics.requestId).put("profile", diagnostics.profile)
                        .put("source", diagnostics.source).put("helper_pid", diagnostics.helperPid)
                        .put("accepted_t_ms", diagnostics.acceptedMs)
                        .put("enqueued_t_ms", diagnostics.enqueuedMs);
            }
            for (int i = 0; i + 1 < fields.length; i += 2) event.put(String.valueOf(fields[i]), fields[i + 1]);
            log.accept(event);
        } catch (Throwable ignored) {
        }
    }
}
