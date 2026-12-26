package com.byd.extend

import java.util.UUID

internal const val MAIL_APP_ID = "byd-extend"
internal val mailMessageId = Regex("[1-9][0-9]{0,17}")

internal interface MailSql {
    fun exec(sql: String, vararg args: String)
    fun rows(sql: String, vararg args: String): List<List<String>>
    fun <T> atomic(work: () -> T): T
}

internal data class MailLetter(val id: String, val subject: String, val body: String, val date: Long,
    val sent: Boolean, val read: Boolean, val trash: Boolean, val announcement: Boolean, val delivery: String,
    val appId: String, val appVersion: String, val serverId: String? = null,
    val replyToMessageId: String? = null, val threadId: String? = null, val threadsV1: Boolean = false) {
    val canReply get() = !sent && !trash && !announcement && serverId?.matches(mailMessageId) == true
}

internal data class MailDraft(val mailboxId: String, val subject: String = "", val body: String = "",
    val requestId: String = UUID.randomUUID().toString(), val replyToMessageId: String? = null) : java.io.Serializable {
    companion object {
        fun reply(mailboxId: String, letter: MailLetter): MailDraft {
            require(letter.canReply)
            return MailDraft(mailboxId, "Re: " + letter.subject.removePrefix("Re: "), replyToMessageId = letter.serverId)
        }
    }
}

internal data class MailServerState(val revision: Long, val active: Boolean, val news: Boolean, val blocked: Boolean)
internal data class MailAccount(val id: String, val credential: String, val binding: String,
    val name: String, val description: String, val active: Boolean, val news: Boolean,
    val banner: Boolean, val server: MailServerState, val epoch: Long, val cursor: String, val sendAfter: Long,
    val registerAfter: Long, val registerAttempted: Boolean, val lastReportedVersion: String,
    val initialNews: Boolean?) {
    val revision get() = server.revision
}
internal data class MailControl(val sequence: String, val active: Boolean, val news: Boolean)
internal data class MailFolderOp(val sequence: String, val localId: String, val serverId: String, val action: String)
internal data class MailIncoming(val id: String, val date: Long, val subject: String, val body: String, val news: Boolean,
    val replyToMessageId: String? = null, val threadId: String? = null)

private fun Boolean.bit() = if (this) "1" else "0"

