package com.byd.extend

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID

internal class MailFailure(val stage: String, val reason: String, val status: Int = 0,
    val request: String = "", val waitSeconds: Long = 0, cause: Throwable? = null, val detail: String = "") :
    IOException("$stage: $reason (HTTP $status; request $request)", cause) {
    val sendRejection: String? get() = if (stage != "send") null else when {
        status == 400 && reason == "invalid_request" -> reason
        status == 404 && reason == "message_not_available" -> reason
        status == 409 && reason == "request_id_conflict" -> reason
        else -> null
    }

    fun blocksAutomaticMail(events: Boolean) = sendRejection == null &&
        ((!events && status in setOf(400,401,405,413,415)) ||
            reason in setOf("invalid_credentials","mailbox_id_taken","vehicle_mismatch","app_mismatch","request_id_conflict"))
}

internal fun mailHttpFailure(input: java.io.InputStream?, header: (String)->String?, stage: String, request: String, code: Int): MailFailure {
    val raw = input?.bufferedReader(Charsets.UTF_8)?.use { reader ->
        val chars = CharArray(8192)
        var used = 0
        while (used < chars.size) {
            val n = reader.read(chars, used, chars.size-used)
            if (n <= 0) break
            used += n
        }
        String(chars, 0, used)
    }.orEmpty()
    val json = runCatching { JSONObject(raw) }.getOrNull()
    val reason = json?.optString("error")?.takeIf { it.matches(Regex("[A-Za-z_]{1,64}")) } ?: "http_error"
    val retry = header("Retry-After")
    val delay = retry?.toLongOrNull() ?: runCatching {
        (java.time.ZonedDateTime.parse(retry, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli()-System.currentTimeMillis()+999)/1000
    }.getOrDefault(0)
    fun headerValue(name: String) = header(name)?.take(128)?.replace(Regex("[^A-Za-z0-9 /;=._:-]"), "_").orEmpty()
    return MailFailure(stage, reason, code, request, maxOf(0, delay, json?.optLong("retryAfterSeconds", 0) ?: 0),
        detail = "json=${json!=null} contentType=${headerValue("Content-Type")} cfRay=${headerValue("CF-Ray")}")
}

internal fun HttpURLConnection.setMailMethod(method: String) {
    requestMethod = method
    if (method == "GET" && url.path.endsWith("/messages")) setRequestProperty("X-Mail-Features","threads-v1")
}

private fun JSONObject.requireMessageId(key: String): String {
    val id = get(key)
    require(id is String && id.matches(mailMessageId)) { "Invalid $key" }
    return id
}

internal fun JSONObject.incomingLetters(): List<MailIncoming> {
    val messages=getJSONArray("messages")
    require(messages.length()<=100) { "Invalid mail page size" }
    return (0 until messages.length()).map { i ->
        val m=messages.getJSONObject(i)
        val id=m.requireMessageId("messageId")
        require(m.has("replyToMessageId") == m.has("threadId")) { "Incomplete mail thread" }
        val parent = if (m.isNull("replyToMessageId")) null else m.requireMessageId("replyToMessageId")
        val root = if (m.isNull("threadId")) null else m.requireMessageId("threadId")
        require(if (parent == null) root == null || root == id else root != null) { "Invalid mail thread" }
        val subject=m.getString("subject")
        val body=m.getString("body")
        val kind=m.getString("kind")
        require(MailStore.validText(subject,200) && MailStore.validText(body,4000) &&
            kind in setOf("direct","announcement")) { "Invalid mail item" }
        MailIncoming(id,Instant.parse(m.getString("createdAt")).toEpochMilli(),subject,body,kind=="announcement",parent,root)
    }
}

internal class MailApi(private val base: URL, private val userAgent: String, private val decrypt: (String)->String,
    private val log: (String)->Unit = {}) {
    init {
        require(base.protocol == "https" || (base.protocol == "http" && base.host in setOf("127.0.0.1","localhost")))
    }
    private fun call(a: MailAccount, stage: String, method: String, suffix: String = "", revision: Boolean = false,
        data: JSONObject? = null): JSONObject {
        val request = UUID.randomUUID().toString()
        val connection = URL("$base/mailboxes/${UUID.fromString(a.id)}$suffix").openConnection() as HttpURLConnection
        var phase="connect"
        var httpStatus=0
        val began=MailEvents.monotonic()
        try {
            log("stage=$stage/request request=$request revision=${a.revision}"+
                if(stage=="send") " outgoing=${data?.optString("requestId").orEmpty()}" else "")
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 6000
            connection.readTimeout = 8000
            connection.setMailMethod(method)
            connection.setRequestProperty("User-Agent",userAgent)
            connection.setRequestProperty("Accept","application/json")
            connection.setRequestProperty("X-Request-Id",request)
            connection.setRequestProperty("Authorization","Bearer ${decrypt(a.credential)}")
            if (revision) connection.setRequestProperty("X-Consent-Revision",a.revision.toString())
            if (data != null) {
                connection.doOutput = true
                val bytes=data.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.setRequestProperty("Content-Type","application/json")
                phase="write"
                connection.outputStream.use { it.write(bytes) }
            }
            phase="response"
            val code = connection.responseCode
            httpStatus=code
            if (code !in 200..299) {
                throw mailHttpFailure(connection.errorStream,connection::getHeaderField,stage,request,code)
            }
            phase="decode"
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                // A full v1 page fits even when every Unicode character is JSON-escaped.
                val text=StringBuilder()
                val buffer=CharArray(8192)
                while (true) {
                    val count=reader.read(buffer)
                    if (count<0) break
                    if (text.length+count>8*1024*1024) throw MailFailure(stage,"response_too_large",code,request)
                    text.append(buffer,0,count)
                }
                JSONObject(text.toString()).also { json ->
                    when (stage) {
                        "register","state","consent" -> require((code==200 || (stage=="register" && code==201)) &&
                            json.getString("mailboxId")==a.id && json.getLong("revision")>0 &&
                            json.get("active") is Boolean && json.get("announcements") is Boolean && json.get("blocked") is Boolean)
                        "ack","read","folder" -> require(json.getBoolean("ok"))
                        "send" -> {
                            require(code == 201 || code == 200)
                            json.requireMessageId("messageId")
                        }
                    }
                    log("stage=$stage/response request=$request http=$code durationMs=${MailEvents.monotonic()-began}")
                }
            }
        } catch(e: MailFailure) { throw e }
        catch(e: Exception) { throw MailFailure("$stage/$phase", if (e is IOException) "network" else "invalid_response", httpStatus,request,cause=e) }
        finally { connection.disconnect() }
    }

    private fun JSONObject.mailState() = MailServerState(getLong("revision"),getBoolean("active"),
        getBoolean("announcements"),getBoolean("blocked"))

    fun register(a: MailAccount, version: String) = call(a,"register","PUT",data=JSONObject()
        .put("appId",MAIL_APP_ID).put("appVersion",version)
        .put("nickname",a.name).put("description",a.description).put("consent",true).put("dilinkId",decrypt(a.binding))
        .also { data ->
            if (a.revision==0L) a.initialNews?.let { data.put("announcements",it) }
        }).mailState()
    fun state(a: MailAccount) = call(a,"state","GET").mailState()
    fun consent(a: MailAccount, c: MailControl) = call(a,"consent","PUT","/consent",data=JSONObject()
        .put("previousRevision",a.revision).put("active",c.active).put("announcements",c.news)).mailState()
    fun fetch(a: MailAccount) = call(a,"receive","GET","/messages?limit=50"+if (a.cursor.isEmpty()) "" else "&cursor="+URLEncoder.encode(a.cursor,"UTF-8"),true)
    fun ack(a: MailAccount, ids: List<String>) = call(a,"ack","POST","/ack",true,JSONObject().put("messageIds",JSONArray(ids)))
    fun read(a: MailAccount, ids: List<String>) = call(a,"read","POST","/read",true,JSONObject().put("messageIds",JSONArray(ids)))
    fun folder(a: MailAccount, ops: List<MailFolderOp>) = call(a,"folder","POST","/folder",true,
        JSONObject().put("messageIds",JSONArray(ops.map { it.serverId }.distinct())).put("action",ops.first().action))
    fun send(a: MailAccount, letter: MailLetter) = call(a,"send","POST","/messages",true,letter.submission())
    fun events(a: MailAccount) = MailEvents(URL("$base/mailboxes/${UUID.fromString(a.id)}/events"),
        userAgent,decrypt(a.credential),a.revision,log)
}

