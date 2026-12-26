package com.byd.extend

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class MailApiTest {
    @get:Rule val temp=TemporaryFolder()

    @Test fun onlyMessagePagesAdvertiseThreads() {
        fun features(method: String, path: String): String? {
            val connection=URL("https://example.invalid/v1/mailboxes/box/$path").openConnection() as HttpURLConnection
            connection.setMailMethod(method)
            return connection.getRequestProperty("X-Mail-Features")
        }
        assertEquals("threads-v1",features("GET","messages?cursor="))
        assertEquals("threads-v1",features("GET","messages?cursor=next"))
        assertNull(features("POST","messages"))
        assertNull(features("GET","events"))
        assertNull(features("POST","logs"))
        assertNull(features("POST","ack"))
    }

    private fun item(id: String)=JSONObject().put("messageId",id).put("kind","direct")
        .put("subject","GPS").put("body","Body").put("createdAt","2026-12-22T12:00:00Z")

    private fun items(vararg letters: JSONObject) =
        JSONObject().put("messages",JSONArray(letters.toList())).incomingLetters()

    @Test fun decodesBothWireFormatsWithoutRequiringAParentInThePage() {
        val legacy=items(item("99")).single()
        assertNull(legacy.replyToMessageId)
        assertNull(legacy.threadId)
        val decoded=items(
            item("99").put("replyToMessageId",JSONObject.NULL).put("threadId",JSONObject.NULL),
            item("100").put("replyToMessageId",JSONObject.NULL).put("threadId","100"),
            item("103").put("replyToMessageId","102").put("threadId","100"),
            item("999999999999999999").put("replyToMessageId","103").put("threadId","100"))
        assertEquals(legacy,decoded[0])
        assertEquals(listOf(null,null,"102","103"),decoded.map { it.replyToMessageId })
        assertEquals(listOf(null,"100","100","100"),decoded.map { it.threadId })
        JdbcMailSql(temp.newFile()).use { db ->
            val store=MailStore(db)
            store.register(UUID.randomUUID().toString(),"sealed","binding","name","")
            store.registered(MailServerState(1,true,true,false))
            assertEquals(4,store.acceptPage(store.account()!!,decoded,"cursor"))
            assertEquals(decoded.map { it.id },store.ackIds())
            assertEquals(decoded.map { it.threadId },store.visible().map { it.threadId })
        }
    }

    @Test fun rejectsMalformedOrCoercedIdsBeforeDelivery() {
        for (field in listOf("messageId","replyToMessageId","threadId")) {
            for (id in listOf(103,true,"","0","01","-1","1.1"," 1","1234567890123456789")) {
                val letter=item("103").put("replyToMessageId","102").put("threadId","100").put(field,id)
                assertThrows(IllegalArgumentException::class.java) { items(letter) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { items(item("103").put("threadId","103")) }
        assertThrows(IllegalArgumentException::class.java) {
            items(item("103").put("replyToMessageId","102").put("threadId",JSONObject.NULL))
        }
        assertThrows(IllegalArgumentException::class.java) {
            items(item("103").put("replyToMessageId",JSONObject.NULL).put("threadId","100"))
        }
    }

    @Test fun draftUsesServerIdEvenWhenLocalIdAndRootDiffer() {
        val received=MailLetter("local","GPS","Question",1,false,false,false,false,"received","","","103","102","100")
        val reply=MailDraft.reply("box",received)
        assertEquals("Re: GPS",reply.subject)
        val edited=reply.copy(subject="Other",body="Reply")
        assertEquals("103",edited.replyToMessageId)
        assertEquals(reply.requestId,edited.requestId)
        val independent=MailDraft("box",edited.subject,edited.body)
        assertNull(independent.replyToMessageId)
        assertNotEquals(reply.requestId,independent.requestId)
        assertFalse(received.copy(serverId=null).canReply)
        assertFalse(received.copy(sent=true).canReply)
    }

    @Test fun permanentPostFailuresLeaveTheNextLetterReadyAcrossRestart() {
        for ((status,reason) in listOf(400 to "invalid_request",404 to "message_not_available",409 to "request_id_conflict")) {
            val failure=MailFailure("send",reason,status)
            assertEquals(reason,failure.sendRejection)
            assertFalse(failure.blocksAutomaticMail(false))
            assertNotNull(mailRejectionResource(reason))
            val file=temp.newFile()
            val id=UUID.randomUUID().toString()
            val next=MailDraft(id,"Next","Body")
            val first=JdbcMailSql(file).use { db ->
                val s=MailStore(db)
                s.register(id,"sealed","binding","driver","")
                s.registered(MailServerState(1,true,true,false))
                s.acceptPage(s.account()!!,listOf(MailIncoming("103",1,"Original","Question",false)),"cursor")
                assertTrue(s.enqueue(MailDraft.reply(id,s.visible().single()).copy(body="Reply"),2))
                assertTrue(s.enqueue(next,3))
                val first=s.outgoing()!!
                s.reject(first.id,requireNotNull(failure.sendRejection))
                first
            }
            JdbcMailSql(file).use { db ->
                val s=MailStore(db)
                assertEquals(next.requestId,s.outgoing()!!.id)
                val rejected=s.visible().single { it.id==first.id }
                assertEquals(reason,rejected.delivery)
                assertEquals(first.submission().toString(),rejected.submission().toString())
            }
        }
        assertNull(MailFailure("ack","message_not_available",404).sendRejection)
        assertNull(MailFailure("send","revision_conflict",409).sendRejection)
        assertNull(MailFailure("send","send_quota",429).sendRejection)
        assertNull(MailFailure("send","message_not_available",503).sendRejection)
        assertTrue(MailFailure("register","invalid_request",400).blocksAutomaticMail(false))
        assertTrue(MailFailure("send","invalid_credentials",401).blocksAutomaticMail(false))
    }
}
