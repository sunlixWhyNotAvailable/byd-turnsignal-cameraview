package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import androidx.core.util.AtomicFile;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.BiConsumer;

final class LocalAdbClient {
    enum PromptMode { AUTO_ONCE, FORCE, NEVER }

    static final long AUTHORIZED_CACHE_TTL_MS = 30_000L;

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 5555;
    private static final int CONNECT_TIMEOUT_MS = 3_000;
    private static final int READ_TIMEOUT_MS = 5_000;
    private static final int AUTH_TIMEOUT_MS = 60_000;
    static final int EXPORT_READ_TIMEOUT_MS = 30_000;
    static final long NO_CANCELLATION = Long.MIN_VALUE;
    private static final String PREFS = "local_adb";
    // Old auto_prompt_key preferences are intentionally ignored: sending is not authorization.
    static final AdbAuthorizationSession AUTHORIZATION = new AdbAuthorizationSession();
    // One reader per transport. Foreground RSA closes sockets without acquiring this lock.
    private static final AdbCommandGate SHORT_COMMANDS = new AdbCommandGate();
    private static volatile OpenResult sharedConnection;
    private static final AtomicLong TRANSPORT_IDS = new AtomicLong();
    private static final AtomicLong COMMAND_IDS = new AtomicLong();
    private static long openedTransports, completedCommands, reusedCommands;
    private static AsyncServiceLog transportLog;
    private static final Object KEY_LOCK = new Object();
    private static final BouncyCastleProvider RSA_KEY_PROVIDER = new BouncyCastleProvider();
    // Guarded by KEY_LOCK. This proves only that the two files match, never ADB authorization.
    private static byte[] verifiedPairDigest;
    private static final Object AUTHORIZATION_LOCK = new Object();
    private static final Object ACCESS_STATE_LOCK = new Object();
    private static final String AUTHORIZED_KEY = "authorized_key";
    private static final String ACCESS_STATUS_KEY = "access_status";
    private static final String ACCESS_STATUS_FINGERPRINT_KEY = "access_status_fingerprint";
    private static final byte[] SHA1_DIGEST_INFO = new byte[]{
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };
    private static final Object PENDING_LOCK = new Object();
    private static Socket pendingAuthorization;
    private static long cancellationGeneration;
    private static long nextAccessOperationGeneration;
    private static long latestAccessUpdateGeneration;
    private static final AccessCache ACCESS_CACHE = new AccessCache();
    private static volatile AccessState currentAccessState = AccessState.unknown();
    private static volatile long accessStateVersion;
    private static volatile AccessStateListener accessStateListener;
    private static final CopyOnWriteArraySet<AccessStateListener> ACCESS_STATE_LISTENERS =
            new CopyOnWriteArraySet<>();

    private LocalAdbClient() {}

    static final class AccessState {
        enum Status { UNKNOWN, OK, ERROR }

        final Status status;
        final String fingerprint;

        AccessState(Status status, String fingerprint) {
            this.status = status == null ? Status.UNKNOWN : status;
            this.fingerprint = fingerprint == null ? "" : fingerprint;
        }

