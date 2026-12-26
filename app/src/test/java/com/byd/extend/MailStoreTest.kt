package com.byd.extend

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** Executes the same SQL/transactions against an on-disk SQLite database on the host. */
internal class JdbcMailSql(file: File): MailSql, Closeable {
    private val db: Connection = DriverManager.getConnection("jdbc:sqlite:"+file.absolutePath)
    override fun close() = db.close()
    override fun exec(sql: String, vararg args: String) {
        db.prepareStatement(sql).use { s ->
            args.forEachIndexed { i,v -> s.setString(i+1,v) }
            s.executeUpdate()
        }
    }
    override fun rows(sql: String, vararg args: String) = db.prepareStatement(sql).use { s ->
        args.forEachIndexed { i,v -> s.setString(i+1,v) }
        s.executeQuery().use { r -> buildList { while(r.next()) add(List(r.metaData.columnCount) { r.getString(it+1) }) } }
    }
    override fun <T> atomic(work: () -> T): T {
        db.autoCommit=false
        try { return work().also { db.commit() } }
        catch(t: Throwable) { db.rollback(); throw t }
        finally { db.autoCommit=true }
    }
}

class MailStoreTest {
    @get:Rule val temp=TemporaryFolder()
    private fun newBox(s: MailStore) {
        s.register(UUID.randomUUID().toString(),"sealed-token","sealed-binding","driver","",initialNews=false)
        s.registered(MailServerState(1,true,false,false))
    }
    @Test fun anOfflineEditAfterRegistrationSurvivesRestartAndALateConfirmation() {
        val file=temp.newFile()
        val id=UUID.randomUUID().toString()
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.register(id,"sealed-token","sealed-binding","driver","")
            assertTrue(s.account()!!.news)
            assertNull(s.firstControl())
            assertFalse(s.valid(s.account()!!))
            assertTrue(s.registering(s.account()!!))
            s.consent(true,false)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals(true,s.account()!!.initialNews)
            val choice=s.firstControl()!!
            assertFalse(choice.news)
            s.registered(MailServerState(1,true,true,false))
            assertFalse(s.account()!!.news)
            assertTrue(s.account()!!.server.news)
            assertEquals(choice,s.firstControl())
            s.completeControl(choice,MailServerState(2,true,false,false))
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals(id,s.account()!!.id)
            assertFalse(s.account()!!.news)
            assertEquals(MailServerState(2,true,false,false),s.account()!!.server)
            assertNull(s.firstControl())
        }
    }
    @Test fun pageAndPendingAckSurviveReopenWithoutDuplicateLetterOrBanner() {
        val file=temp.newFile()
        val page=listOf(MailIncoming("57",500,"Subject","Body",false))
        JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s); s.banner(true)
            assertEquals(1,s.acceptPage(s.account()!!,page,"opaque"))
            val banner=s.pendingBanner().single()
            assertEquals("Subject",banner.subject)
            assertEquals("Body",banner.body)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals("opaque",s.account()!!.cursor)
            assertEquals(0,s.acceptPage(s.account()!!,page,"opaque"))
            assertEquals(listOf("57"),s.ackIds())
            assertEquals("57",s.pendingBanner().single().id)
            s.bannerShown(listOf("57"))
            assertTrue(s.pendingBanner().isEmpty())
            assertFalse(s.visible().single().read)
            s.acknowledged(s.ackIds())
            s.setRead(setOf("57"),true)
            assertTrue(s.visible().single().read)
            s.setRead(setOf("57"),false)
            s.folder(setOf("57"),"trash")
            s.folder(setOf("57"),"restore")
            assertFalse(s.visible().single().trash)
            s.folder(setOf("57"),"trash")
            s.folder(setOf("57"),"purge")
            assertTrue(s.visible().isEmpty())
            assertEquals(0,s.acceptPage(s.account()!!,page,"opaque"))
        }
    }
    @Test fun firstReadSurvivesOfflineTogglesAndWaitsForDeliveryAcrossRestarts() {
        val file=temp.newFile()
        val ids=setOf("31","32")
        JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s)
            s.acceptPage(s.account()!!,listOf(
                MailIncoming("31",1,"Personal","Body",false),
                MailIncoming("32",2,"Announcement","Body",true)),"page")
            assertTrue(s.setRead(setOf("31"),true))
            assertTrue(s.setRead(ids,true))
            s.setRead(ids,false)
            assertTrue(s.pendingReads().isEmpty())
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.acknowledged(s.ackIds())
            assertEquals(ids,s.pendingReads().toSet())
            assertFalse(s.setRead(ids,true))
            s.finishReads(listOf("31"))
            assertEquals(listOf("32"),s.pendingReads())
            s.consent(false)
            s.completeControl(s.firstControl()!!,MailServerState(2,false,false,false))
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.consent(true)
            s.completeControl(s.firstControl()!!,MailServerState(3,true,false,false))
            s.setRead(ids,false)
            assertFalse(s.setRead(ids,true))
            assertTrue(s.visible().all { it.read })
            assertTrue(s.pendingReads().isEmpty())
        }
    }
    @Test fun delayedPresentationCollectsBothDeliveriesWithoutCreatingReadReceipts() {
        for (enabled in listOf(true, false)) JdbcMailSql(temp.newFile()).use { db ->
            val store = MailStore(db)
            newBox(store)
            store.banner(enabled)
            for (i in 1..2) {
                val letter = MailIncoming("$i", i.toLong(), "subject", "body", false)
                store.acceptPage(store.account()!!, listOf(letter), "page-$i")
                store.acknowledged(store.ackIds())
            }
            val pending = store.pendingBanner().map { it.id }
            assertEquals(if (enabled) setOf("1", "2") else emptySet<String>(), pending.toSet())
            if (enabled) store.bannerShown(pending)
            assertTrue(store.pendingBanner().isEmpty())
            assertEquals(2, store.visible().count { !it.read })
            assertTrue(store.pendingReads().isEmpty())
        }
    }
    @Test fun showingOneBatchDoesNotConsumeNewMailAndDismissalDoesNotMarkRead() {
        val file=temp.newFile()
        JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s); s.banner(true)
            s.acceptPage(s.account()!!,listOf(MailIncoming("1",1,"first","body",false)),"a")
            val shown=s.pendingBanner().map { it.id }
            s.acceptPage(s.account()!!,listOf(MailIncoming("2",2,"second","body",false)),"b")
            s.bannerShown(shown)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals(listOf("2"),s.pendingBanner().map { it.id })
            assertTrue(s.visible().none { it.read })
            s.consent(false)
            assertTrue(s.pendingBanner().isEmpty())
            assertEquals(2,s.visible().size)
        }
    }
    @Test fun aNewWithdrawalSupersedesUnsentGrantsButCannotBeErasedByALateGrantReply() {
        JdbcMailSql(temp.newFile()).use { db ->
            val s=MailStore(db)
            newBox(s)
            s.consent(true,true)
            val oldGrant=s.firstControl()!!
            s.consent(false)
            val withdrawal=s.firstControl()!!
            assertFalse(withdrawal.active)
            assertFalse(withdrawal.news)
            s.completeControl(oldGrant,MailServerState(2,true,true,false))
            assertEquals(withdrawal,s.firstControl())
            assertFalse(s.account()!!.active)
            assertTrue(s.account()!!.news)
        }
    }
    @Test fun announcementChoiceSurvivesWithdrawalReconciliationReopenAndRenewal() {
        for (choice in listOf(false,true)) {
            val file=temp.newFile()
            JdbcMailSql(file).use { db ->
                val s=MailStore(db); newBox(s)
                s.consent(true,choice)
                s.firstControl()?.let { s.completeControl(it,MailServerState(2,true,choice,false)) }
                s.consent(false)
                assertFalse(s.enqueue(MailDraft(s.account()!!.id,"subject","body"),100))
            }
            JdbcMailSql(file).use { db ->
                val s=MailStore(db)
                val withdrawal=s.firstControl()!!
                assertFalse(withdrawal.active)
                assertFalse(withdrawal.news)
                s.completeControl(withdrawal,MailServerState(3,false,false,false))
                s.reconcile(MailServerState(3,false,false,false))
                assertFalse(s.account()!!.active)
                assertEquals(choice,s.account()!!.news)
                s.consent(true)
            }
            JdbcMailSql(file).use { db ->
                val s=MailStore(db)
                val renewal=s.firstControl()!!
                assertTrue(renewal.active)
                assertEquals(choice,renewal.news)
                s.completeControl(renewal,MailServerState(4,true,choice,false))
                s.reconcile(MailServerState(4,true,choice,false))
                assertTrue(s.account()!!.active)
                assertEquals(choice,s.account()!!.news)
                s.consent(true,!choice)
                assertEquals(!choice,s.account()!!.news)
                assertEquals(!choice,s.firstControl()!!.news)
            }
        }
    }
    @Test fun bulkRestorePreservesOriginalFoldersAndReadStateAfterReopen() {
        val file=temp.newFile()
        val original=JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s)
            s.acceptPage(s.account()!!,listOf(
                MailIncoming("1",100,"Unread","First",false),
                MailIncoming("2",200,"Read","Second",false)),"page")
            s.setRead(setOf("2"),true)
            assertTrue(s.enqueue(MailDraft(s.account()!!.id,"Outgoing","Third"),300))
            val before=s.visible()
            s.folder(before.map { it.id }.toSet(),"trash")
            assertTrue(s.visible().all { it.trash })
            before
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.folder(original.map { it.id }.toSet(),"restore")
        }
        JdbcMailSql(file).use { db -> assertEquals(original,MailStore(db).visible()) }
    }
    @Test fun outboundKeepsSameRequestAcrossReopenAndWithdrawalFencesPreviousWork() {
        val file=temp.newFile()
        val request=JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.7.2-beta.5"); newBox(s)
            assertTrue(s.enqueue(MailDraft(s.account()!!.id,"subject","body"),100))
            s.outgoing()!!
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.7.2-beta.6")
            assertEquals(request,s.outgoing())
            val draft=MailDraft(s.account()!!.id,"subject","body",request.id)
            assertTrue(s.enqueue(draft,101))
            assertFalse(s.enqueue(draft.copy(subject="other"),102))
            val payload=s.outgoing()!!.submission()
            assertEquals("byd-extend",payload.getString("appId"))
            assertEquals("3.7.2-beta.5",payload.getString("appVersion"))
            assertEquals(request.id,payload.getString("requestId"))
            assertEquals(listOf(request),s.visible())
            val before=s.account()!!
            s.consent(false)
            s.consent(true)
            assertEquals(0,s.acceptPage(before,listOf(MailIncoming("1",1,"old","old",false)),"stale"))
            assertNull(s.outgoing())
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            val revoke=s.firstControl()!!
            assertFalse(revoke.active)
            s.completeControl(revoke,MailServerState(2,false,false,false))
            val renew=s.firstControl()!!
            assertTrue(renew.active)
            s.completeControl(renew,MailServerState(3,true,false,false))
            assertTrue(s.account()!!.active)
            assertEquals("held",s.visible().single().delivery)
            assertEquals(request.body,s.visible().single().body)
            assertNull(s.outgoing())
        }
    }
    @Test fun versionConfirmationPreservesMailboxAndCannotRaceWithdrawal() {
        val file=temp.newFile()
        val id=UUID.randomUUID().toString()
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"1.0")
            s.register(id,"sealed-token","sealed-binding","driver","",initialNews=false)
            s.registered(MailServerState(1,true,false,false))
            s.acceptPage(s.account()!!,listOf(MailIncoming("7",5,"Hello","Body",false)),"page")
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"1.1")
            val a=s.account()!!
            assertEquals("sealed-binding",a.binding)
            assertEquals("1.0",a.lastReportedVersion)
            s.consent(false)
            s.versionReported(a,a.binding,a.server)
            assertEquals("1.0",s.account()!!.lastReportedVersion)
            s.completeControl(s.firstControl()!!,MailServerState(2,false,false,false))
            s.consent(true)
            s.completeControl(s.firstControl()!!,MailServerState(3,true,false,false))
            val renewed=s.account()!!
            s.versionReported(renewed,renewed.binding,renewed.server)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"1.0")
            val a=s.account()!!
            assertEquals("1.1",a.lastReportedVersion)
            assertEquals("sealed-binding",a.binding)
            s.versionReported(a,a.binding,a.server)
            assertEquals(a.copy(lastReportedVersion="1.0"),s.account())
            assertEquals(id,a.id)
            assertEquals("page",a.cursor)
            assertEquals("7",s.visible().single().id)
        }
    }

    @Test fun upgradePreservesLegacyQueueBeforeAndAfterAttempt() {
        val file=temp.newFile()
        val accountId=UUID.randomUUID().toString()
        val attempted=UUID.randomUUID().toString()
        val waiting=UUID.randomUUID().toString()
        // On-disk input from the pre-threads schema. An interrupted POST leaves the same queued row.
        JdbcMailSql(file).use { db ->
            db.exec("""CREATE TABLE letter (id TEXT PRIMARY KEY, serverId TEXT UNIQUE, subject TEXT,
                body TEXT, stamp INTEGER, sent INTEGER, seen INTEGER, trash INTEGER DEFAULT 0, news INTEGER,
                delivery TEXT, ack INTEGER DEFAULT 0, notify INTEGER DEFAULT 0, purged INTEGER DEFAULT 0,
                readReceipt TEXT NOT NULL DEFAULT 'new', appId TEXT NOT NULL DEFAULT '', appVersion TEXT NOT NULL DEFAULT '')""")
            db.exec("""INSERT INTO letter(id,subject,body,stamp,sent,seen,news,delivery,appId,appVersion)
                VALUES(?, 'Subject','First',1,1,1,0,'queued','byd-extend','3.8.1'),
                      (?, 'Subject','Second',2,1,1,0,'queued','','')""",attempted,waiting)
            db.exec("""INSERT INTO letter(id,serverId,subject,body,stamp,sent,seen,news,delivery,ack,notify,readReceipt)
                VALUES('31','31','News','Body',3,0,0,0,'received',1,1,'new'),
                      ('32','32','Read','Body',4,0,1,0,'received',0,0,'pending')""")
            db.exec("""CREATE TABLE account (singleton INTEGER PRIMARY KEY CHECK(singleton=1),
                uuid TEXT UNIQUE, credential TEXT, binding TEXT, name TEXT, description TEXT, active INTEGER,
                news INTEGER, banner INTEGER, rev INTEGER, epoch INTEGER, cursor TEXT, sendAfter INTEGER,
                registerAfter INTEGER,registerAttempted INTEGER,lastReportedVersion TEXT,initialNews INTEGER,
                serverActive INTEGER, serverNews INTEGER, blocked INTEGER)""")
            db.exec("""INSERT INTO account VALUES(1,?,'sealed-token','sealed-binding','driver','car',
                1,0,1,7,2,'saved',0,0,1,'3.8.1',0,1,0,0)""",accountId)
            db.exec("CREATE TABLE folder (seq INTEGER PRIMARY KEY, id TEXT, action TEXT)")
            db.exec("INSERT INTO folder VALUES(1,'32','restore')")
        }
        val beforeRetry=JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.9.0")
            val a=s.account()!!
            assertEquals(accountId,a.id)
            assertEquals("sealed-token",a.credential)
            assertEquals("sealed-binding",a.binding)
            assertEquals("3.8.1",a.lastReportedVersion)
            assertEquals("saved",a.cursor)
            assertTrue(a.active && !a.news && a.banner)
            assertEquals(MailServerState(7,true,false,false),a.server)
            assertEquals(listOf("31"),s.ackIds())
            assertEquals("31",s.pendingBanner().single().serverId)
            assertEquals(listOf("32"),s.pendingReads())
            assertEquals(MailFolderOp("1","32","32","restore"),s.folderBatch().single())
            val first=s.outgoing()!!
            assertEquals(attempted,first.id)
            assertFalse(first.submission().has("replyToMessageId"))
            assertEquals("3.8.1",first.submission().getString("appVersion"))
            assertFalse(s.enqueue(MailDraft(a.id,first.subject,first.body,first.id),10))
            first.submission().toString()
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.9.1")
            assertEquals(beforeRetry,s.outgoing()!!.submission().toString())
            s.receipt(s.account()!!,attempted,"50",30)
            assertNull(s.visible().single { it.id==attempted }.threadId)
            val next=s.outgoing()!!
            assertEquals(waiting,next.id)
            assertEquals(setOf("requestId","subject","body"),next.submission().keySet())
        }
    }

    @Test fun replyKeepsTheDirectParentAndOriginalRootThroughEditsAndRestart() {
        val file=temp.newFile()
        val queued=JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.9.0"); newBox(s); s.banner(true)
            val a=s.account()!!
            val page=listOf(MailIncoming("103",1,"GPS","Body",false,"102","100"))
            assertEquals(0,s.acceptPage(a.copy(id=UUID.randomUUID().toString()),page,"wrong"))
            assertEquals(1,s.acceptPage(a,page,"page"))
            val received=s.visible().single()
            assertEquals("102",received.replyToMessageId)
            assertEquals("100",received.threadId)
            val draft=MailDraft.reply(a.id,received).copy(subject="Result",body="Done")
            assertFalse(s.enqueue(draft.copy(mailboxId=UUID.randomUUID().toString()),2))
            assertFalse(s.enqueue(draft.copy(replyToMessageId="102"),2))
            assertTrue(s.enqueue(draft,2))
            assertFalse(s.enqueue(draft.copy(replyToMessageId=null),3))
            val request=s.outgoing()!!
            val json=request.submission()
            assertEquals("Result",json.getString("subject"))
            assertEquals("103",json.get("replyToMessageId"))
            assertFalse(json.has("threadId"))
            assertEquals(draft.requestId,json.getString("requestId"))
            s.bannerShown(listOf(received.id))
            request
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.9.1")
            val a=s.account()!!
            assertEquals("page",a.cursor)
            assertEquals(listOf("103"),s.ackIds())
            assertEquals(queued.submission().toString(),s.outgoing()!!.submission().toString())
            assertEquals(0,s.acceptPage(a,listOf(MailIncoming("103",1,"GPS","Body",false,"102","100")),"page"))
            assertTrue(s.pendingBanner().isEmpty())
            s.acknowledged(s.ackIds())
            s.receipt(a,queued.id,"104",3)
            val sent=s.visible().single { it.sent }
            assertEquals("104",sent.serverId)
            assertEquals("103",sent.replyToMessageId)
            assertEquals("100",sent.threadId)
            assertTrue(s.ackIds().isEmpty())
            assertNull(s.outgoing())
        }
    }

    @Test fun legacyParentBecomesRootAndIdenticalNewLettersStayIndependent() {
        JdbcMailSql(temp.newFile()).use { db ->
            val s=MailStore(db); newBox(s)
            val a=s.account()!!
            s.acceptPage(a,listOf(MailIncoming("51",1,"GPS","Question",false)),"page")
            val reply=MailDraft.reply(a.id,s.visible().single()).copy(body="Answer")
            val root=MailDraft(a.id,reply.subject,reply.body)
            assertTrue(s.enqueue(reply,2))
            assertTrue(s.enqueue(root,3))
            assertTrue(s.enqueue(MailDraft(a.id,root.subject,root.body),4))
            s.receipt(a,reply.requestId,"52",5)
            assertEquals("51",s.visible().single { it.id==reply.requestId }.threadId)
            for (serverId in listOf("53","54")) {
                val item=s.outgoing()!!
                val json=item.submission()
                assertSame(org.json.JSONObject.NULL,json.get("replyToMessageId"))
                assertFalse(json.has("threadId"))
                s.receipt(a,item.id,serverId,6)
                assertEquals(serverId,s.visible().single { it.id==item.id }.threadId)
            }
            assertNull(s.outgoing())
        }
    }
}
