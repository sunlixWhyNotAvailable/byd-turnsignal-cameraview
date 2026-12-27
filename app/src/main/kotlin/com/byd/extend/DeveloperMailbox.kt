package com.byd.extend

import com.byd.extend.ui.*

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.lang.ref.WeakReference
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class MailBannerHold {
    private val sessions = mutableSetOf<Any>()
    val active get() = sessions.isNotEmpty()
    fun open(session: Any) = sessions.add(session) && sessions.size == 1
    fun close(session: Any) = sessions.remove(session) && sessions.isEmpty()
}

internal object DeveloperMailbox {
    private lateinit var ctx: Context
    private lateinit var store: MailStore
    private lateinit var exchange: MailExchange
    private lateinit var api: MailApi
    private val main = Handler(Looper.getMainLooper())
    private val local = Executors.newSingleThreadExecutor()
    private val network = Executors.newSingleThreadExecutor()
    private val eventsWorker = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean()
    private val again = AtomicBoolean()
    private val syncTrace=ThreadLocal<String>()
    private var runtimeAlive=false
    private var anchor=WeakReference<View>(null)
    private var uiVisible=false
    private var initialized=false
    private var refreshRequested=false
    private var refreshQueued=false
    var signupPending by mutableStateOf(false)
        private set
    private var userFetch=false
    @Volatile private var withdrawing=false
    private var changingConsent=false
    private var automaticBlocked=false
    private var stream: MailEvents?=null
    private var streamEpoch=-1L
    private var streamRevision=-1L
    private var eventsAdmitted=false
    private var eventsBlocked=false
    private var eventsRetryAt=0L
    private var syncRetryAt=0L
    private val eventsBackoff=MailBackoff()
    private val syncBackoff=MailBackoff()
    private val reconcileRequested=AtomicBoolean(true)
    private var connectedNetwork: Network?=null
    private var networkOnline = false
    private var observingDisplay=false
    private val conditions = MailConditions()
    private var bannerPending=false
    private val bannerRetry=MailBannerRetryPolicy()
    private var bannerAttempt: MailBannerPresentationAttempt?=null
    private var bannerBatch=emptyList<String>()
    private var bannerSequence=0L
    private var bannerGeneration=0L
    private var bannerWaitReason=""
    private val retrySync=Runnable { if (eligible() && online()) sync(automatic=true) }
    private val retryEvents=Runnable { openEvents() }
    private var dialogAnchor=WeakReference<View>(null)
    fun dialog(view: View?) { dialogAnchor=WeakReference(view) }
    private val retryQuota=Runnable { if (eligible()) sync(automatic=true) }
    var state by mutableStateOf<MailAccount?>(null)
        private set
    val id get() = state?.id.orEmpty()
    val nickname get() = state?.name.orEmpty()
    val vehicleDescription get() = state?.description.orEmpty()
    val active get() = state?.active==true && !withdrawing
    val announcements get() = state?.news==true
    val banner get() = state?.banner==true
    var ready by mutableStateOf(false)
        private set
    var controlPending by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set
    var letters by mutableStateOf(emptyList<MailLetter>())
        private set
    val unread get() = letters.count { !it.sent && !it.trash && !it.read }
    const val MAX_NICKNAME=80
    const val MAX_DESCRIPTION=160

    @JvmStatic fun initialize(context: Context) {
        if(initialized) return
        initialized=true
        ctx=context.applicationContext
        local.execute {
            try {
                store=MailStore(AndroidMailSql(ctx))
                api=MailApi(URL("https://api.sunlix-heim.com/v1"),"BYD-Extend/"+BuildConfig.VERSION_NAME,MailVault::open,::log)
                exchange=MailExchange(store,api,{ MailVault.seal(MailVehicle.read(ctx)) },::log)
                publish()
                main.post { ready=true; schedule() }
            } catch(e: Exception) { failed("storage",e) }
        }
    }