        static AccessState unknown() {
            return new AccessState(Status.UNKNOWN, "");
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof AccessState)) return false;
            AccessState state = (AccessState) other;
            return status == state.status && fingerprint.equals(state.fingerprint);
        }

        @Override
        public int hashCode() {
            return Objects.hash(status, fingerprint);
        }
    }

    interface AccessStateListener {
        void onAccessStateChanged(AccessState state);
    }

    static void setAccessStateListener(AccessStateListener listener) {
        accessStateListener = listener;
    }

    static void clearAccessStateListener(AccessStateListener listener) {
        if (accessStateListener == listener) accessStateListener = null;
    }

    static void addAccessStateListener(AccessStateListener listener) {
        if (listener != null) ACCESS_STATE_LISTENERS.add(listener);
    }

    static void removeAccessStateListener(AccessStateListener listener) {
        if (listener != null) ACCESS_STATE_LISTENERS.remove(listener);
    }

    static AccessState readAccessState(Context context) {
        if (context == null) return AccessState.unknown();
        synchronized (ACCESS_STATE_LOCK) {
            SharedPreferences preferences = prefs(applicationContext(context));
            AccessState state = decodeAccessState(
                    preferences.getString(ACCESS_STATUS_KEY, ""),
                    preferences.getString(ACCESS_STATUS_FINGERPRINT_KEY, ""));
            currentAccessState = state;
            return state;
        }
    }

    static Result authorize(
            Context context, PromptMode mode, BiConsumer<String, Object[]> eventSink) {
        return authorize(context, mode, cancellationToken(), eventSink);
    }

    static Result authorize(
            Context context,
            PromptMode mode,
            long cancellationToken,
            BiConsumer<String, Object[]> eventSink) {
        try (AdbAuthorizationSession.Attempt attempt = mode == PromptMode.NEVER
                ? null : AUTHORIZATION.begin()) {
            return authorizeInSession(context, mode, cancellationToken, eventSink);
        }
    }

    private static Result authorizeInSession(Context context, PromptMode mode,
            long cancellationToken, BiConsumer<String, Object[]> eventSink) {
        Context applicationContext = applicationContext(context);
        long stateVersion = accessStateVersion();
        Result result;
        if (mode == PromptMode.NEVER) {
            long operationGeneration = beginAccessOperation();
            result = authorizeOperation(applicationContext, mode, cancellationToken,
                    operationGeneration, eventSink);
        } else {
            synchronized (AUTHORIZATION_LOCK) {
                long operationGeneration = beginAccessOperation();
                result = authorizeOperation(applicationContext, mode, cancellationToken,
                        operationGeneration, eventSink);
            }
        }
        notifyAccessStateChanged(stateVersion);
        return result;
    }

    private static Result authorizeOperation(Context context, PromptMode mode,
            long cancellationToken, long operationGeneration,
            BiConsumer<String, Object[]> eventSink) {
        if (!isCancellationTokenCurrent(cancellationToken)) return Result.superseded();
        String fingerprint = currentFingerprint(context, eventSink);
        invalidateCacheForIdentity(context, fingerprint, operationGeneration);
        boolean authorized;
        synchronized (ACCESS_STATE_LOCK) {
            authorized = ACCESS_CACHE.isValid(fingerprint, mode);
        }
        if (authorized) return Result.ok("", 0, fingerprint, false);
        if (mode == PromptMode.NEVER) {
            // Cache expiry need not reconnect; a retained socket alone is not fresh proof.
            return executeAuthorized(context, "echo BYD_EXTEND_ADB_CHECK", cancellationToken, eventSink)
                    .withOutput("");
        }
        return connectOnly(context, mode, cancellationToken, operationGeneration, eventSink);
    }

    static Result executeAuthorized(
            Context context, String fixedCommand, BiConsumer<String, Object[]> eventSink) {
        return executeAuthorized(context, fixedCommand, NO_CANCELLATION, eventSink);
    }

    static Result executeAuthorized(
            Context context,
            String fixedCommand,
            long cancellationToken,
            BiConsumer<String, Object[]> eventSink) {
        return executeAuthorized(context, fixedCommand, cancellationToken, null, eventSink);
    }

    static Result executeRecoveryProof(Context context, String fixedCommand,
            AdbAuthorizationSession.RecoveryOperation recovery,
            BiConsumer<String, Object[]> eventSink) {
        return executeAuthorized(context, fixedCommand, NO_CANCELLATION, recovery, eventSink);
    }

    static Result executeRecoveryProof(Context context, String fixedCommand,
            AdbAuthorizationSession.RecoveryOperation recovery, String requiredMarker,
            BiConsumer<String, Object[]> eventSink) {
        return executeShort(context, fixedCommand, NO_CANCELLATION, recoveryCancellation(recovery),
                null, Long.MAX_VALUE, READ_TIMEOUT_MS, requiredMarker, eventSink);
    }

    private static Result executeAuthorized(Context context, String fixedCommand,
            long cancellationToken, AdbAuthorizationSession.RecoveryOperation recovery,
            BiConsumer<String, Object[]> eventSink) {
        return executeShort(context, fixedCommand, cancellationToken, recoveryCancellation(recovery),
                null, Long.MAX_VALUE, READ_TIMEOUT_MS, null, eventSink);
    }

    private static Result executeShort(Context context, String command, long cancellationToken,
            OperationCancellation cancellation, ByteArrayOutputStream textOutput, long maxBytes,
            int readTimeoutMs, String requiredMarker, BiConsumer<String, Object[]> sink) {
        boolean requireNewConnection = requiredMarker != null;
        Context app = applicationContext(context);
        long stateVersion = accessStateVersion(), operationGeneration = beginAccessOperation();
        long started = elapsedRealtime(), acquired = started, connected = started;
        long commandId = COMMAND_IDS.incrementAndGet(), transportId = 0;
        boolean reusable = false, reused = false;
        Connection connection = null;
        String identity = "unavailable";
        Result result;
        List<AdbEvent> events = new ArrayList<>();
        BiConsumer<String, Object[]> deferred = (kind, fields) -> events.add(new AdbEvent(kind, fields));
        AdbCommandScope scope = new AdbCommandScope(cancellation);
        AdbCommandGate.Ticket admission = null;
        try {
            admission = SHORT_COMMANDS.enter(AUTHORIZATION);
            acquired = elapsedRealtime();
            connected = acquired;
            checkCommandAdmission(cancellationToken, scope, admission);
            // A queued command starts after the preceding command's proof, not before it.
            operationGeneration = beginAccessOperation();
            identity = currentFingerprint(app, deferred);
            invalidateCacheForIdentity(app, identity, operationGeneration);
            if (sharedConnection != null && (requireNewConnection
                    || !identity.equals(sharedConnection.fingerprint) || "unavailable".equals(identity)
                    || sharedConnection.connection.socket.isClosed()
                    || sharedConnection.connection.authorizationPreempted())) {
                discardShared(requireNewConnection ? "fresh_port_proof"
                        : sharedConnection.connection.authorizationPreempted() ? "foreground_authorization"
                        : !identity.equals(sharedConnection.fingerprint) || "unavailable".equals(identity)
                            ? "identity_changed" : "local_socket_closed", deferred);
            }
            OpenResult open = sharedConnection;
            if (open == null) {
                open = Connection.open(app, PromptMode.NEVER, cancellationToken,
                        operationGeneration, deferred, scope, requireNewConnection);
                if (open.connection != null) {
                    sharedConnection = open;
                    openedTransports++;
                    deferred.accept("adb_short_transport_opened", new Object[]{
                            "transport_id", open.connection.id, "endpoint", endpointForTest()});
                }
            } else {
                reused = true;
                scope.registerActiveConnection(open.connection.socket);
            }
            connected = elapsedRealtime();
            connection = open.connection;
            if (connection == null) {
                result = Result.authorizationRequired(open.authorizationError, open.publicKeySent, open.fingerprint);
            } else {
                transportId = connection.id;
                identity = open.fingerprint;
                operationGeneration = beginAccessOperation();
                checkCommandAdmission(cancellationToken, scope, admission);
                if (connection.authorizationPreempted()) throw new AuthorizationSupersededException();
                connection.setReadTimeout(readTimeoutMs);
                int exitCode;
                String output;
                if (textOutput == null) {
                    ShellResult shell = connection.shell(command);
                    exitCode = shell.exitCode;
                    output = shell.output;
                } else {
                    StreamShellResult shell = connection.shellTo(command, textOutput, maxBytes, scope);
                    exitCode = shell.exitCode;
                    output = new String(textOutput.toByteArray(), StandardCharsets.UTF_8);
                }
                checkCommandAdmission(cancellationToken, scope, admission);
                if (connection.authorizationPreempted()) throw new AuthorizationSupersededException();
                reusable = exitCode >= 0;
                boolean markerMissing = requireNewConnection && exitCode == 0 && !output.contains(requiredMarker);
                if (requireNewConnection && (exitCode != 0 || markerMissing)) {
                    reusable = false;
                    recordAccessError(app, identity, operationGeneration);
                } else if (reusable) {
                    if (requireNewConnection) recordAccessSuccess(app, identity);
                    else recordCommandSuccess(app, identity);
                    completedCommands++;
                    if (reused) reusedCommands++;
                }
                result = markerMissing ? Result.failed("proof_marker_missing", output, exitCode, identity)
                        : exitCode == 0 ? Result.ok(output, exitCode, identity, false)
                        : Result.failed("shell_exit_" + exitCode, output, exitCode, identity);
                if (!result.ok) deferred.accept("local_adb_command_failed", new Object[]{
                        "operation", "short_command", "command_id", commandId,
                        "transport_id", transportId, "exit_code", exitCode,
                        "reason", markerMissing ? result.error
                                : exitCode < 0 ? "exit_marker_missing_or_invalid" : "shell_exit",
                        "output", AdbRecoveryDiagnostics.safeText(output)});
            }
        } catch (Throwable error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            boolean preempted = error instanceof AuthorizationSupersededException
                    || !isCancellationTokenCurrent(cancellationToken) || AUTHORIZATION.pending()
                    || admission != null && admission.cancelled()
                    || connection != null && connection.authorizationPreempted();
            boolean cancelled = scope.isCancellationRequested() || error instanceof InterruptedException;
            AdbRecoveryDiagnostics.failure(deferred,
                    preempted || cancelled ? "local_adb_command_cancelled" : "local_adb_command_failed",
                    "short_command", error, "command_id", commandId, "transport_id", transportId,
                    "reason", preempted ? "foreground_authorization" : cancelled ? "operation_cancelled" : "io_or_protocol");
            if (preempted) result = Result.superseded().withCause(error);
            else if (cancelled) result = Result.cancelled().withCause(error);
            else {
                result = error instanceof TransportUnavailableException
                        ? Result.transportUnavailable(summary(error))
                        : error instanceof SocketTimeoutException && connection != null
                            ? Result.commandReadTimeout(summary(error), identity)
                            : Result.failed(error instanceof TooLargeException ? "too_large" : summary(error), "", -1, identity);
                result = result.withCause(error);
                if (shouldInvalidateAccess(error, false)) recordAccessError(app, identity, operationGeneration);
            }
        } finally {
            // Retire this cancellation capability before another command can borrow the socket.
            try {
                scope.close();
                if (admission != null) {
                    if (connection != null) connection.detachOperation();
                    if (!reusable && connection != null && sharedConnection != null
                            && sharedConnection.connection == connection) discardShared("command_incomplete", deferred);
                    else if (reusable && GuardRecovery.isUserShutdownActive(app))
                        discardShared("explicit_shutdown", deferred);
                    if (DiagnosticLogPolicy.extended()) deferred.accept("adb_short_command_metrics", new Object[]{
                            "command_id", commandId, "transport_id", transportId, "reused", reused,
                            "wait_ms", acquired - started, "connect_ms", connected - acquired,
                            "execute_ms", elapsedRealtime() - connected, "commands", completedCommands,
                            "transports", openedTransports, "reused_commands", reusedCommands});
                }
            } finally {
                if (admission != null) admission.close();
            }
        }
        if (scope.closeFailure() != null) AdbRecoveryDiagnostics.failure(deferred,
                "adb_short_cleanup_failed", "cancel_command_socket", scope.closeFailure(),
                "command_id", commandId, "transport_id", transportId, "secondary", true);
        if (textOutput != null) result = result.withOutput(new String(textOutput.toByteArray(), StandardCharsets.UTF_8));
        publishTransportEvents(app, events, sink);
        notifyAccessStateChanged(stateVersion);
        return result;
    }

    private static void checkCommandAdmission(long generation, AdbCommandScope scope,
            AdbCommandGate.Ticket admission) throws IOException {
        if (!isCancellationTokenCurrent(generation) || AUTHORIZATION.pending() || admission.cancelled())
            throw new AuthorizationSupersededException();
        if (scope.isCancellationRequested()) throw new OperationCancelledException();
    }

    // Must own a SHORT_COMMANDS ticket; no callbacks or file I/O while holding it.
    private static void discardShared(String reason, BiConsumer<String, Object[]> events) {
        OpenResult old = sharedConnection;
        sharedConnection = null;
        if (old == null) return;
        IOException cleanup = old.connection.close();
        if (cleanup != null) AdbRecoveryDiagnostics.failure(events, "adb_short_cleanup_failed",
                "close_transport", cleanup, "transport_id", old.connection.id, "secondary", true);
        events.accept("adb_short_transport_closed", new Object[]{"transport_id", old.connection.id, "reason", reason});
    }

    static void closeShortTransport(Context context, String reason) {
        List<AdbEvent> events = new ArrayList<>();
        SHORT_COMMANDS.exclusively(() -> discardShared(reason, (kind, fields) -> events.add(new AdbEvent(kind, fields))));
        publishTransportEvents(applicationContext(context), events, null);
    }

    static void flushTransportLog(Runnable finished) {
        AsyncServiceLog log;
        synchronized (LocalAdbClient.class) { log = transportLog; }
        if (log == null) finished.run();
        else log.flush(finished);
    }

    private static final class AdbEvent {
        final String kind;
        final Object[] fields;
        AdbEvent(String kind, Object[] fields) { this.kind = kind; this.fields = fields; }
    }

    private static void publishTransportEvents(Context context, List<AdbEvent> events,
            BiConsumer<String, Object[]> sink) {
        for (AdbEvent event : events) {
            if (event.kind.startsWith("adb_short_") || event.kind.startsWith("local_adb_")) {
                AsyncServiceLog log;
                synchronized (LocalAdbClient.class) {
                    if (transportLog == null) {
                        File base = context.getExternalFilesDir(null);
                        if (base == null) base = context.getFilesDir();
                        File directory = new File(base, "captures");
                        if (!directory.isDirectory() && !directory.mkdirs()) directory = context.getFilesDir();
                        File file = new File(directory, "helper-service-adb-transport-"
                                + LogTime.fileStamp(System.currentTimeMillis()) + ".jsonl");
                        transportLog = new AsyncServiceLog(() -> file, 0L);
                    }
                    log = transportLog;
                }
                log.appendEvent(new DiagnosticEvent("local_adb", event.kind,
                        "local_adb_stage".equals(event.kind)
                                ? AdbRecoveryDiagnostics.transportFields(event.kind, event.fields) : event.fields));
            }
            if (sink != null) {
                try { sink.accept(event.kind, event.fields); }
                catch (RuntimeException diagnosticError) {
                    android.util.Log.e("LocalAdbClient", "ADB event observer failed", diagnosticError);
                }
            }
        }
    }

    /** Executes a fixed shell command while streaming raw stdout without UTF-8 buffering. */
    static Result executeAuthorizedStreaming(
            Context context,
            String fixedCommand,
            OutputStream output,
            long maxBytes,
            BiConsumer<String, Object[]> eventSink) {
        return executeAuthorizedStreaming(context, fixedCommand, output, maxBytes,
                READ_TIMEOUT_MS, null, eventSink);
    }

    /** Executes a bounded stream with operation-local cancellation and read timeout. */
    static Result executeAuthorizedStreaming(
            Context context,
            String fixedCommand,
            OutputStream output,
            long maxBytes,
            int readTimeoutMs,
            OperationCancellation cancellation,
            BiConsumer<String, Object[]> eventSink) {
        if (output == null) return Result.failed("output_required", "", -1, "unavailable");
        if (maxBytes < 0) return Result.failed("invalid_stream_limit", "", -1, "unavailable");
        if (readTimeoutMs <= 0) {
            return Result.failed("invalid_read_timeout", "", -1, "unavailable");
        }
        Context applicationContext = applicationContext(context);
        long stateVersion = accessStateVersion();
        long operationGeneration = beginAccessOperation();
        Result result;
        Connection connection = null;
        String operationFingerprint = "";
        try {
            OpenResult open = Connection.open(
                    applicationContext, PromptMode.NEVER,
                    NO_CANCELLATION, operationGeneration,
                    eventSink, cancellation, false);
            operationFingerprint = open.fingerprint;
            if (open.connection == null) {
                result = Result.authorizationRequired(
                        open.authorizationError, open.publicKeySent, open.fingerprint);
            } else {
                connection = open.connection;
                if (connection.authorizationPreempted()) {
                    result = Result.superseded();
                } else if (cancellation != null && cancellation.isCancellationRequested()) {
                    result = Result.cancelled();
                } else {
                    // Connection.open keeps its handshake timeout unchanged. Export-only streams
                    // switch to their longer inactivity timeout after CNXN is received.
                    connection.setReadTimeout(readTimeoutMs);
                    StreamShellResult shell = connection.shellTo(
                            fixedCommand, output, maxBytes, cancellation);
                    result = connection.authorizationPreempted() ? Result.superseded() : shell.exitCode == 0
                            ? Result.ok("", shell.exitCode, open.fingerprint, false)
                            : Result.failed("shell_exit_" + shell.exitCode, "",
                                    shell.exitCode, open.fingerprint);
                }
            }
        } catch (TooLargeException tooLarge) {
            result = Result.failed("too_large", "", -1, "unavailable").withCause(tooLarge);
        } catch (OutputSinkException sinkError) {
            result = Result.failed(summary(sinkError), "", -1,
                    operationFingerprint.isEmpty() ? "unavailable" : operationFingerprint).withCause(sinkError);
        } catch (AuthorizationSupersededException superseded) {
            result = Result.superseded().withCause(superseded);
        } catch (Throwable error) {
            if (connection != null && connection.authorizationPreempted()) {
                result = Result.superseded();
            } else if (cancellation != null && cancellation.isCancellationRequested()) {
                result = Result.cancelled();
            } else {
                result = Result.failed(summary(error), "", -1, "unavailable").withCause(error);
            }
        } finally {
            if (connection != null) connection.close();
        }
        notifyAccessStateChanged(stateVersion);
        return result;
    }

    static Result executeAuthorizedText(
            Context context,
            String fixedCommand,
            long maxBytes,
            BiConsumer<String, Object[]> eventSink) {
        return executeAuthorizedText(context, fixedCommand, maxBytes,
                READ_TIMEOUT_MS, null, eventSink);
    }

    static Result executeAuthorizedText(
            Context context,
            String fixedCommand,
            long maxBytes,
            int readTimeoutMs,
            OperationCancellation cancellation,
            BiConsumer<String, Object[]> eventSink) {
        if (maxBytes < 0) return Result.failed("invalid_stream_limit", "", -1, "unavailable");
        if (readTimeoutMs <= 0) return Result.failed("invalid_read_timeout", "", -1, "unavailable");
        return executeShort(context, fixedCommand, NO_CANCELLATION, cancellation,
                new ByteArrayOutputStream(), maxBytes, readTimeoutMs, null, eventSink);
    }

    static Result executeDedicatedText(Context context, String command, long maxBytes,
            int readTimeoutMs, OperationCancellation cancellation, BiConsumer<String, Object[]> eventSink) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        return executeAuthorizedStreaming(context, command, output, maxBytes, readTimeoutMs,
                cancellation, eventSink).withOutput(new String(output.toByteArray(), StandardCharsets.UTF_8));
    }

    private static Result connectOnly(
            Context context,
            PromptMode mode,
            long cancellationToken,
            long operationGeneration,
            BiConsumer<String, Object[]> eventSink) {
        Connection connection = null;
        try {
            OpenResult open = Connection.open(
                    context, mode, cancellationToken, operationGeneration, eventSink, null,
                    mode == PromptMode.AUTO_ONCE && AUTHORIZATION.registeringFirstKey());
            connection = open.connection;
            return connection == null
                    ? Result.authorizationRequired(
                            open.authorizationError, open.publicKeySent, open.fingerprint)
                    : Result.ok("", 0, open.fingerprint, open.publicKeySent);
        } catch (AuthorizationSupersededException superseded) {
            return Result.superseded();
        } catch (HandshakeFailureException failure) {
            return failure.result;
        } catch (Throwable error) {
            // Keep the transport class so callers can resume as soon as ADB is restored.
            Result failed = error instanceof TransportUnavailableException
                    ? Result.transportUnavailable(summary(error))
                    : Result.failed(summary(error), "", -1, "unavailable");
            return failed.withCause(error);
        } finally {
            if (connection != null) connection.close();
        }
    }

    static boolean cancelPendingAuthorization() {
        Socket socket;
        synchronized (PENDING_LOCK) {
            cancellationGeneration++;
            socket = pendingAuthorization;
            pendingAuthorization = null;
        }
        if (socket == null) return false;
        close(socket);
        return true;
    }

    static long cancellationToken() {
        return cancellationGeneration();
    }

    static boolean isCancellationTokenCurrent(long token) {
        return token == NO_CANCELLATION || cancellationGeneration() == token;
    }

    static byte[] signToken(PrivateKey key, byte[] token) throws Exception {
        byte[] payload = Arrays.copyOf(SHA1_DIGEST_INFO, SHA1_DIGEST_INFO.length + token.length);
        System.arraycopy(token, 0, payload, SHA1_DIGEST_INFO.length, token.length);
        Signature signature = Signature.getInstance("NONEwithRSA");
        signature.initSign(key);
        signature.update(payload);
        return signature.sign();
    }

    static String endpointForTest() {
        return HOST + ":" + PORT;
    }

    static String keyFingerprint(Context context) {
        long operationGeneration = beginAccessOperation();
        String value = currentFingerprint(applicationContext(context));
        invalidateCacheForIdentity(context, value, operationGeneration);
        return value;
    }

    static boolean shouldSendPublicKey(
            PromptMode mode, boolean alreadyPrompted) {
        return mode == PromptMode.FORCE
                || mode == PromptMode.AUTO_ONCE
                && !alreadyPrompted;
    }

    // Read-only admission check. Never wait for the short-command queue on the UI thread.
    static Result currentTransportProof() {
        OpenResult open = sharedConnection;
        AccessState state = currentAccessState;
        if (open == null || state.status != AccessState.Status.OK
                || !open.fingerprint.equals(state.fingerprint)
                || !ACCESS_CACHE.hasFreshProof(open.fingerprint)
                || open.connection.socket.isClosed() || open.connection.authorizationPreempted()
                || sharedConnection != open) return null;
        return Result.ok("", 0, open.fingerprint, false);
    }

    static boolean hasAuthorizedIdentity(Context context) {
        return hasAuthorizedIdentity(context, null);
    }

    static boolean hasAuthorizedIdentity(Context context, BiConsumer<String, Object[]> eventSink) {
        String saved = prefs(context).getString(AUTHORIZED_KEY, "");
        return !saved.isEmpty() && saved.equals(currentFingerprint(context, eventSink));
    }

    private static OperationCancellation recoveryCancellation(
            AdbAuthorizationSession.RecoveryOperation recovery) {
        if (recovery == null) return null;
        return new OperationCancellation() {
            @Override public boolean isCancellationRequested() { return recovery.cancelled(); }
            @Override public void registerActiveConnection(Closeable socket) {
                try { recovery.register(socket); }
                catch (IOException cancelled) { LocalAdbClient.close(socket); }
            }
            @Override public void clearActiveConnection(Closeable socket) { recovery.unregister(socket); }
        };
    }

    static boolean shouldInvalidateAccess(Throwable error, boolean cancelledOrSuperseded) {
        return !cancelledOrSuperseded
                && !(error instanceof OutputSinkException)
                && !(error instanceof TooLargeException)
                && !(error instanceof OperationCancelledException)
                && !(error instanceof AuthorizationSupersededException);
    }

    static final class AccessCache {
        private String fingerprint = "";
        private long successAt = Long.MIN_VALUE;

        synchronized boolean isValid(String identity, PromptMode mode) {
            if (mode == PromptMode.FORCE || mode == null) {
                if (!identityEquals(identity)) clear();
                return false;
            }
            if (hasFreshProof(identity)) return true;
            clear();
            return false;
        }

        synchronized boolean hasFreshProof(String identity) {
            if (fingerprint.isEmpty() || !identityEquals(identity) || successAt == Long.MIN_VALUE) {
                return false;
            }
            long age = SystemClock.elapsedRealtime() - successAt;
            return age >= 0L && age < AUTHORIZED_CACHE_TTL_MS;
        }

        synchronized void markSuccess(String identity) {
            if (identity == null || identity.isEmpty()) {
                clear();
                return;
            }
            fingerprint = identity;
            successAt = SystemClock.elapsedRealtime();
        }

        synchronized void invalidate() {
            clear();
        }

        synchronized boolean invalidateIfIdentityChanged(String identity) {
            if (fingerprint.isEmpty() || Objects.equals(fingerprint, identity)) return false;
            clear();
            return true;
        }

        private boolean identityEquals(String identity) {
            return Objects.equals(fingerprint, identity);
        }

        private void clear() {
            fingerprint = "";
            successAt = Long.MIN_VALUE;
        }
    }

    private static final class Connection {
        private final Socket socket;
        private final long id = TRANSPORT_IDS.incrementAndGet();
        private int nextStreamId = 1;
        private final InputStream in;
        private final OutputStream out;
        private OperationCancellation cancellation;
        private final AdbAuthorizationSession.RecoveryOperation background;

        private Connection(Socket socket, OperationCancellation cancellation,
                AdbAuthorizationSession.RecoveryOperation background) throws IOException {
            this.socket = socket;
            this.background = background;
            in = socket.getInputStream();
            out = socket.getOutputStream();
            this.cancellation = cancellation;
        }

        static OpenResult open(
                Context context,
                PromptMode mode,
                long authGeneration,
                long operationGeneration,
                BiConsumer<String, Object[]> eventSink,
                OperationCancellation cancellation, boolean deferSuccess) throws Exception {
            KeyPair keys;
            String fingerprint = "unavailable";
            boolean publicKeySent = false;
            boolean publicKeyWriteStarted = false;
            AdbAuthorizationSession.RecoveryOperation background = mode == PromptMode.NEVER
                    ? AUTHORIZATION.beginRecovery() : null;
            if (mode == PromptMode.NEVER && background == null) {
                emitStage(eventSink, "background_deferred", "reason", "foreground_authorization");
                throw new AuthorizationSupersededException();
            }
            Socket socket = null;
            try {
                socket = new Socket();
                if (background != null) background.register(socket);
                if (cancellation != null) cancellation.registerActiveConnection(socket);
                if (mode != PromptMode.NEVER && !trackPending(socket, authGeneration)) {
                    throw new AuthorizationSupersededException();
                }
                keys = loadOrCreateKeys(context);
                fingerprint = fingerprint(keys);
                invalidateCacheForIdentity(context, fingerprint, operationGeneration);
                if (cancellation != null && cancellation.isCancellationRequested()) {
                    throw new OperationCancelledException();
                }
                if (!isCancellationTokenCurrent(authGeneration)) {
                    throw new AuthorizationSupersededException();
                }
                try {
                    if (!socket.isConnected()) {
                        socket.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
                    }
                } catch (java.net.ConnectException | java.net.NoRouteToHostException
                        | SocketTimeoutException unavailable) {
                    throw new TransportUnavailableException(unavailable);
                }
                socket.setSoTimeout(READ_TIMEOUT_MS);
                // Match the verified registration probe during the RSA handshake.
                socket.setTcpNoDelay(mode == PromptMode.NEVER);
                emitStage(eventSink, "socket_connected", "fingerprint", fingerprint,
                        "endpoint", endpointForTest());
                Connection connection = new Connection(socket, cancellation, background);
                AdbPacket.write(connection.out, AdbPacket.A_CNXN, AdbPacket.VERSION,
                        AdbPacket.MAX_DATA, nul("host::"));
                boolean signatureSent = false;
                while (true) {
                    AdbPacket packet;
                    try {
                        packet = AdbPacket.read(connection.in);
                    } catch (SocketTimeoutException timeout) {
                        if (publicKeySent) {
                            emitStage(eventSink, "authorization_timeout",
                                    "fingerprint", fingerprint,
                                    "public_key_sent", true);
                            recordAccessError(context, fingerprint, operationGeneration);
                            connection.close();
                            return OpenResult.authorizationRequired(
                                    "authorization_prompt_timeout", true, fingerprint);
                        }
                        throw timeout;
                    }
                    if (packet.command == AdbPacket.A_CNXN) {
                        if (cancellation != null && cancellation.isCancellationRequested()) {
                            throw new OperationCancelledException();
                        }
                        if (!isCancellationTokenCurrent(authGeneration) || connection.authorizationPreempted()) {
                            throw new AuthorizationSupersededException();
                        }
                        emitStage(eventSink, "cnxn_received", "fingerprint", fingerprint,
                                "public_key_sent", publicKeySent);
                        clearPending(socket);
                        socket.setTcpNoDelay(true);
                        // An initial RSA approval can be valid for just this socket.
                        if (!deferSuccess) recordAccessSuccess(context, fingerprint);
                        return OpenResult.connected(connection, publicKeySent, fingerprint);
                    }
                    if (packet.command != AdbPacket.A_AUTH
                            || packet.arg0 != AdbPacket.AUTH_TOKEN) {
                        throw new IOException("Unexpected ADB handshake packet");
                    }
                    if (!signatureSent) {
                        emitStage(eventSink, "first_auth_token_received",
                                "fingerprint", fingerprint,
                                "token_bytes", packet.payload.length);
                        AdbPacket.write(connection.out, AdbPacket.A_AUTH,
                                AdbPacket.AUTH_SIGNATURE, 0,
                                signToken(keys.getPrivate(), packet.payload));
                        emitStage(eventSink, "signature_sent", "fingerprint", fingerprint,
                                "token_bytes", packet.payload.length);
                        signatureSent = true;
                        continue;
                    }
                    if (!publicKeySent) {
                        emitStage(eventSink, "second_auth_token_received",
                                "fingerprint", fingerprint,
                                "token_bytes", packet.payload.length);
                    }
                    boolean authorizedFingerprintRejected = isAuthorized(context, fingerprint);
                    if (authorizedFingerprintRejected) {
                        clearAuthorized(context, fingerprint, operationGeneration);
                    }
                    if (publicKeySent) {
                        emitStage(eventSink, "authorization_rejected",
                                "fingerprint", fingerprint,
                                "public_key_sent", true,
                                "token_bytes", packet.payload.length);
                        recordAccessError(context, fingerprint, operationGeneration);
                        connection.close();
                        return OpenResult.authorizationRequired(
                                "authorization_rejected", true, fingerprint);
                    }
                    AdbAuthorizationSession.PromptReservation reservation = mode == PromptMode.NEVER
                            ? null : AUTHORIZATION.reservePrompt(
                                    fingerprint, mode == PromptMode.FORCE);
                    if (reservation == null) {
                        emitStage(eventSink, "authorization_required",
                                "fingerprint", fingerprint,
                                "reason", mode == PromptMode.NEVER
                                        ? "prompt_forbidden" : "automatic_attempt_consumed",
                                "public_key_sent", false);
                        recordAccessError(context, fingerprint, operationGeneration);
                        connection.close();
                        return OpenResult.authorizationRequired(
                                "authorization_required", false, fingerprint);
                    }
                    try (AdbAuthorizationSession.PromptReservation prompt = reservation) {
                        String publicKey = AdbKeyFormatter.formatPublicKey(
                                (RSAPublicKey) keys.getPublic());
                        if (!trackPending(socket, authGeneration)) {
                            throw new AuthorizationSupersededException();
                        }
                        if (!markPromptWriteStarted(socket, authGeneration, prompt)) {
                            throw new AuthorizationSupersededException();
                        }
                        publicKeyWriteStarted = true;
                        AdbPacket.write(connection.out, AdbPacket.A_AUTH,
                                AdbPacket.AUTH_RSAPUBLICKEY, 0, nul(publicKey));
                        publicKeySent = true;
                        emitStage(eventSink, "public_key_sent", "fingerprint", fingerprint,
                                "mode", mode.name(), "automatic_attempt_consumed", true,
                                "payload_bytes",
                                publicKey.getBytes(StandardCharsets.UTF_8).length + 1);
                    }
                    socket.setSoTimeout(AUTH_TIMEOUT_MS);
                }
            } catch (Throwable error) {
                // Preserve the original before cancellation/authorization wrappers replace it.
                if (mode == PromptMode.NEVER && cancellation != null)
                    AdbRecoveryDiagnostics.failure(eventSink, "local_adb_connection_failed",
                            "connect_or_authenticate", error);
                boolean preempted = background != null && background.cancelled();
                if (background != null) background.close();
                clearPending(socket);
                if (cancellation != null && socket != null) cancellation.clearActiveConnection(socket);
                LocalAdbClient.close(socket);
                if (preempted) {
                    emitStage(eventSink, "background_cancelled", "reason", "foreground_authorization");
                    throw new AuthorizationSupersededException(error);
                }
                if ("unavailable".equals(fingerprint)) {
                    invalidateCacheForIdentity(context, fingerprint, operationGeneration);
                }
                if (cancellation != null && cancellation.isCancellationRequested()) {
                    throw new OperationCancelledException(error);
                }
                if (error instanceof AuthorizationSupersededException
                        || !isCancellationTokenCurrent(authGeneration)) {
                    emitStage(eventSink, "socket_cancelled", "fingerprint", fingerprint);
                    throw new AuthorizationSupersededException(error);
                }
                recordAccessError(context, fingerprint, operationGeneration);
                if (mode != PromptMode.NEVER) {
                    throw new HandshakeFailureException(new Result(false, false, publicKeySent,
                            false, false, "", -1, summary(error), fingerprint,
                            error instanceof TransportUnavailableException, publicKeyWriteStarted).withCause(error));
                }
                throw error;
            }
        }

        ShellResult shell(String command) throws IOException {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            StreamShellResult result = shellTo(command, output, Long.MAX_VALUE, cancellation);
            return new ShellResult(new String(output.toByteArray(), StandardCharsets.UTF_8).trim(), result.exitCode);
        }

        StreamShellResult shellTo(String command, OutputStream output, long maxBytes,
                OperationCancellation operationCancellation) throws IOException {
            if (nextStreamId <= 0) throw new IOException("ADB stream IDs exhausted");
            int localId = nextStreamId++;
            String marker = "__BYD_EXTEND_EXIT_" + Long.toHexString(System.nanoTime()) + "__:";
            AdbShellStream stream = new AdbShellStream(localId, marker, output, maxBytes);
            if (background != null) background.write(() -> AdbPacket.write(out, AdbPacket.A_OPEN,
                    localId, 0, nul("shell:" + command + "\necho " + marker + "$?")));
            else AdbPacket.write(out, AdbPacket.A_OPEN, localId, 0,
                    nul("shell:" + command + "\necho " + marker + "$?"));
            while (!stream.finished()) {
                if (operationCancellation != null && operationCancellation.isCancellationRequested())
                    throw new OperationCancelledException();
                AdbPacket response = stream.accept(AdbPacket.read(in));
                if (response != null) AdbPacket.write(out, response.command, response.arg0, response.arg1, response.payload);
            }
            return new StreamShellResult(stream.exitCode(), stream.bytesWritten());
        }

        void detachOperation() {
            if (cancellation != null) cancellation.clearActiveConnection(socket);
            cancellation = null;
        }

        IOException close() {
            clearPending(socket);
            detachOperation();
            IOException failure = null;
            try { socket.close(); } catch (IOException error) { failure = error; }
            finally { if (background != null) background.close(); }
            return failure;
        }

        boolean authorizationPreempted() {
            return background != null && background.cancelled();
        }

        void setReadTimeout(int timeoutMs) throws IOException {
            socket.setSoTimeout(timeoutMs);
        }
    }

    static final class Result {
        final boolean ok;
        final boolean authorizationRequired;
        final boolean publicKeySent;
        final boolean publicKeyWriteStarted;
        final boolean superseded;
        final boolean commandReadTimeout;
        final boolean transportUnavailable;
        final String output;
        final int exitCode;
        final String error;
        final String fingerprint;

        final Throwable cause;

        private Result(boolean ok, boolean authorizationRequired, boolean publicKeySent,
                boolean superseded, boolean commandReadTimeout,
                String output, int exitCode, String error, String fingerprint) {
            this(ok, authorizationRequired, publicKeySent, superseded, commandReadTimeout,
                    output, exitCode, error, fingerprint, false);
        }

        private Result(boolean ok, boolean authorizationRequired, boolean publicKeySent,
                boolean superseded, boolean commandReadTimeout,
                String output, int exitCode, String error, String fingerprint,
                boolean transportUnavailable) {
            this(ok, authorizationRequired, publicKeySent, superseded, commandReadTimeout,
                    output, exitCode, error, fingerprint, transportUnavailable, publicKeySent);
        }

        private Result(boolean ok, boolean authorizationRequired, boolean publicKeySent,
                boolean superseded, boolean commandReadTimeout,
                String output, int exitCode, String error, String fingerprint,
                boolean transportUnavailable, boolean publicKeyWriteStarted) {
            this(ok, authorizationRequired, publicKeySent, superseded, commandReadTimeout,
                    output, exitCode, error, fingerprint, transportUnavailable, publicKeyWriteStarted, null);
        }

        private Result(boolean ok, boolean authorizationRequired, boolean publicKeySent,
                boolean superseded, boolean commandReadTimeout, String output, int exitCode,
                String error, String fingerprint, boolean transportUnavailable,
                boolean publicKeyWriteStarted, Throwable cause) {
            this.ok = ok;
            this.authorizationRequired = authorizationRequired;
            this.publicKeySent = publicKeySent;
            this.publicKeyWriteStarted = publicKeyWriteStarted;
            this.superseded = superseded;
            this.commandReadTimeout = commandReadTimeout;
            this.transportUnavailable = transportUnavailable;
            this.output = output;
            this.exitCode = exitCode;
            this.error = error;
            this.fingerprint = fingerprint;
            this.cause = cause;
        }

        static Result ok(String output, int exitCode, String fingerprint, boolean publicKeySent) {
            return new Result(true, false, publicKeySent, false, false,
                    output, exitCode, "", fingerprint);
        }

        static Result authorizationRequired(
                String error, boolean publicKeySent, String fingerprint) {
            return new Result(false, true, publicKeySent, false, false, "", -1,
                    error, fingerprint);
        }

        static Result superseded() {
            return new Result(false, false, false, true, false,
                    "", -1, "authorization_superseded", "unavailable");
        }

        static Result cancelled() {
            return new Result(false, false, false, false, false,
                    "", -1, "cancelled", "unavailable");
        }

        static Result commandReadTimeout(String error, String fingerprint) {
            return new Result(false, false, false, false, true,
                    "", -1, error, fingerprint);
        }

        static Result failed(String error, String output, int exitCode, String fingerprint) {
            return new Result(false, false, false, false, false,
                    output, exitCode, error, fingerprint);
        }

        static Result transportUnavailable(String error) {
            return new Result(false, false, false, false, false,
                    "", -1, error, "unavailable", true);
        }

        Result withOutput(String value) {
            return new Result(ok, authorizationRequired, publicKeySent, superseded,
                    commandReadTimeout, value, exitCode, error, fingerprint,
                    transportUnavailable, publicKeyWriteStarted, cause);
        }

        Result withCause(Throwable value) {
            return new Result(ok, authorizationRequired, publicKeySent, superseded,
                    commandReadTimeout, output, exitCode, error, fingerprint,
                    transportUnavailable, publicKeyWriteStarted, value);
        }

        boolean transportFailed() {
            if (authorizationRequired || superseded) return false;
            if (transportUnavailable) return true;
            return cause instanceof java.net.SocketException
                    || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.io.EOFException;
        }
    }

    private static final class HandshakeFailureException extends IOException {
        final Result result;
        HandshakeFailureException(Result result) {
            super(result.error);
            this.result = result;
        }
    }

    private static final class OpenResult {
        final Connection connection;
        final boolean publicKeySent;
        final String fingerprint;
        final String authorizationError;

        private OpenResult(Connection connection, boolean publicKeySent, String fingerprint,
                String authorizationError) {
            this.connection = connection;
            this.publicKeySent = publicKeySent;
            this.fingerprint = fingerprint;
            this.authorizationError = authorizationError;
        }

        static OpenResult connected(
                Connection connection, boolean publicKeySent, String fingerprint) {
            return new OpenResult(connection, publicKeySent, fingerprint, "");
        }

        static OpenResult authorizationRequired(
                String error, boolean publicKeySent, String fingerprint) {
            return new OpenResult(null, publicKeySent, fingerprint, error);
        }
    }

    private static final class ShellResult {
        final String output;
        final int exitCode;

        ShellResult(String output, int exitCode) {
            this.output = output;
            this.exitCode = exitCode;
        }

    }

    private static final class StreamShellResult {
        final int exitCode;
        final long bytesWritten;

        StreamShellResult(int exitCode, long bytesWritten) {
            this.exitCode = exitCode;
            this.bytesWritten = bytesWritten;
        }
    }

    static final class TooLargeException extends IOException {
        TooLargeException() { super("stream limit exceeded"); }
    }

    static final class OutputSinkException extends IOException {
        OutputSinkException(IOException cause) {
            super("output_write_failed", cause);
        }
    }

    static final class OperationCancelledException extends IOException {
        OperationCancelledException() { super("operation_cancelled"); }
        OperationCancelledException(Throwable cause) { super("operation_cancelled", cause); }
    }

    interface OperationCancellation {
        boolean isCancellationRequested();
        void registerActiveConnection(Closeable socket);
        void clearActiveConnection(Closeable socket);
    }

    static KeyPair loadOrCreateKeys(Context context) throws Exception {
        return loadOrCreateKeys(new File(context.getFilesDir(), "adb_keys"));
    }

    static KeyPair loadOrCreateKeys(File dir) throws Exception {
        synchronized (KEY_LOCK) { return loadOrCreateKeysLocked(dir); }
    }

    private static KeyPair loadOrCreateKeysLocked(File dir) throws Exception {
        File privateFile = new File(dir, "adb_key.priv");
        File publicFile = new File(dir, "adb_key.pub");
        if (hasAtomicFile(privateFile)) {
            byte[] encoded = readKey(privateFile, "adb_key_private_read");
            try {
                return loadSavedPair(encoded, publicFile);
            } finally {
                Arrays.fill(encoded, (byte) 0);
            }
        }
        if (hasAtomicFile(publicFile)) {
            throw new IOException("adb_key_private_missing");
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair created = generator.generateKeyPair();
        verifyPair(created.getPrivate(), (RSAPublicKey) created.getPublic());
        byte[] encoded = created.getPrivate().getEncoded();
        try {
            write(privateFile, encoded, dir);
        } finally {
            Arrays.fill(encoded, (byte) 0);
        }
        write(publicFile, created.getPublic().getEncoded(), dir);
        return created;
    }

    private static byte[] readKey(File file, String operation) throws IOException {
        try {
            return read(file);
        } catch (IOException | SecurityException error) {
            throw new IOException(operation, error);
        }
    }

    private static KeyPair loadSavedPair(byte[] encoded, File publicFile) throws Exception {
        RSAPrivateKey privateKey;
        try {
            // Preserve CRT parameters when available, even if the OEM decoder hides them.
            privateKey = (RSAPrivateKey) KeyFactory.getInstance("RSA", RSA_KEY_PROVIDER)
                    .generatePrivate(new PKCS8EncodedKeySpec(encoded));
        } catch (Exception error) {
            throw new IOException("adb_key_private_decode", error);
        }
        RSAPrivateCrtKey crt = privateKey instanceof RSAPrivateCrtKey
                ? (RSAPrivateCrtKey) privateKey : null;
        KeyFactory factory = KeyFactory.getInstance("RSA");
        RSAPublicKey publicKey = null;
        IOException cacheFailure = null;
        if (hasAtomicFile(publicFile)) {
            try {
                byte[] publicBytes = read(publicFile, 16384);
                publicKey = (RSAPublicKey) factory.generatePublic(new X509EncodedKeySpec(publicBytes));
            } catch (IOException | SecurityException error) {
                cacheFailure = new IOException("adb_key_public_read", error);
                // Access and storage failures are not evidence of corrupt key material.
                if (crt == null || !(error instanceof java.io.EOFException
                        || error instanceof java.io.StreamCorruptedException)) throw cacheFailure;
            } catch (Exception error) {
                cacheFailure = new IOException("adb_key_public_decode", error);
                if (crt == null) throw cacheFailure;
            }
        }
        // Only a complete private key can override an existing public cache. If both the
        // public file and CRT exponent are absent, try F4 and prove it before writing.
        boolean repair = publicKey == null || (crt != null
                && (!crt.getModulus().equals(publicKey.getModulus())
                || !crt.getPublicExponent().equals(publicKey.getPublicExponent())));
        if (repair) {
            try {
                publicKey = (RSAPublicKey) factory.generatePublic(new RSAPublicKeySpec(
                        privateKey.getModulus(), crt == null ? RSAKeyGenParameterSpec.F4 : crt.getPublicExponent()));
                verifyPair(privateKey, publicKey);
                write(publicFile, publicKey.getEncoded(), publicFile.getParentFile());
            } catch (Exception error) {
                if (cacheFailure == null) throw error;
                cacheFailure.addSuppressed(error);
                throw cacheFailure;
            }
        } else {
            // Short commands and status checks reread both files, often on the same transport.
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update(encoded);
            byte[] digest = hash.digest(publicKey.getEncoded());
            if (verifiedPairDigest == null || !MessageDigest.isEqual(verifiedPairDigest, digest)) {
                verifyPair(privateKey, publicKey);
                verifiedPairDigest = digest;
            }
        }
        return new KeyPair(publicKey, privateKey);
    }

    private static void verifyPair(PrivateKey privateKey, RSAPublicKey publicKey) throws IOException {
        if (publicKey.getModulus().bitLength() != 2048 || publicKey.getPublicExponent().signum() <= 0
                || publicKey.getPublicExponent().bitLength() > 32) {
            throw new IOException("adb_key_public_invalid");
        }
        byte[] challenge = new byte[32];
        byte[] proof;
        try {
            new SecureRandom().nextBytes(challenge);
            Signature signer = Signature.getInstance("SHA256withRSA", RSA_KEY_PROVIDER);
            signer.initSign(privateKey);
            signer.update(challenge);
            proof = signer.sign();
        } catch (Exception error) {
            throw new IOException("adb_key_sign_failed", error);
        }
        boolean matches;
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update(challenge);
            matches = verifier.verify(proof);
        } catch (Exception error) {
            throw new IOException("adb_key_verify_failed", error);
        }
        if (!matches) throw new IOException("adb_key_pair_mismatch");
    }

    private static boolean hasAtomicFile(File file) {
        // An inaccessible file is not permission to generate a replacement identity.
        return !Files.notExists(file.toPath()) || !Files.notExists(new File(file.getPath() + ".bak").toPath());
    }

    private static byte[] read(File file) throws IOException { return read(file, Integer.MAX_VALUE); }

    private static byte[] read(File file, int limit) throws IOException {
        try (FileInputStream in = new AtomicFile(file).openRead();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = in.read(buffer)) >= 0) {
                if (count > limit - out.size())
                    throw new java.io.StreamCorruptedException("Oversized ADB key file");
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }

    private static void write(File file, byte[] value, File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create adb_keys");
        AtomicFile atomicFile = new AtomicFile(file);
        FileOutputStream out = atomicFile.startWrite();
        try {
            out.write(value);
        } catch (IOException | RuntimeException error) {
            atomicFile.failWrite(out);
            throw error;
        }
        atomicFile.finishWrite(out);
        if (!Arrays.equals(value, read(file))) {
            throw new IOException("Cannot commit ADB key file: " + file.getName());
        }
    }

    private static String fingerprint(KeyPair pair) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded());
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i > 0) result.append(':');
            result.append(String.format("%02x", digest[i] & 0xff));
        }
        return result.toString();
    }

    private static boolean isAuthorized(Context context, String fingerprint) {
        synchronized (ACCESS_STATE_LOCK) {
            return fingerprint.equals(prefs(context).getString(AUTHORIZED_KEY, ""));
        }
    }

    private static void clearAuthorized(Context context, String fingerprint,
            long operationGeneration) {
        synchronized (ACCESS_STATE_LOCK) {
            if (operationGeneration < latestAccessUpdateGeneration
                    || !fingerprint.equals(prefs(context).getString(AUTHORIZED_KEY, ""))) {
                return;
            }
            prefs(context).edit().remove(AUTHORIZED_KEY).apply();
        }
    }

    private static String currentFingerprint(Context context) {
        return currentFingerprint(context, null);
    }

    private static String currentFingerprint(Context context, BiConsumer<String, Object[]> eventSink) {
        try {
            return fingerprint(loadOrCreateKeys(context));
        } catch (Throwable error) {
            AdbRecoveryDiagnostics.failure(eventSink, "adb_identity_failed", "load_identity", error);
            return "unavailable";
        }
    }

    private static void invalidateCacheForIdentity(
            Context context, String fingerprint, long operationGeneration) {
        synchronized (ACCESS_STATE_LOCK) {
            if (operationGeneration < latestAccessUpdateGeneration) return;
            SharedPreferences preferences = prefs(context);
            String persistedFingerprint = preferences.getString(
                    ACCESS_STATUS_FINGERPRINT_KEY, "");
            boolean cacheChanged = ACCESS_CACHE.invalidateIfIdentityChanged(fingerprint);
            boolean persistedChanged = !persistedFingerprint.isEmpty()
                    && !Objects.equals(persistedFingerprint, fingerprint);
            if (!cacheChanged && !persistedChanged) return;
            latestAccessUpdateGeneration = operationGeneration;
            preferences.edit()
                    .remove(ACCESS_STATUS_KEY)
                    .remove(ACCESS_STATUS_FINGERPRINT_KEY)
                    .apply();
            currentAccessState = AccessState.unknown();
            accessStateVersion++;
        }
    }

    private static void recordAccessSuccess(Context context, String fingerprint) {
        synchronized (ACCESS_STATE_LOCK) {
            // CNXN or a complete command is fresh proof, including on a retained transport.
            long proofGeneration = ++nextAccessOperationGeneration;
            ACCESS_CACHE.markSuccess(fingerprint);
            persistAccessStateLocked(context,
                    new AccessState(AccessState.Status.OK, fingerprint), proofGeneration, true);
        }
    }

    private static void recordCommandSuccess(Context context, String fingerprint) {
        synchronized (ACCESS_STATE_LOCK) {
            long proofGeneration = ++nextAccessOperationGeneration;
            ACCESS_CACHE.markSuccess(fingerprint);
            AccessState proven = new AccessState(AccessState.Status.OK, fingerprint);
            if (proven.equals(currentAccessState)) {
                latestAccessUpdateGeneration = proofGeneration;
                return;
            }
            persistAccessStateLocked(context, proven, proofGeneration, true);
        }
    }

    private static void recordAccessError(
            Context context, String fingerprint, long operationGeneration) {
        synchronized (ACCESS_STATE_LOCK) {
            if (operationGeneration < latestAccessUpdateGeneration) return;
            ACCESS_CACHE.invalidate();
            persistAccessStateLocked(context,
                    new AccessState(AccessState.Status.ERROR, fingerprint), operationGeneration, false);
        }
    }

    private static void persistAccessStateLocked(Context context, AccessState state,
            long operationGeneration, boolean authorized) {
        if (operationGeneration < latestAccessUpdateGeneration) return;
        latestAccessUpdateGeneration = operationGeneration;
        SharedPreferences preferences = prefs(context);
        AccessState persisted = decodeAccessState(preferences.getString(ACCESS_STATUS_KEY, ""),
                preferences.getString(ACCESS_STATUS_FINGERPRINT_KEY, ""));
        boolean unchanged = persisted.equals(state)
                && (!authorized || state.fingerprint.equals(preferences.getString(AUTHORIZED_KEY, "")));
        // Handshake/error notifications retain their old semantics; mere command reuse does not
        // re-run permission provisioning. recordCommandSuccess handles that case in memory.
        accessStateVersion++;
        currentAccessState = state;
        // Successful reuse refreshes the in-memory proof, not the preference XML on every command.
        if (unchanged) return;
        SharedPreferences.Editor editor = preferences.edit();
        if (state.status == AccessState.Status.UNKNOWN) {
            editor.remove(ACCESS_STATUS_KEY).remove(ACCESS_STATUS_FINGERPRINT_KEY);
        } else {
            editor.putString(ACCESS_STATUS_KEY, state.status.name())
                    .putString(ACCESS_STATUS_FINGERPRINT_KEY, state.fingerprint);
        }
        if (authorized) editor.putString(AUTHORIZED_KEY, state.fingerprint);
        editor.apply();
    }

    private static AccessState decodeAccessState(String status, String fingerprint) {
        if (AccessState.Status.OK.name().equals(status)) {
            return new AccessState(AccessState.Status.OK, fingerprint);
        }
        if (AccessState.Status.ERROR.name().equals(status)) {
            return new AccessState(AccessState.Status.ERROR, fingerprint);
        }
        return AccessState.unknown();
    }

    private static long accessStateVersion() {
        synchronized (ACCESS_STATE_LOCK) { return accessStateVersion; }
    }

    private static long beginAccessOperation() {
        synchronized (ACCESS_STATE_LOCK) { return ++nextAccessOperationGeneration; }
    }

    private static void notifyAccessStateChanged(long priorVersion) {
        AccessState state;
        synchronized (ACCESS_STATE_LOCK) {
            if (accessStateVersion == priorVersion) return;
            state = currentAccessState;
        }
        AccessStateListener listener = accessStateListener;
        for (AccessStateListener additional : ACCESS_STATE_LISTENERS) {
            try {
                additional.onAccessStateChanged(state);
            } catch (Throwable ignored) {
                // Observers are best-effort and must not change ADB operation results.
            }
        }
        if (listener == null) return;
        try {
            listener.onAccessStateChanged(state);
        } catch (Throwable ignored) {
            // UI observers are best-effort and must not change ADB operation results.
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static Context applicationContext(Context context) {
        return context == null ? null : context.getApplicationContext();
    }

    private static long elapsedRealtime() {
        return SystemClock.elapsedRealtime();
    }

    private static byte[] nul(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return Arrays.copyOf(bytes, bytes.length + 1);
    }

    private static boolean trackPending(Socket socket, long generation) {
        synchronized (PENDING_LOCK) {
            if (generation != cancellationGeneration) return false;
            pendingAuthorization = socket;
            return true;
        }
    }

    private static boolean markPromptWriteStarted(Socket socket, long generation,
            AdbAuthorizationSession.PromptReservation reservation) {
        synchronized (AUTHORIZATION) {
            synchronized (PENDING_LOCK) {
                return generation == cancellationGeneration && pendingAuthorization == socket
                        && reservation.markWriteStarted();
            }
        }
    }

    private static long cancellationGeneration() {
        synchronized (PENDING_LOCK) {
            return cancellationGeneration;
        }
    }

    private static void clearPending(Socket socket) {
        synchronized (PENDING_LOCK) {
            if (pendingAuthorization == socket) pendingAuthorization = null;
        }
    }

    private static void close(Closeable socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static String summary(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    private static void emitStage(
            BiConsumer<String, Object[]> eventSink, String stage, Object... fields) {
        if (eventSink == null) return;
        Object[] payload = new Object[fields.length + 2];
        payload[0] = "stage";
        payload[1] = stage;
        System.arraycopy(fields, 0, payload, 2, fields.length);
        eventSink.accept("local_adb_stage", payload);
    }

    static final class AuthorizationSupersededException extends IOException {
        AuthorizationSupersededException() {
            super("ADB authorization superseded");
        }
        AuthorizationSupersededException(Throwable cause) {
            super("ADB authorization superseded", cause);
        }
    }

    private static final class TransportUnavailableException extends IOException {
        TransportUnavailableException(IOException cause) { super(cause); }
    }
}