// One database per installation, which owns exactly one mailbox. The account primary key enforces that invariant.
internal class MailStore(private val db: MailSql, val appVersion: String = BuildConfig.VERSION_NAME) {
    init {
        db.atomic {
            db.exec("""CREATE TABLE IF NOT EXISTS account (singleton INTEGER PRIMARY KEY CHECK(singleton=1),
                uuid TEXT UNIQUE, credential TEXT, binding TEXT, name TEXT, description TEXT, active INTEGER,
                news INTEGER DEFAULT 0, banner INTEGER DEFAULT 0, rev INTEGER DEFAULT 0, epoch INTEGER DEFAULT 0,
                cursor TEXT DEFAULT '', sendAfter INTEGER DEFAULT 0, registerAfter INTEGER DEFAULT 0, registerAttempted INTEGER DEFAULT 0,
                lastReportedVersion TEXT NOT NULL DEFAULT '', initialNews INTEGER,
                serverActive INTEGER, serverNews INTEGER, blocked INTEGER NOT NULL DEFAULT 0)""")
            val accountColumns = db.rows("PRAGMA table_info(account)").map { it[1] }
            if ("lastReportedVersion" !in accountColumns) {
                db.exec("ALTER TABLE account ADD COLUMN lastReportedVersion TEXT NOT NULL DEFAULT ''")
            }
            // A legacy registration omitted announcements. Never infer its initial choice from a pending edit.
            if ("initialNews" !in accountColumns) db.exec("ALTER TABLE account ADD COLUMN initialNews INTEGER")
            if ("serverActive" !in accountColumns) db.exec("ALTER TABLE account ADD COLUMN serverActive INTEGER")
            if ("serverNews" !in accountColumns) db.exec("ALTER TABLE account ADD COLUMN serverNews INTEGER")
            if ("blocked" !in accountColumns) db.exec("ALTER TABLE account ADD COLUMN blocked INTEGER NOT NULL DEFAULT 0")
            db.exec("""CREATE TABLE IF NOT EXISTS letter (id TEXT PRIMARY KEY, serverId TEXT UNIQUE, subject TEXT,
                body TEXT, stamp INTEGER, sent INTEGER, seen INTEGER, trash INTEGER DEFAULT 0, news INTEGER,
                delivery TEXT, ack INTEGER DEFAULT 0, notify INTEGER DEFAULT 0, purged INTEGER DEFAULT 0,
                readReceipt TEXT NOT NULL DEFAULT 'new', appId TEXT NOT NULL DEFAULT '', appVersion TEXT NOT NULL DEFAULT '',
                replyToMessageId TEXT, threadId TEXT, threadsV1 INTEGER NOT NULL DEFAULT 0)""")
            val columns = db.rows("PRAGMA table_info(letter)").map { it[1] }
            if ("readReceipt" !in columns) {
                db.exec("ALTER TABLE letter ADD COLUMN readReceipt TEXT NOT NULL DEFAULT 'new'")
                // Previously read letters stay local even if marked unread and opened again.
                db.exec("UPDATE letter SET readReceipt='closed' WHERE seen=1 OR purged=1")
            }
            // Letters already queued by a legacy build have no known creation version.
            if ("appId" !in columns) db.exec("ALTER TABLE letter ADD COLUMN appId TEXT NOT NULL DEFAULT ''")
            if ("appVersion" !in columns) db.exec("ALTER TABLE letter ADD COLUMN appVersion TEXT NOT NULL DEFAULT ''")
            if ("replyToMessageId" !in columns) db.exec("ALTER TABLE letter ADD COLUMN replyToMessageId TEXT")
            if ("threadId" !in columns) db.exec("ALTER TABLE letter ADD COLUMN threadId TEXT")
            // Queued requests keep the original omission, even if the first attempt is still pending.
            if ("threadsV1" !in columns) db.exec("ALTER TABLE letter ADD COLUMN threadsV1 INTEGER NOT NULL DEFAULT 0")
            db.exec("CREATE TABLE IF NOT EXISTS control (seq INTEGER PRIMARY KEY AUTOINCREMENT, active INTEGER, news INTEGER)")
            db.exec("CREATE TABLE IF NOT EXISTS folder (seq INTEGER PRIMARY KEY, id TEXT, action TEXT)")
        }
    }

    @Synchronized fun account(): MailAccount? = db.rows("""SELECT uuid,credential,binding,name,description,
        active,news,banner,rev,epoch,cursor,sendAfter,registerAfter,registerAttempted,lastReportedVersion,
        COALESCE(initialNews,-1),COALESCE(serverActive,0),COALESCE(serverNews,0),blocked FROM account""").firstOrNull()?.let {
        val initialNews = when (it[15]) { "1" -> true; "0" -> false; else -> null }
        val server = MailServerState(it[8].toLong(),it[16]=="1",it[17]=="1",it[18]=="1")
        MailAccount(it[0],it[1],it[2],it[3],it[4],it[5]=="1",it[6]=="1",it[7]=="1",server,
            it[9].toLong(),it[10],it[11].toLong(),it[12].toLong(),it[13]=="1",it[14],initialNews)
    }

    @Synchronized fun register(id: String, credential: String, binding: String, name: String, description: String,
        initialNews: Boolean = true) {
        db.exec("""INSERT INTO account(singleton,uuid,credential,binding,name,description,active,news,initialNews)
            VALUES(1,?,?,?,?,?,1,?,?)""",id,credential,binding,name,description,initialNews.bit(),initialNews.bit())
    }

