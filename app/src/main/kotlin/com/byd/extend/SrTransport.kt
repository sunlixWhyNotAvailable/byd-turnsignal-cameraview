package com.byd.extend

import android.content.AttributionSource
import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import android.view.Surface
import androidx.annotation.RequiresApi
import com.byd.extend.sr.SrWire
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.function.BiConsumer

/** Only the existing shell helper owns the SR lease. All blocking work runs on its SR thread. */
@RequiresApi(32)
internal class SrTransport(
    private val shell: Context,
    private val notify: (Long, Int, String) -> Unit,
    private val disconnected: (SrTransport, Long) -> Unit,
    private val report: (String, Exception) -> Unit = { operation, error -> android.util.Log.e("SrTransport", operation, error) },
    private val event: BiConsumer<String, Array<Any>>? = null,
    private val startup: SrStartup = SrStartup(SystemClock.elapsedRealtime()),
) : Closeable {
    private var lease: Provider? = null
    private var scene: IBinder? = null
    private var supportsViewport = false
    private var supportsLightBackground = false
    private var supportsDelta = false
    private var supportsLogging = false
    private var supportsDetach = false
    private val textures = ConcurrentHashMap<Long, IBinder>()
    private var attached = 0L
    private val contour = SrWire.Contour()
    private var sentTheme: SrTheme? = null
    @Volatile private var uid = -1
    @Volatile private var current = 0L
    @Volatile private var retiring = false
    private val ended = CountDownLatch(1)
    val pendingRelease: IBinder? get() = scene?.takeIf { retiring && it.isBinderAlive && ended.count != 0L }
    val alive: Boolean get() = !retiring && ended.count != 0L && scene?.isBinderAlive == true
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != SrWire.STATUS || getCallingUid() != uid) throw SecurityException("Invalid SR status sender")
            data.enforceInterface(SrWire.TOKEN)
            val epoch = data.readLong()
            val state = data.readInt()
            val evidence = data.readString().orEmpty()
            // A previous surface can finish after a new ATTACH or while retiring.
            if (state == SrWire.DETACHED) dropTexture(epoch)
            else if (epoch == current && !retiring) notify(epoch, state, evidence)
            return true
        }
    }

    private fun dropTexture(epoch: Long, timeout: Boolean = false) {
        val owner = textures.remove(epoch) ?: return
        if (timeout) report("sr_texture_release epoch=$epoch", IllegalStateException("SR detach acknowledgement missing"))
        try { SrTextureOwner.update(owner, epoch, false) }
        catch (e: Exception) { report("sr_texture_release epoch=$epoch", e) }
    }

    private fun awaitDetach(epoch: Long) {
        if (textures.containsKey(epoch)) Handler(Looper.myLooper()!!).postDelayed(
            { dropTexture(epoch, timeout = true) }, SrWire.STALL_MS.toLong())
    }

    private class Provider(private val authority: String) : Closeable {
        private val key = Binder()
        private val api = Class.forName("android.app.IActivityManager")
        private val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        private val remove = api.getMethod("removeContentProviderExternalAsUser", String::class.java,
            IBinder::class.java, Int::class.javaPrimitiveType)
        private val invoke = Class.forName("android.content.IContentProvider").getMethod("call",
            AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java)
        private val attribution = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        private val holder = checkNotNull(api.getMethod("getContentProviderExternal", String::class.java,
            Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
            .invoke(am, authority, 0, key, "extend-distance")) { "No provider for $authority" }

        fun call(method: String, data: Bundle? = null): Bundle {
            val provider = holder.javaClass.getField("provider").get(holder)
            return checkNotNull(invoke.invoke(provider, attribution, authority, method, null, data) as? Bundle) {
                "No response from $authority/$method"
            }
        }

        override fun close() { remove.invoke(am, authority, key, 0) }
    }

    private fun verifyAuthority(pm: PackageManager, name: String) {
        val info = pm.resolveContentProvider(name, 0)
        require(info?.packageName == SrWire.SR && info.applicationInfo.uid == uid && info.exported) {
            "Expected signed SR provider $name, resolved ${info?.packageName} uid=${info?.applicationInfo?.uid}"
        }
    }

    private fun prepareSource(pm: PackageManager, epoch: Long, cancelled: () -> Boolean) {
        // The output reader can outlive this attachment. Keep the original epoch and clock.
        val sink = event
        val started = startup.started
        fun trace(stage: String, vararg fields: Any) {
            sink?.accept("distance_sr_startup", arrayOf("epoch", epoch, "stage", stage,
                "elapsed_ms", SystemClock.elapsedRealtime() - started, *fields))
        }
        val authority = "com.byd.sr.telemetry"
        verifyAuthority(pm, authority)
        trace("broker_requested")
        Provider(authority).use { broker ->
            val brief = Bundle().apply { putBoolean("brief", true) }
            val initial = broker.call("status", brief)
            trace("broker_ready", "active", initial.getBoolean("active"), "pending", initial.getBoolean("launchPending"))
            var process: java.lang.Process? = null
            val output = StringBuilder()
            fun sourceLog() = synchronized(output) { output.toString() }
            var status = initial
            val claim = Bundle().apply { putBinder("owner", Binder()) }
            val coordinated = initial.getBoolean(SrWire.SOURCE_CLAIM)
            if (coordinated) {
                val claimDeadline = startup.publisherDeadline(SystemClock.elapsedRealtime())
                while (!status.getBoolean("active")) {
                    if (cancelled()) return
                    check(SystemClock.elapsedRealtime() < claimDeadline) { "SR telemetry launch reservation deadline" }
                    status = broker.call("source.claim", claim)
                    if (status.getLong("launchId") > 0 || status.getBoolean("active")) break
                    SystemClock.sleep(50)
                }
            }
            if (!status.getBoolean("active")) {
                val release = if (coordinated) Closeable { broker.call("source.unclaim", claim) } else null
                release.use {
                    if (cancelled()) return
                    val path = pm.getApplicationInfo(SrWire.SR, 0).sourceDir
                    check(File(path).isFile && !path.contains(':')) { "Invalid installed SR APK path" }
                    // Same verified shell publisher used by SR itself. Lifetime is owned by SR's broker.
                    val launcher = ProcessBuilder("/system/bin/app_process", "/system/bin", "SrTelemetryWorker")
                    if (coordinated) launcher.command().add(status.getLong("launchId").toString())
                    launcher.environment()["CLASSPATH"] = path
                    val spawning = SystemClock.elapsedRealtime()
                    check(spawning < startup.deadline) { "SR startup deadline before publisher launch" }
                    trace("publisher_requested", "launch_id", status.getLong("launchId"))
                    val child = launcher.redirectErrorStream(true).start()
                    process = child
                    val spawned = SystemClock.elapsedRealtime()
                    val registrationDeadline = startup.publisherDeadline(spawned)
                    // shortcut: Android has no public Process.pid(). Prefer the broker PID after registration.
                    val pid = Regex("""\bpid=(\d+)""").find(child.toString())?.groupValues?.get(1)?.toIntOrNull() ?: -1
                    trace("publisher_spawned", "pid", pid, "spawn_ms", spawned - spawning)
                    Thread({
                        try {
                            child.inputStream.bufferedReader().useLines { lines ->
                                lines.forEach { line ->
                                    synchronized(output) {
                                        output.appendLine(line)
                                        if (output.length > 16384) output.delete(0, output.length - 16384)
                                    }
                                    if (line.contains("source_launch_retired")) trace("publisher_retired", "pid", pid)
                                    if (line.contains("publisher_ready")) trace("publisher_ready", "pid", pid)
                                }
                            }
                            val exit = child.waitFor()
                            trace("publisher_exit", "pid", pid, "exit", exit, "output", if (exit == 0) "" else sourceLog())
                        } catch (e: Exception) {
                            synchronized(output) { output.appendLine(e.stackTraceToString()) }
                            trace("publisher_output_error", "pid", pid, "error", e.stackTraceToString())
                            if (e is InterruptedException) Thread.currentThread().interrupt()
                        }
                    }, "SrSourceOutput").apply { isDaemon = true; start() }
                    while (!status.getBoolean("active") && SystemClock.elapsedRealtime() < registrationDeadline) {
                        if (cancelled()) return
                        if (!child.isAlive) {
                            status = broker.call("status", brief)
                            check(status.getBoolean("active")) { "SrTelemetryWorker pid=$pid exit=${child.exitValue()} ${sourceLog()}" }
                            break
                        }
                        SystemClock.sleep(50)
                        status = broker.call("status", brief)
                    }
                    check(status.getBoolean("active")) { "SR publisher deadline epoch=$epoch pid=$pid ${sourceLog()}" }
                }
            }
            if (cancelled()) return
            trace("publisher_registered", "source_pid", status.getInt("source_pid", -1), "reused", process == null)
            if (!status.getBoolean("foreground")) {
                val commandDeadline = startup.serviceDeadline(SystemClock.elapsedRealtime())
                check(SystemClock.elapsedRealtime() < commandDeadline) { "SR foreground launch budget exhausted" }
                trace("service_requested")
                val service = ProcessBuilder("/system/bin/am", "start-foreground-service", "--user", "0", "-a", "com.byd.extend.SR_DISTANCE", "-n",
                    "com.byd.sr/.service.SRForegroundService").redirectErrorStream(true).start()
                awaitForegroundCommand(service, commandDeadline)
                trace("service_accepted")
            }
            val snapshotDeadline = startup.serviceDeadline(SystemClock.elapsedRealtime())
            var foregroundSeen = false
            var delayed = false
            do {
                if (cancelled()) return
                status = broker.call("status", brief)
                check(status.getBoolean("active")) { "SR publisher disappeared, exit=${process?.takeUnless { it.isAlive }?.exitValue()} ${sourceLog()}" }
                val foreground = status.getBoolean("foreground")
                if (foreground && !foregroundSeen) {
                    foregroundSeen = true
                    trace("service_ready", "client_pid", status.getInt("client_pid", -1))
                }
                if (foreground && status.getBoolean("client_active") && status.getBoolean("telemetry_ready")) {
                    trace("snapshot_ready", "sr_pid", status.getInt("telemetry_sr_pid", -1), "delayed", delayed)
                    return
                }
                // An accepted service can still be starting. Do not tear down its live publisher.
                if (!delayed && SystemClock.elapsedRealtime() >= snapshotDeadline) {
                    delayed = true
                    trace("snapshot_delayed", "foreground", foreground, "client_pid", status.getInt("client_pid", -1),
                        "ready", status.getBoolean("telemetry_ready"))
                }
                SystemClock.sleep(60)
            } while (SystemClock.elapsedRealtime() < startup.deadline)
            error("SR snapshot deadline epoch=$epoch source=${status.getInt("source_pid")} client=${status.getInt("client_pid")} foreground=${status.getBoolean("foreground")} ready=${status.getBoolean("telemetry_ready")} ${sourceLog()}")
        }
    }

    internal fun awaitForegroundCommand(service: java.lang.Process, deadline: Long) {
        val output = StringBuffer()
        // Even after am exits, a descendant can still hold its output pipe open.
        val completion = FutureTask {
            service.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(1024)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    output.append(buffer, 0, minOf(4096 - output.length, count))
                }
            }
            service.waitFor()
        }
        Thread(completion, "SrForegroundOutput").apply { isDaemon = true; start() }
        try {
            service.outputStream.close()
            service.errorStream.close() // stderr is merged into stdout
            val exit = completion.get((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            val text = output.toString()
            check(exit == 0 && !text.contains("Error:") && !text.contains("Exception")) { "exit=$exit" }
        } catch (cause: Exception) {
            val error = IllegalStateException("SRForegroundService output=$output", cause)
            completion.cancel(true)
            try { if (service.isAlive) service.destroyForcibly() }
            catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            try { service.inputStream.close() }
            catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun open(epoch: Long, cancelled: () -> Boolean) {
        check(Process.myUid() == 2000 && shell.packageName == "com.android.shell") { "Expected actual shell owner" }
        val pm = shell.packageManager
        val identity = AdasPackage.installed(pm)
        if (!identity.compatible) throw UnsupportedOperationException("ADAS package not ready: $identity")
        uid = SrWire.requirePair(pm)
        check(uid / 100000 == 0) { "SR must be installed in the shell user's profile" }
        verifyAuthority(pm, SrWire.AUTH)
        prepareSource(pm, epoch, cancelled)
        if (cancelled()) return
        val provider = Provider(SrWire.AUTH)
        lease = provider
        val info = provider.call("open", SrWire.identify(epoch).apply { putBinder("owner", callback) })
        SrWire.check(info)
        check(info.getLong("epoch") == epoch)
        val renderer = checkNotNull(info.getBinder("scene")) { "Missing SR owner Binder" }
        supportsViewport = info.getBoolean(SrWire.VIEWPORT)
        supportsLightBackground = info.getBoolean(SrWire.LIGHT_BACKGROUND)
        supportsDelta = info.getBoolean(SrWire.CONTOUR_DELTA)
        supportsLogging = info.getBoolean(SrWire.LOG_MODE)
        supportsDetach = info.getBoolean(SrWire.DETACH_ACK)
        scene = renderer
        renderer.linkToDeath({
            ended.countDown()
            textures.keys.forEach(::dropTexture)
            if (!retiring) disconnected(this, current)
        }, 0)
    }

    private fun send(operation: Int, bundle: Bundle, renewal: Boolean = false): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SrWire.TOKEN)
            data.writeBundle(bundle)
            check(checkNotNull(scene).transact(operation, data, reply, 0)) { "SR rejected transaction $operation" }
            reply.readException()
            return !renewal || reply.readInt() == 1
        } finally { data.recycle(); reply.recycle() }
    }

    fun attach(epoch: Long, settings: SrSceneSettings, surface: Surface,
               viewport: SrWire.Viewport?, cancelled: () -> Boolean, textureOwner: IBinder? = null,
               currentTarget: (Boolean) -> Boolean) {
        contour.reset()
        current = epoch
        if (scene == null) open(epoch, cancelled)
        if (cancelled()) return
        val request = SrWire.attachment(epoch, settings.theme.name,
            settings.background == SrBackground.Light, supportsLightBackground)
        val requested = viewport.takeIf { supportsViewport }
        if (!currentTarget(requested != null)) return
        check(surface.isValid) { "SR target was destroyed before attachment epoch=$epoch" }
        request.apply {
            if (supportsLogging) putBoolean(SrWire.LOG_MODE, DiagnosticLogPolicy.extended())
            putParcelable("surface", surface)
            requested?.put(this)
            putString("model", settings.model.name)
            putString("paint", when (settings.paint) {
                SrPaint.BlueGrey -> "blue_grey"
                SrPaint.StoneGrey -> "stone_grey"
                else -> settings.paint.name.lowercase()
            })
        }
        if (supportsDetach && textureOwner != null) {
            if (!SrTextureOwner.update(textureOwner, epoch, true)) return
            textures[epoch] = textureOwner
            request.putBoolean(SrWire.DETACH_ACK, true)
        }
        try {
            send(SrWire.ATTACH, request)
        } catch (e: Exception) {
            // A lost reply does not establish whether the renderer accepted the surface.
            if (scene?.isBinderAlive == true) awaitDetach(epoch) else dropTexture(epoch)
            throw e
        }
        awaitDetach(attached)
        attached = epoch
        sentTheme = settings.theme
    }

    fun frame(epoch: Long, settings: SrSceneSettings, samples: FloatArray, expiry: Long) {
        if (attached != epoch) return
        // Lighting is independent of the geometry revision, including SKIP and RENEW.
        if (settings.theme != sentTheme) {
            send(SrWire.THEME, SrWire.lighting(epoch, settings.theme.name))
            sentTheme = settings.theme
        }
        val offset = settings.offset
        val stroke = settings.strokeDp
        when (contour.plan(epoch, offset, stroke, samples, expiry, SystemClock.elapsedRealtime(), supportsDelta)) {
            SrWire.Contour.SKIP -> return
            SrWire.Contour.RENEW -> {
                val id = contour.revision()
                val accepted = send(SrWire.FRAME, SrWire.identify(epoch).apply {
                    putLong(SrWire.CONTOUR_DELTA, id)
                    putLong("expiry", expiry)
                }, renewal = true)
                if (accepted) {
                    contour.accepted(epoch, id, offset, stroke, samples, expiry)
                    return
                }
                // The previous geometry expired in transit. Re-send this sample in full.
            }
        }
        val id = contour.revision() + 1
        send(SrWire.FRAME, SrWire.identify(epoch).apply {
            if (supportsDelta) putLong(SrWire.CONTOUR_DELTA, id)
            putInt("offset", offset)
            putInt("stroke", stroke)
            putFloatArray("samples", samples)
            putLong("expiry", expiry)
        })
        contour.accepted(epoch, id, offset, stroke, samples, expiry)
    }

    fun loggingChanged(epoch: Long) {
        if (supportsLogging && attached == epoch && !retiring) {
            send(SrWire.LOGGING, SrWire.identify(epoch).apply {
                putBoolean(SrWire.LOG_MODE, DiagnosticLogPolicy.extended())
            })
        }
    }

    fun park() {
        contour.reset()
        if (scene != null) send(SrWire.PARK, SrWire.identify(current))
        awaitDetach(attached)
        attached = 0L
    }

    override fun close() {
        contour.reset()
        retiring = true
        val renderer = scene
        var primary: Exception? = null
        awaitDetach(attached)
        try {
            if (renderer?.isBinderAlive == true) send(SrWire.RELEASE, SrWire.identify(current))
        } catch (e: Exception) { primary = e }
        try { lease?.close() }
        catch (e: Exception) { primary?.addSuppressed(e) ?: run { primary = e } }
        if (renderer != null && renderer.isBinderAlive && !ended.await(3, TimeUnit.SECONDS)) {
            val e = IllegalStateException("SR renderer retirement exceeded 3 s")
            primary?.addSuppressed(e) ?: run { primary = e }
        }
        if (pendingRelease == null) scene = null
        lease = null
        primary?.let { throw it }
    }
}