    private var networkObserver: ConnectivityManager.NetworkCallback? = null
    private fun observeNetwork(needed: Boolean) {
        if (needed == (networkObserver != null)) return
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        try {
            if (!needed) {
                networkObserver?.let(cm::unregisterNetworkCallback)
                networkObserver = null
                connectedNetwork = null
                networkOnline = false
                return
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                private fun changed() = main.post { if (networkObserver === this) networkChanged() }
                override fun onAvailable(network: Network) { changed() }
                override fun onLost(network: Network) { changed() }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { changed() }
            }
            cm.registerDefaultNetworkCallback(callback)
            networkObserver = callback
            connectedNetwork = cm.activeNetwork
            networkOnline = online()
        } catch (e: RuntimeException) { failed("wake-listeners",e) }
    }
    @JvmStatic fun runtime(value: Boolean) { runtimeAlive=value; schedule() }
    fun visible(view: View?,value: Boolean) {
        if (uiVisible==value && (!value || anchor.get()===view)) return
        uiVisible=value
        anchor=WeakReference(if(value) view else null)
        schedule()
    }
    private fun eligible() = initialized && ready && conditions.exchange

    // Called on the main thread from Extend's existing physical display observation.
    @JvmStatic fun displayAvailable(available: Boolean) {
        if (conditions.display == available) return
        conditions.display = available
        schedule()
    }

    @JvmStatic fun reverseEvent(kind: String, id: Int) {
        main.post {
            if (conditions.reverseEvent(kind, id)) requestBanner()
        }
    }

    @JvmStatic fun lockChanged() {
        if (initialized) requestBanner()
    }

    private fun observeDisplay() {
        if (!initialized) return
        conditions.running = runtimeAlive || uiVisible
        val needed = conditions.running && (active || controlPending)
        observeNetwork(needed)
        if (observingDisplay == needed) return
        observingDisplay = needed
        UpdateHintRuntime.get(ctx).observeMailDisplay(needed)
    }

    private fun online(): Boolean {
        val cm=ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
    }
    private fun networkChanged() {
        val now=ctx.getSystemService(ConnectivityManager::class.java).activeNetwork
        val connected = online()
        if(now==connectedNetwork && connected==networkOnline) return
        connectedNetwork=now
        networkOnline=connected
        stopEvents("network-change")
        eventsAdmitted=false
        reconcileRequested.set(true)
        schedule()
    }
    private fun schedule() {
        observeDisplay()
        if(eligible() && observingDisplay) {
            requestBanner()
            if(online()) {
                if (!eventsAdmitted) sync(automatic=true) else openEvents()
            }
        } else if(initialized) {
            stopEvents("lifecycle")
            reconcileRequested.set(true)
            eventsAdmitted=false
            main.removeCallbacks(retrySync)
            main.removeCallbacks(retryQuota)
            cancelBanner()
        }
    }
    private fun settings() = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun language() = UiStrings(when (AppLanguage.read(settings())) {
        AppLanguage.UKRAINIAN -> UiLanguage.Ukrainian
        AppLanguage.RUSSIAN -> UiLanguage.Russian
        AppLanguage.CHINESE -> UiLanguage.Chinese
        else -> UiLanguage.English
    }, ctx)
    fun waitMillis(now: Long) = ((state?.sendAfter ?: 0)-now).coerceAtLeast(0)
    private fun publish() {
        val account=store.account()
        val messages=store.visible()
        val pending=store.firstControl()!=null
        val pendingBanner=store.pendingBanner().isNotEmpty()
        main.post {
            controlPending=pending
            state=account; letters=messages
            bannerPending=pendingBanner
            observeDisplay()
            if(stream!=null && (account?.epoch!=streamEpoch || account.revision!=streamRevision || account.server.blocked || !active || pending)) {
                stopEvents("account-change")
                if(!active || pending) eventsAdmitted=false
            }
            if(!active || !banner || controlPending || bannerBatch.any { id -> messages.none { it.id==id && !it.read && !it.trash } }) cancelBanner()
            main.removeCallbacks(retryQuota)
            val deadline=when {
                account==null || !account.active -> 0L
                account.revision==0L -> account.registerAfter
                messages.any { it.delivery=="queued" && !it.trash } -> account.sendAfter
                else -> 0L
            }
            val delay=deadline-System.currentTimeMillis()
            if(delay>0 && eligible()) main.postDelayed(retryQuota,delay+100L)
            if(eventsAdmitted && !running.get()) openEvents()
        }
    }
    private fun refreshed() {
        synchronized(this) {
            refreshRequested=true
            if(refreshQueued) return
            refreshQueued=true
        }
        local.execute {
            try {
                while(true) {
                    synchronized(this) { refreshRequested=false }
                    publish()
                    main.post { requestBanner() }
                    synchronized(this) { if (!refreshRequested) { refreshQueued=false; return@execute } }
                }
            } catch(e: Exception) { synchronized(this) { refreshQueued=false }; failed("refresh",e) }
        }
    }