    @Synchronized fun consent(active: Boolean, news: Boolean? = null) = db.atomic {
        val a = account() ?: return@atomic
        // Keep the saved choice while consent disables the effective server subscription.
        val preference = if (active) news ?: a.news else a.news
        if (a.active == active && a.news == preference) return@atomic
        db.exec("UPDATE account SET active=?, news=?, epoch=epoch+1",active.bit(),preference.bit())
        if (!active) db.exec("DELETE FROM control WHERE active=1")
        db.exec("INSERT INTO control(active,news) VALUES(?,?)",active.bit(),(active && preference).bit())
        if (!active) {
            db.exec("UPDATE letter SET delivery='held' WHERE delivery='queued'")
            db.exec("UPDATE letter SET notify=0")
            cancelReadReceipts()
        }
    }
    @Synchronized fun banner(value: Boolean) = db.atomic {
        db.exec("UPDATE account SET banner=?",value.bit())
        if (!value) db.exec("UPDATE letter SET notify=0")
    }
    @Synchronized fun firstControl() = db.rows("SELECT seq,active,news FROM control ORDER BY seq LIMIT 1").firstOrNull()?.let {
        MailControl(it[0],it[1]=="1",it[2]=="1")
    }
    @Synchronized fun registering(a: MailAccount): Boolean {
        val now = account() ?: return false
        if (!now.active || now.revision!=0L || now.epoch!=a.epoch || firstControl()?.active==false) return false
        db.exec("UPDATE account SET registerAttempted=1")
        return true
    }
    @Synchronized fun registered(state: MailServerState) = db.atomic {
        applyState(state)
        db.exec("UPDATE account SET lastReportedVersion=?",appVersion)
    }
    @Synchronized fun versionReported(a: MailAccount, sealedBinding: String, state: MailServerState) = db.atomic {
        if (!current(a)) return@atomic
        applyState(state)
        db.exec("UPDATE account SET binding=?,lastReportedVersion=? WHERE uuid=?",sealedBinding,appVersion,a.id)
    }
    @Synchronized fun completeControl(control: MailControl, state: MailServerState?) = db.atomic {
        db.exec("DELETE FROM control WHERE seq=?", control.sequence)
        if (state != null) applyState(state)
        if (!control.active) db.exec("UPDATE letter SET ack=0,notify=0")
    }
    @Synchronized fun reconcile(state: MailServerState) = db.atomic { applyState(state) }

    // Keep the confirmed snapshot separate from later offline choices and the preference saved for renewal.
    private fun applyState(state: MailServerState) {
        val previous = checkNotNull(account())
        db.exec("UPDATE account SET rev=?,serverActive=?,serverNews=?,blocked=?,registerAfter=0",
            state.revision.toString(),state.active.bit(),state.news.bit(),state.blocked.bit())
        if (firstControl() != null) return
        val news = if (state.active) state.news else previous.news
        if (previous.active!=state.active || previous.news!=news || previous.server.blocked!=state.blocked) {
            db.exec("UPDATE account SET active=?,news=?,epoch=epoch+1",state.active.bit(),news.bit())
        }
        if (!state.active) {
            cancelReadReceipts()
            db.exec("UPDATE letter SET delivery=CASE WHEN delivery='queued' THEN 'held' ELSE delivery END,ack=0,notify=0")
        }
    }
    private fun current(a: MailAccount): Boolean {
        val now = account() ?: return false
        return now.id==a.id && now.active && now.revision>0 && !now.server.blocked && now.epoch==a.epoch &&
            now.revision==a.revision && firstControl()==null
    }
    @Synchronized fun valid(a: MailAccount) = current(a)

