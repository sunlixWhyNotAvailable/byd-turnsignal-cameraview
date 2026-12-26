package com.byd.extend

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.*
import com.byd.extend.remote.CameraViewingDiagnostics
import com.byd.extend.remote.security.KeystoreSecretStore
import com.byd.extend.ui.UiLanguage
import com.byd.extend.ui.UiStrings
import com.byd.extend.ui.UiTheme
import com.byd.extend.ui.palette
import kotlinx.coroutines.*

/** Application lifetime. No access material is part of the helper settings snapshot. */
internal object TabletAccess {
    private lateinit var app: android.app.Application
    lateinit var prefs: SharedPreferences
        private set
    private lateinit var secrets: KeystoreSecretStore
    private lateinit var windows: TabletWindows
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val expiry = Runnable { checkExpiry() }
    private var service: WeatherRefreshAccessibilityService? = null
    private var powerOn = false
    private var editing = false
    @Volatile private var hidden = false
    var ready by mutableStateOf(false)
        private set
    var session by mutableStateOf<TabletSession?>(null)
        private set
    var pin by mutableStateOf("")
        private set
    var vin by mutableStateOf("")
        private set
    var vinBusy by mutableStateOf(true)
        private set
    var timed by mutableStateOf(false)
        private set
    var hours by mutableIntStateOf(3)
        private set
    var widget by mutableStateOf(MotionRecordingWidgetSettings())
        private set
    var iconColor by mutableIntStateOf(android.graphics.Color.WHITE)
        private set
    val prompt = TabletLockPrompt()

    fun event(stage: String, details: String = "") =
        CameraHelperService.logViewingEvent(app, "tablet_$stage", "tablet", details)

    fun requested(widget: Boolean) {
        event("request", "source=" + (if (widget) "widget" else "tab") + " timed=$timed")
    }

    fun strings() = UiStrings(when (AppLanguage.read(app.getSharedPreferences("settings", 0))) {
        AppLanguage.CHINESE -> UiLanguage.Chinese
        AppLanguage.RUSSIAN -> UiLanguage.Russian
        AppLanguage.UKRAINIAN -> UiLanguage.Ukrainian
        else -> UiLanguage.English
    }, app)

    fun palette() = palette(if (app.getSharedPreferences("settings", 0).getBoolean("ui_dark_theme", true))
        UiTheme.Dark else UiTheme.Light)