    // Keep sync, unread counts and delivery acknowledgements independent of presentation.
    private val guide = MailBannerHold()

    fun openGuide(session: Any) {
        if (guide.open(session)) {
            cancelBanner()
            TabletAccess.guideVisible(true)
        }
    }

    fun closeGuide(session: Any) {
        if (guide.close(session)) {
            TabletAccess.guideVisible(false)
            requestBanner()
        }
    }

    private fun bannerReady() = eligible() && active && banner && !controlPending &&
        !changingConsent && state?.server?.blocked == false &&
        conditions.canShow(guide.active, !TabletAccess.ready || TabletAccess.session != null)

    private fun cancelBanner() {
        bannerGeneration++
        bannerAttempt?.let { bannerRetry.cancel(it.resultId) }
        bannerAttempt=null; bannerBatch=emptyList()
        MailBanner.dismiss(animated=false)
        observeDisplay()
    }
    private fun requestBanner() {
        observeDisplay()
        if(!bannerPending && bannerAttempt==null) return
        if(!bannerReady()) {
            val reason="guide=${guide.active} eligible=${eligible()} active=$active enabled=$banner control=$controlPending changing=$changingConsent reverse=${conditions.reverse}"
            if(reason!=bannerWaitReason) { bannerWaitReason=reason; log("stage=banner/deferred $reason") }
            cancelBanner(); return
        }
        bannerWaitReason=""
        if(bannerAttempt!=null) return
        val generation=bannerGeneration
        local.execute {
            try {
                val batch=store.pendingBanner()
                main.post {
                    if(generation!=bannerGeneration || batch.isEmpty() || !bannerReady() || bannerAttempt!=null) return@post
                    if (batch.any { item -> letters.none { it.id == item.id && !it.trash && !it.read } }) return@post
                    bannerBatch=batch.map { it.id }
                    val attempt=bannerRetry.begin(++bannerSequence)
                    bannerAttempt=attempt
                    showBanner(batch,attempt)
                }
            } catch(e: Exception) { failed("banner/pending",e) }
        }
    }
    private fun showBanner(batch: List<MailLetter>, attempt: MailBannerPresentationAttempt) {
        if(!bannerRetry.isCurrent(attempt) || !bannerReady()) { cancelBanner(); return }
        fun finished(shown: Boolean) {
            if(!bannerRetry.isCurrent(attempt)) return
            if(shown) {
                bannerRetry.cancel(attempt.resultId)
                bannerAttempt=null; bannerBatch=emptyList()
                requestBanner()
            } else {
                log("stage=banner/failed messages=${batch.joinToString(",") { it.id }} attempt=${attempt.number} pending=true")
                val retry=bannerRetry.technicalFailure(attempt)
                bannerAttempt=retry?.attempt
                if(retry!=null && bannerReady()) main.postDelayed({
                    if(bannerRetry.isCurrent(retry.attempt)) showBanner(batch,retry.attempt)
                },retry.delayMs)
                // After bounded retries, keep durable pending state until the next readiness event.
            }
        }
        try { MailBanner.show(ctx,dialogAnchor.get() ?: anchor.get(),language(),settings().getBoolean("ui_dark_theme", true),batch,
            allowed={ bannerRetry.isCurrent(attempt) && bannerReady() },
            shown={
                if(bannerRetry.attached(attempt)) {
                    val ids=batch.map { it.id }
                    log("stage=banner/shown messages=${ids.joinToString(",")} attempt=${attempt.number}")
                    local.execute {
                        try { store.bannerShown(ids); publish() }
                        catch(e: Exception) { failed("banner/save-shown",e) }
                    }
                }
            }, finished=::finished)
        } catch(e: RuntimeException) { failed("banner/create",e); finished(false) }
    }
    private fun stopEvents(reason: String) {
        main.removeCallbacks(retryEvents)
        stream?.let { log("stage=events/cancel stream=${it.streamId} reason=$reason"); it.cancel() }
        stream=null
    }
    private fun openEvents() {
        if(!eligible() || !online() || !active || controlPending || changingConsent || !eventsAdmitted || eventsBlocked || automaticBlocked || stream!=null || running.get() || reconcileRequested.get()) return
        val wait=eventsRetryAt-MailEvents.monotonic()
        if(wait>0) { main.removeCallbacks(retryEvents); main.postDelayed(retryEvents,wait); return }
        val account=state ?: return
        local.execute {
            try {
                if(!store.valid(account)) return@execute
                val next=api.events(account)
                main.post {
                    if(!eligible() || !online() || !active || controlPending || changingConsent || !eventsAdmitted || eventsBlocked || automaticBlocked || stream!=null || running.get() || reconcileRequested.get() ||
                        state?.epoch!=account.epoch || state?.revision!=account.revision) { next.cancel(); return@post }
                    stream=next; streamEpoch=account.epoch; streamRevision=account.revision
                    eventsWorker.execute {
                        var error: Exception?=null
                        try { next.read { signal -> main.post {
                            if(stream===next && active && !withdrawing) {
                                log("stage=sync/signal stream=${signal.streamId} message=${signal.messageId}")
                                sync(automatic=true)
                            }
                        } } } catch(e: Exception) { error=e }
                        val failure=error
                        main.post {
                            if(stream===next) {
                                stream=null
                                if(failure!=null) eventsFailed(next,failure)
                            }
                        }
                    }
                }
            } catch(e: Exception) { main.post { eventsFailed(null,e) } }
        }
    }
    private fun eventsFailed(previous: MailEvents?, error: Exception) {
        failed("events",error)
        val f=error as? MailFailure
        when {
            f?.reason=="invalid_credentials" || f?.status==401 -> { automaticBlocked=true; eventsBlocked=true }
            f?.status in setOf(400,404,405) -> eventsBlocked=true
            f?.reason in setOf("revision_conflict","consent_inactive") -> {
                eventsAdmitted=false; reconcileRequested.set(true); sync(automatic=true)
            }
            else -> {
                val stable=previous?.readyAt?.takeIf { it>0 }?.let { MailEvents.monotonic()-it } ?: 0
                val wait=maxOf(f?.waitSeconds ?: 0,if(f?.reason in setOf("mailbox_blocked","exchange_paused")) 60 else 0)
                val delay=eventsBackoff.next(wait,stable)
                eventsRetryAt=MailEvents.monotonic()+delay
                log("stage=events/retry delayMs=$delay reason=${f?.reason ?: error.javaClass.simpleName}")
                if(f?.reason !in setOf("network","eof","handshake_timeout","idle_timeout","frame_timeout","temporarily_unavailable","internal_error","server_restart","stream_limit")) {
                    eventsAdmitted=false; reconcileRequested.set(true)
                    syncRetryAt=eventsRetryAt
                    main.removeCallbacks(retrySync)
                    if(eligible() && online()) main.postDelayed(retrySync,delay)
                } else if(eligible() && online()) main.postDelayed(retryEvents,delay)
            }
        }
    }
    fun receive() { userFetch=true; automaticBlocked=false; eventsBlocked=false; sync() }
    private fun sync(automatic: Boolean=false, receiptsOnly: Boolean=false) {
        if(!ready || (state==null && !signupPending) || (automatic && !eligible())) return
        if(!online()) return
        if(automatic && automaticBlocked) return
        val delay=syncRetryAt-MailEvents.monotonic()
        if(delay>0) { main.removeCallbacks(retrySync); main.postDelayed(retrySync,delay); return }
        if(!running.compareAndSet(false,true)) { again.set(true); return }
        main.removeCallbacks(retrySync)
        busy=true
        val trace="sync=${UUID.randomUUID()} stream=${stream?.streamId.orEmpty()}"
        network.execute {
            syncTrace.set(trace)
            log("stage=sync/start automatic=$automatic")
            var count=0
            var error: Exception?=null
            var warning: MailFailure?=null
            val reconcile=reconcileRequested.getAndSet(false)
            try {
                val allowed = { !automatic || conditions.exchange }
                if (allowed()) count = exchange.sync(::refreshed, { warning=it; failed("exchange",it) },
                    { !withdrawing && allowed() }, reconcile, receiptsOnly, allowed)
            } catch(e: Exception) { error=e; failed("exchange",e); if(reconcile) reconcileRequested.set(true) }
            finally {
                if (count > 0) mailLog(ctx, "stage=receive count=$count", ordinary = true)
                log("stage=sync/end received=$count failed=${error!=null} warning=${warning?.reason.orEmpty()}")
                syncTrace.remove()
                refreshed()
                main.post {
                    running.set(false); busy=false
                    if(error==null && warning==null) status=if(userFetch && count==0) language().resource(R.string.mail_no_new) else ""
                    userFetch=false
                    if(error==null && eligible()) { eventsAdmitted=true; syncBackoff.reset(); syncRetryAt=0; openEvents() }
                    val failure=error
                    if(failure!=null && !automaticBlocked && eligible()) {
                        val f=failure as? MailFailure
                        val wait=maxOf(f?.waitSeconds ?: 0,if(f?.reason in setOf("mailbox_blocked","exchange_paused","receiving_paused")) 60 else 0)
                        val retry=syncBackoff.next(wait)
                        syncRetryAt=MailEvents.monotonic()+retry
                        log("stage=sync/retry delayMs=$retry reason=${f?.reason ?: failure.javaClass.simpleName}")
                        if(online()) main.postDelayed(retrySync,retry)
                    }
                    if(again.getAndSet(false) && eligible()) sync(automatic=true)
                }
            }
        }
    }
    private fun edit(stage: String, syncAfter: Boolean=true, work: ()->Unit) {
        if(stage in setOf("registration","subscription")) {
            changingConsent=true
            eventsBlocked=false
            stopEvents(stage); eventsAdmitted=false; cancelBanner()
        }
        if(stage in setOf("read-local","folder","purge","banner")) cancelBanner()
        local.execute {
            try {
                work()
                if (stage in setOf("registration", "subscription", "banner"))
                    mailLog(ctx, "stage=$stage saved=true", ordinary = true)
                publish()
                main.post { changingConsent=false; if(syncAfter) { automaticBlocked=false; sync() }; requestBanner() }
            } catch(e: Exception) { main.post { changingConsent=false }; failed(stage,e) }
        }
    }
    fun confirmProfile(name: String, description: String, initialNews: Boolean) {
        if(!ready || signupPending || !MailStore.validText(name,MAX_NICKNAME) ||
            '\u0000' in description || description.codePointCount(0,description.length)>MAX_DESCRIPTION) return
        signupPending=true
        edit("registration") {
            try {
                if(store.account()==null) {
                    val vehicle=MailVehicle.read(ctx)
                    store.register(UUID.randomUUID().toString(),MailVault.seal(MailVault.newSecret()),MailVault.seal(vehicle),
                        name.trim(),description.trim(),initialNews)
                } else store.consent(true)
                main.post { status="" }
            } finally { main.post { signupPending=false } }
        }
    }
    fun revoke(saved: ()->Unit) {
        if(withdrawing) return
        withdrawing=true
        stopEvents("withdraw"); eventsAdmitted=false; cancelBanner()
        syncRetryAt=0
        local.execute {
            try {
                store.consent(false)
                mailLog(ctx, "stage=withdraw saved=true", ordinary = true)
                publish()
                main.post {
                    withdrawing=false; automaticBlocked=false
                    status=""; saved(); sync()
                }
            } catch(e: Exception) { main.post { withdrawing=false }; failed("withdraw",e) }
        }
    }
    fun setNewsEnabled(value: Boolean) = edit("subscription") { if(store.account()?.active==true) store.consent(true,value) }
    fun setBannerEnabled(value: Boolean) = edit("banner",false) { store.banner(value) }
    fun setRead(ids: Set<String>,value: Boolean) = edit("read-local",false) {
        if (store.setRead(ids,value)) main.post {
            if (active && eligible()) sync(automatic=true, receiptsOnly=eventsAdmitted && !controlPending)
        }
    }
    fun trash(ids: Set<String>,value: Boolean) = edit("folder") { store.folder(ids,if(value) "trash" else "restore") }
    fun deleteFromTrash(ids: Set<String>) = edit("purge") { store.folder(ids,"purge") }
    var pendingDraft by mutableStateOf<String?>(null)
        private set