internal fun MailLetter.submission() = JSONObject().put("requestId",id).put("subject",subject).put("body",body).also {
    // Preserve the exact legacy request for letters queued before version reporting.
    if (appId.isNotEmpty() || appVersion.isNotEmpty()) it.put("appId",appId).put("appVersion",appVersion)
    if (threadsV1) it.put("replyToMessageId",replyToMessageId ?: JSONObject.NULL)
}

internal class MailExchange(private val store: MailStore,private val api: MailApi,
    private val readSealedBinding: ()->String, private val log: (String)->Unit = {}) {
    private var versionRetryAt = 0L

    private fun reportVersion(a: MailAccount, stateChecked: Boolean, mailAllowed: ()->Boolean, changed: ()->Unit) {
        if (a.lastReportedVersion == store.appVersion || MailEvents.monotonic() < versionRetryAt) return
        fun allowed() = mailAllowed() && store.valid(a)
        try {
            if (!allowed()) return
            if (!stateChecked) {
                val state=api.state(a)
                if (state!=a.server || state.news!=a.news || !state.active) {
                    store.reconcile(state)
                    changed()
                }
                if (state.blocked) throw MailFailure("version/state","mailbox_blocked")
                if (!state.active || !allowed()) return
            }
            val binding = a.binding.ifEmpty { readSealedBinding() }
            if (!allowed()) return
            val result = api.register(a.copy(binding=binding),store.appVersion)
            store.versionReported(a,binding,result)
            changed()
            if (result.blocked) throw MailFailure("version/register","mailbox_blocked")
        } catch (e: Exception) {
            val f = e as? MailFailure
            if (f?.reason in setOf("invalid_credentials","mailbox_blocked","consent_inactive","app_mismatch")) throw e
            // Metadata failures must not interrupt the existing mailbox or retry on every SSE signal.
            versionRetryAt = if (f?.status in setOf(400,409,413,415)) Long.MAX_VALUE
                else MailEvents.monotonic() + maxOf(60L,f?.waitSeconds ?: 0L).coerceAtMost(86_400L)*1000
            log("stage=version/deferred reason=${f?.reason ?: "local_error"} http=${f?.status ?: 0} "+
                "request=${f?.request.orEmpty()} ${f?.detail.orEmpty()} causes=${mailFailureDetails(e)}")
        }
    }

    fun sync(changed: ()->Unit, warning: (MailFailure)->Unit, mailAllowed: ()->Boolean,
        reconcile: Boolean = false, receiptsOnly: Boolean = false, running: () -> Boolean = { true }): Int {
        var received=0
        var conflicts=0
        var checkState=reconcile
        var verifiedEpoch: Long? = null
        while (true) {
            if (!running()) return received
            val a=store.account() ?: return received
            val control=store.firstControl()
            try {
                if (!mailAllowed() && control?.active != false) return received
                if (a.revision==0L) {
                    // A register reply may have been lost before an offline withdrawal.
                    if (control!=null && !control.active) {
                        try { store.reconcile(api.state(a)) }
                        catch(e: MailFailure) {
                            if (e.reason!="invalid_credentials") throw e
                            when {
                                !a.registerAttempted -> store.completeControl(control,null)
                                a.active && a.registerAfter<=System.currentTimeMillis() -> {
                                    // Explicit renewal also resolves a registration whose response was lost.
                                    store.registered(api.register(a,store.appVersion))
                                }
                                else -> return received // Keep withdrawal until a later state check confirms it.
                            }
                        }
                        continue
                    }
                    if (!a.active || a.registerAfter>System.currentTimeMillis()) return received
                    if (!store.registering(a)) continue
                    val registered=api.register(a,store.appVersion)
                    store.registered(registered)
                    changed()
                    checkState=false
                    if (registered.blocked && store.firstControl()?.active!=false) throw MailFailure("register","mailbox_blocked")
                    continue
                }
                if (control!=null) {
                    verifiedEpoch=null
                    val result=api.consent(a,control)
                    store.completeControl(control,result)
                    changed()
                    continue
                }
                if (checkState || a.server.blocked) {
                    checkState=false
                    val s=api.state(a)
                    store.reconcile(s)
                    changed()
                    if (s.blocked) throw MailFailure("state","mailbox_blocked")
                    if (s.active) verifiedEpoch=store.account()?.epoch
                    continue
                }
                if (!mailAllowed() || !store.valid(a)) return received
                // Drain withdrawals and verify the server grant before reporting a changed version.
                // A queued letter may carry an older version and must keep its original request body.
                if (!receiptsOnly || reconcile) {
                    reportVersion(a,verifiedEpoch==a.epoch,mailAllowed,changed)
                    if (!mailAllowed()) return received
                    if (!store.valid(a)) continue
                }
                fun deliver(ids: List<String>, read: Boolean) {
                    if (!mailAllowed() || !store.valid(a)) return
                    try {
                        if (read) {
                            api.read(a,ids); store.finishReads(ids)
                            log("stage=read/stored count=${ids.size}")
                        } else {
                            api.ack(a,ids); store.acknowledged(ids)
                            log("stage=ack/stored messages=${ids.joinToString(",")}")
                        }
                    } catch (e: MailFailure) {
                        if (e.reason!="message_not_available") throw e
                        // The server rejects the entire batch if one delivery is unavailable.
                        if (ids.size > 1) {
                            for (id in ids) deliver(listOf(id), read)
                        } else {
                            store.unavailable(ids.single())
                            warning(e)
                        }
                    }
                }
                fun flushReceipts(read: Boolean) {
                    while (mailAllowed() && store.valid(a)) {
                        val ids = if (read) store.pendingReads() else store.ackIds()
                        if (ids.isEmpty()) break
                        deliver(ids, read)
                    }
                }
                flushReceipts(read=false)
                if (!mailAllowed()) return received
                if (!store.valid(a)) continue
                if (receiptsOnly && !reconcile) {
                    flushReceipts(read=true)
                    return received
                }
                val page=api.fetch(a)
                check(page.getLong("revision")==a.revision)
                val items=page.incomingLetters()
                val next=page.getString("nextCursor")
                val more=page.getBoolean("hasMore")
                check(!more || (next!=a.cursor && items.isNotEmpty()))
                if (!mailAllowed()) return received
                val accepted=store.acceptPage(a,items,next)
                received+=accepted
                log("stage=receive/stored messages=${items.joinToString(",") { it.id }} added=$accepted more=$more revision=${a.revision}")
                if(items.isNotEmpty()) changed()
                flushReceipts(read=false)
                if(more || !store.valid(a)) continue
                while(mailAllowed() && store.valid(a) && (store.account()?.sendAfter ?: 0)<=System.currentTimeMillis()) {
                    val out=store.outgoing() ?: break
                    try {
                        val receipt=api.send(a,out)
                        store.receipt(a,out.id,receipt.getString("messageId"),Instant.parse(receipt.getString("createdAt")).toEpochMilli())
                        log("stage=send/stored outgoing=${out.id} message=${receipt.getString("messageId")}")
                        changed()
                    } catch(e: MailFailure) {
                        val rejected = e.sendRejection
                        when {
                            rejected!=null -> store.reject(out.id,rejected)
                            e.status==429 -> store.cooldown(false,System.currentTimeMillis()+maxOf(1,e.waitSeconds)*1000)
                            e.reason=="receiving_paused" -> store.cooldown(false,System.currentTimeMillis()+maxOf(60,e.waitSeconds)*1000)
                            e.reason=="request_id_conflict" || e.status==400 || e.status==413 -> store.reject(out.id,"held")
                            else -> throw e
                        }
                        changed()
                        warning(e)
                        if (rejected == null) break
                    }
                }
                while(mailAllowed() && store.valid(a)) {
                    val batch=store.folderBatch()
                    if (batch.isEmpty()) break
                    try {
                        api.folder(a,batch)
                        store.finishFolder(batch)
                    } catch(e: MailFailure) {
                        if(e.reason!="message_not_available") throw e
                        for(op in batch) {
                            if (!mailAllowed() || !store.valid(a)) break
                            try { api.folder(a,listOf(op)) }
                            catch(single: MailFailure) { if(single.reason!="message_not_available") throw single; warning(single) }
                            store.finishFolder(listOf(op))
                        }
                    }
                }
                flushReceipts(read=true)
                return received
            } catch(e: MailFailure) {
                if(e.reason=="registration_quota" && e.status==429) {
                    store.cooldown(true,System.currentTimeMillis()+maxOf(1,e.waitSeconds)*1000)
                    changed()
                }
                if(e.reason=="revision_conflict" && conflicts++<2) {
                    store.reconcile(api.state(a))
                    changed()
                    continue
                }
                if(e.reason=="consent_inactive" && store.firstControl()==null) {
                    store.reconcile(api.state(a))
                    changed()
                }
                throw e
            }
        }
    }
}