    @Synchronized fun acceptPage(a: MailAccount, messages: List<MailIncoming>, next: String): Int = db.atomic {
        if (!current(a)) return@atomic 0
        val notify = account()!!.banner.bit()
        var count = 0
        for (m in messages) {
            if (db.rows("SELECT 1 FROM letter WHERE serverId=?", m.id).isNotEmpty()) continue
            db.exec("""INSERT INTO letter(id,serverId,subject,body,stamp,sent,seen,news,delivery,ack,notify,
                replyToMessageId,threadId) VALUES(?,?,?,?,?,0,0,?,'received',1,?,NULLIF(?,''),NULLIF(?,''))""",
                m.id,m.id,m.subject,m.body,m.date.toString(),m.news.bit(),notify,m.replyToMessageId.orEmpty(),m.threadId.orEmpty())
            count++
        }
        if (next != a.cursor) db.exec("UPDATE account SET cursor=?", next)
        count
    }
    @Synchronized fun ackIds() = db.rows("SELECT serverId FROM letter WHERE ack=1 ORDER BY rowid LIMIT 100").map { it[0] }
    @Synchronized fun acknowledged(ids: List<String>) = db.atomic {
        for (id in ids) db.exec("UPDATE letter SET ack=0 WHERE serverId=?",id)
    }
    @Synchronized fun unavailable(id: String) {
        db.exec("UPDATE letter SET ack=0,readReceipt='closed' WHERE serverId=?",id)
    }
    private fun cancelReadReceipts() {
        // Withdrawal also retires unacknowledged deliveries on the server.
        db.exec("UPDATE letter SET readReceipt='closed' WHERE readReceipt='pending' OR ack=1")
    }
    @Synchronized fun pendingReads() = db.rows("""SELECT serverId FROM letter
        WHERE readReceipt='pending' AND ack=0 AND sent=0 ORDER BY rowid LIMIT 100""").map { it[0] }

    @Synchronized fun finishReads(ids: List<String>) = db.atomic {
        for (id in ids) db.exec("UPDATE letter SET readReceipt='closed' WHERE serverId=? AND readReceipt='pending'",id)
    }
    @Synchronized fun pendingBanner(): List<MailLetter> =
        if (account()?.let { current(it) && it.banner } == true)
            letters("notify=1 AND seen=0 AND trash=0 AND purged=0") else emptyList()