    fun send(draft: MailDraft) {
        if(pendingDraft!=null) return
        pendingDraft=draft.requestId
        local.execute {
            try {
                val now=System.currentTimeMillis()
                val queued=store.enqueue(draft,now)
                publish()
                if(queued) {
                    log("stage=send/queued")
                    main.post { status=""; automaticBlocked=false; sync() }
                } else {
                    val account=store.account()
                    val reason=when {
                        account?.active!=true -> MailFailure("queue-send","consent_inactive")
                        account.sendAfter>now -> MailFailure("queue-send","send_quota",
                            waitSeconds=(account.sendAfter-now+999)/1000)
                        !MailStore.validText(draft.subject,200) || !MailStore.validText(draft.body,4000) ->
                            MailFailure("queue-send","invalid_draft")
                        else -> MailFailure("queue-send","draft_conflict")
                    }
                    failed("queue-send",reason)
                }
            } catch(e: Exception) { failed("queue-send",e) }
            finally { main.post { pendingDraft=null } }
        }
    }

    private fun log(event: String) {
        val failure = event.startsWith("stage=version/deferred")
        if (!failure && !DiagnosticLogPolicy.extended()) return
        mailLog(ctx,"$event ${syncTrace.get().orEmpty()} utc=${java.time.Instant.now()} elapsedMs=${MailEvents.monotonic()}", ordinary = failure)
    }
    private fun failed(stage: String, e: Exception) {
        val f=e as? MailFailure
        val stack=mailFailureDetails(e)
        mailLog(ctx, "stage=${f?.stage ?: stage} reason=${f?.reason ?: "local_error"} http=${f?.status ?: 0} request=${f?.request.orEmpty()} waitSeconds=${f?.waitSeconds ?: 0} ${f?.detail.orEmpty()} causes=$stack", ordinary = true)
        val l=language()
        val message=f?.sendRejection?.let { l.mailRejection(it) } ?: when(f?.reason) {
            "invalid_draft" -> l.resource(R.string.mail_invalid_draft)
            "draft_conflict" -> l.resource(R.string.mail_draft_conflict)
            "dilink_empty" -> l.resource(R.string.mail_dilink_empty)
            "dilink_denied" -> l.resource(R.string.mail_dilink_denied)
            "dilink_unavailable" -> l.resource(R.string.mail_dilink_unavailable)
            "network" -> l.resource(R.string.mail_network)
            "consent_inactive" -> l.resource(R.string.mail_consent_inactive)
            "invalid_credentials" -> l.resource(R.string.mail_invalid_credentials)
            "mailbox_blocked" -> l.resource(R.string.mail_blocked)
            "receiving_paused" -> l.resource(R.string.mail_receiving_paused)
            "exchange_paused" -> l.resource(R.string.mail_exchange_paused)
            "send_quota","registration_quota" -> l.resource(R.string.mail_retry_in)+" ${f.waitSeconds} s"
            else -> l.resource(R.string.mail_error)+" · "+(f?.reason ?: e.javaClass.simpleName) +
                (f?.status?.takeIf { it>0 }?.let { " (HTTP $it)" }.orEmpty())
        }
        main.post {
            if (f?.blocksAutomaticMail(stage.startsWith("events")) == true) automaticBlocked=true
            status=message
        }
    }
}