    @JvmStatic fun initialize(context: android.app.Application) {
        app = context
        CameraViewingDiagnostics.initializeApp(app)
        prefs = app.getSharedPreferences("tablet_access", Context.MODE_PRIVATE)
        secrets = KeystoreSecretStore.tablet(app)
        windows = TabletWindows(app)
        timed = prefs.getBoolean("timed", false)
        hours = prefs.getInt("hours", 3).coerceIn(1, 24)
        widget = MotionRecordingWidgetSettings.read(prefs.all).let {
            if (prefs.contains("record_widget_y")) it else it.copy(y = .30f)
        }
        iconColor = prefs.getInt("widget_icon", android.graphics.Color.WHITE)
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                checkExpiry()
                if (session != null && intent.action != Intent.ACTION_SCREEN_OFF) render() else refreshWidget()
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_CONFIGURATION_CHANGED)
        })
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    secrets.get("lock")?.let { bytes ->
                        try {
                            TabletSession.decode(bytes)
                        } finally { bytes.fill(0) }
                    }
                }
                pin = saved?.first.orEmpty()
                session = saved?.second
                if (session != null) event("session_restored", "timed=true")
                ready = true
                checkExpiry()
                render()
            } catch (error: Exception) { problem("restore lock", error) }
            try {
                vin = withContext(Dispatchers.IO) {
                    secrets.get("vin")?.let { bytes ->
                        try { TabletVin.parse(bytes.decodeToString(), false) } finally { bytes.fill(0) }
                    }.orEmpty()
                }
            } catch (error: Exception) { problem("restore VIN", error) }
            finally { vinBusy = false }
        }
    }

    fun failure(operation: String, error: Throwable) {
        CameraViewingDiagnostics.failure(operation, "tablet", error, pin, prompt.code, vin)
    }

    fun notice(id: Int) = Toast.makeText(app, strings().resource(id), Toast.LENGTH_LONG).show()
    private fun problem(operation: String, error: Throwable) {
        failure(operation, error)
        notice(R.string.tablet_storage_error)
    }

    @JvmStatic fun connected(owner: WeatherRefreshAccessibilityService) {
        if (service != null && service !== owner) disconnected(service!!)
        service = owner
        checkExpiry()
        render()
    }

    @JvmStatic fun disconnected(owner: WeatherRefreshAccessibilityService) {
        if (service !== owner) return
        service = null
        if (session?.endsOnDisconnect() == true) end("service_disconnected") else render()
    }

    @JvmStatic fun power(known: Boolean, off: Boolean) {
        main.post {
            val next = known && !off
            if (powerOn != next) {
                powerOn = next
                refreshWidget()
            }
            if (session?.endsOnPower(known, off) == true) end("power_cycle")
        }
    }

    fun configure(useTimer: Boolean, duration: Int) {
        if (timed != useTimer || duration != hours) prompt.clear()
        timed = useTimer
        hours = duration.coerceIn(1, 24)
        prefs.edit().putBoolean("timed", timed).putInt("hours", hours).apply()
    }

    private fun persist(value: String, lock: TabletSession?) {
        if (value.isEmpty()) secrets.remove("lock") else {
            val bytes = TabletSession.encode(value, lock)
            try { secrets.put("lock", bytes) } finally { bytes.fill(0) }
        }
    }

    fun savePin(value: String): Boolean {
        if (!ready || session != null || (value.isNotEmpty() && !TabletSession.validPin(value))) return false
        try { persist(value, null) } catch (error: Exception) {
            problem("save PIN", error)
            return false
        }
        prompt.clear()
        pin = value
        return true
    }

    fun start(code: String?, fromWidget: Boolean = false) {
        val source = if (fromWidget) "widget" else "tab"
        val refusal = tabletLockRefusal(ready, session != null, pin,
            service != null && WeatherRefreshAccessibilityService.isConnected(), Settings.canDrawOverlays(app))
            ?: if (timed != (code != null) || code != prompt.code || prompt.widget != fromWidget)
                R.string.tablet_prompt_changed else null
        if (refusal != null) {
            event("refused", "source=$source reason=${app.resources.getResourceEntryName(refusal)}")
            notice(refusal)
            return
        }
        val next = TabletSession.start(System.currentTimeMillis(), if (timed) hours else null, code)
        if (timed) try { persist(pin, next) } catch (error: Exception) {
            event("refused", "source=$source reason=storage")
            problem("start timed lock", error)
            return
        }
        session = next
        event("session_started", "source=$source timed=$timed")
        prompt.clear()
        checkExpiry()
        render()
    }

    private fun submit(lock: TabletSession, value: String, byCode: Boolean): Boolean? {
        if (lock !== session) return false
        val now = System.currentTimeMillis()
        if (lock.expired(now)) { end("expired"); return false }
        if (!lock.canSubmit(byCode, now)) return false
        if (lock.verify(value, pin, byCode, now)) return if (end(if (byCode) "recovery" else "pin", byCode)) true else null
        if (!byCode && lock.canRecover) try { persist(pin, lock) }
        catch (error: Exception) { problem("persist PIN attempts", error) }
        return false
    }

    fun checkExpiry() {
        main.removeCallbacks(expiry)
        val lock = session ?: return
        val now = System.currentTimeMillis()
        if (lock.expired(now)) end("expired")
        else if (lock.canRecover) main.postDelayed(expiry, lock.until - now)
    }

    private fun end(reason: String, resetPin: Boolean = false): Boolean {
        val lock = session ?: return false
        if (lock.canRecover) try { persist(if (resetPin) "" else pin, null) }
        catch (error: Exception) {
            problem("clear timed lock", error)
            if (!lock.expired(System.currentTimeMillis())) return false
        }
        if (resetPin) pin = ""
        main.removeCallbacks(expiry)
        session = null
        event("session_ended", "reason=$reason")
        render()
        return true
    }

    @JvmStatic fun widgetsHidden() = hidden

    @Volatile private var guiding = false
    @JvmStatic fun guideActive() = guiding

    fun guideVisible(value: Boolean) {
        if (guiding == value) return
        guiding = value
        CameraHelperService.refreshGuideWidget()
        refreshWidget()
    }

    private fun render() {
        DeveloperMailbox.lockChanged()
        val lock = session
        val owner = service
        val active = lock != null && owner != null
        if (hidden != active) {
            hidden = active
            CameraHelperService.refreshTabletWidgets()
            UpdateHintRuntime.get(app).tabletVisibilityChanged()
        }
        refreshWidget()
        if (lock == null || owner == null) windows.dismiss()
        else windows.show(owner, lock, { value, code -> submit(lock, value, code) }) {
            if (session === lock) {
                event("cover_failed", "timed=${lock.canRecover}")
                notice(if (Settings.canDrawOverlays(app)) R.string.tablet_window_error else R.string.tablet_overlay_denied)
                windows.dismiss()
                // A transient window error cannot revoke a timed session. Retry on resume,
                // screen-on or service reconnection, without changing its original deadline.
                if (!lock.canRecover) end("window_error")
            }
        }
    }

    fun changeVin(read: Boolean) {
        if (vinBusy || session != null) return
        vinBusy = true
        scope.launch {
            try {
                vin = withContext(Dispatchers.IO) {
                    if (read) {
                        val value = TabletVin.read(app)
                        val bytes = value.toByteArray()
                        try { secrets.put("vin", bytes) } finally { bytes.fill(0) }
                        value
                    } else {
                        secrets.remove("vin")
                        ""
                    }
                }
            } catch (error: Exception) {
                failure(if (read) "read VIN" else "remove VIN", error)
                notice(if (read) R.string.tablet_vin_error else R.string.tablet_storage_error)
            } finally { vinBusy = false }
        }
    }

    @JvmStatic fun legacyCamera(window: AppBlindWindow, shown: Boolean) {
        if (::windows.isInitialized) windows.legacyCamera(window, shown)
    }

    @JvmStatic fun activityResumed() {
        if (session != null) {
            checkExpiry()
            if (session != null) render()
        }
    }

    fun showEditor(value: Boolean) { editing = value; refreshWidget() }

    fun refreshWidget() {
        windows.widget(ready && powerOn && !guiding && widget.enabled && !editing && session == null)
    }

    fun updateWidget(next: MotionRecordingWidgetSettings, color: Int = iconColor): Boolean {
        widget = next.copy(x = widget.x, y = widget.y).normalized()
        iconColor = color
        val editor = prefs.edit().putInt("widget_icon", color)
        for ((key, value) in widget.encode()) when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Float -> editor.putFloat(key, value)
        }
        editor.apply()
        refreshWidget()
        return true
    }

    fun savePosition(position: MotionRecordingWidgetSettings) {
        widget = widget.copy(x = position.x, y = position.y)
        prefs.edit().putFloat("record_widget_x", widget.x).putFloat("record_widget_y", widget.y).apply()
    }
}