    @Synchronized fun bannerShown(ids: List<String>) = db.atomic {
        for (id in ids) db.exec("UPDATE letter SET notify=0 WHERE id=?",id)
    }
    @Synchronized fun enqueue(draft: MailDraft, now: Long): Boolean = db.atomic {
        val a=account() ?: return@atomic false
        if (a.id != draft.mailboxId) return@atomic false
        val parent = draft.replyToMessageId
        val subject = draft.subject.trim()
        val body = draft.body.trim()
        val previous=db.rows("""SELECT subject,body,threadsV1,COALESCE(replyToMessageId,'')
            FROM letter WHERE id=? AND sent=1""",draft.requestId).firstOrNull()
        if (previous!=null) return@atomic previous==listOf(subject,body,"1",parent.orEmpty())
        if (!a.active || a.sendAfter>now || !validText(draft.subject,200) || !validText(draft.body,4000)) return@atomic false
        val root = parent?.let {
            if (!it.matches(mailMessageId)) return@atomic false
            db.rows("""SELECT COALESCE(threadId,serverId) FROM letter
                WHERE serverId=? AND sent=0 AND news=0""",it).firstOrNull()?.first() ?: return@atomic false
        }
        db.exec("""INSERT INTO letter(id,subject,body,stamp,sent,seen,news,delivery,appId,appVersion,
            threadsV1,replyToMessageId,threadId) VALUES(?,?,?,?,1,1,0,'queued',?,?,1,NULLIF(?,''),NULLIF(?,''))""",
            draft.requestId,subject,body,now.toString(),MAIL_APP_ID,appVersion,parent.orEmpty(),root.orEmpty())
        true
    }
    private fun letters(where: String) = db.rows("""SELECT id,subject,body,stamp,sent,seen,trash,news,delivery,appId,appVersion,
        COALESCE(serverId,''),COALESCE(replyToMessageId,''),COALESCE(threadId,''),threadsV1
        FROM letter WHERE $where ORDER BY stamp,rowid""").map {
        MailLetter(it[0],it[1],it[2],it[3].toLong(),it[4]=="1",it[5]=="1",it[6]=="1",it[7]=="1",it[8],it[9],it[10],
            it[11].ifEmpty { null },it[12].ifEmpty { null },it[13].ifEmpty { null },it[14]=="1")
    }
    @Synchronized fun visible() = letters("purged=0")
    @Synchronized fun outgoing() = letters("delivery='queued' AND trash=0 AND purged=0").firstOrNull()
    @Synchronized fun receipt(a: MailAccount, id: String, serverId: String, date: Long) = db.atomic {
        if (!current(a)) return@atomic
        db.exec("""UPDATE letter SET serverId=?,stamp=?,delivery='sent',
            threadId=CASE WHEN threadsV1=1 AND replyToMessageId IS NULL THEN ? ELSE threadId END
            WHERE id=? AND sent=1""",serverId,date.toString(),serverId,id)
        val recent = db.rows("SELECT stamp FROM letter WHERE delivery='sent' AND stamp>? ORDER BY stamp DESC LIMIT 10",
            (date-86_400_000L).toString())
        val daily = if (recent.size==10) recent.last()[0].toLong()+86_400_000L else 0L
        cooldown(false,maxOf(date+30_000L,daily))
    }
    @Synchronized fun reject(id: String, reason: String) {
        db.exec("UPDATE letter SET delivery=? WHERE id=? AND sent=1",reason,id)
    }
    @Synchronized fun cooldown(register: Boolean, until: Long) {
        db.exec(if (register) "UPDATE account SET registerAfter=?" else "UPDATE account SET sendAfter=?",until.toString())
    }
    @Synchronized fun setRead(ids: Set<String>, read: Boolean): Boolean = db.atomic {
        val active = read && account()?.active == true
        var queued = false
        for (id in ids) {
            // The local unread toggle never resets the one-time receipt.
            if (read && db.rows("""SELECT 1 FROM letter WHERE id=? AND sent=0 AND purged=0
                    AND seen=0 AND readReceipt='new'""",id).isNotEmpty()) {
                db.exec("UPDATE letter SET seen=1,notify=0,readReceipt=? WHERE id=?",
                    if (active) "pending" else "closed",id)
                queued = active
            } else {
                db.exec("UPDATE letter SET seen=?,notify=0 WHERE id=? AND sent=0 AND purged=0",read.bit(),id)
            }
        }
        queued
    }
    @Synchronized fun folder(ids: Set<String>, action: String) = db.atomic {
        for (id in ids) {
            val row = db.rows("SELECT trash,purged,delivery FROM letter WHERE id=?",id).firstOrNull() ?: continue
            if (row[1]=="1" || (action=="trash") == (row[0]=="1")) continue
            when(action) {
                "trash" -> db.exec("UPDATE letter SET trash=1,notify=0 WHERE id=?",id)
                "restore" -> db.exec("UPDATE letter SET trash=0 WHERE id=?",id)
                "purge" -> db.exec("UPDATE letter SET purged=1,body='',subject='',notify=0 WHERE id=?",id)
                else -> error("unknown folder operation")
            }
            db.exec("INSERT INTO folder(id,action) VALUES(?,?)",id,action)
        }
    }
    @Synchronized fun folderBatch(): List<MailFolderOp> {
        val rows=db.rows("""SELECT f.seq,f.id,l.serverId,f.action FROM folder f JOIN letter l ON l.id=f.id
            WHERE l.serverId IS NOT NULL ORDER BY f.seq LIMIT 100""")
        return rows.takeWhile { it[3]==rows.first()[3] }.map { MailFolderOp(it[0],it[1],it[2],it[3]) }
    }
    @Synchronized fun finishFolder(ops: List<MailFolderOp>) = db.atomic {
        for (op in ops) db.exec("DELETE FROM folder WHERE seq=?",op.sequence)
    }
    companion object {
        fun validText(text: String, max: Int) = text.isNotBlank() && '\u0000' !in text && text.codePointCount(0,text.length)<=max
    }
}
