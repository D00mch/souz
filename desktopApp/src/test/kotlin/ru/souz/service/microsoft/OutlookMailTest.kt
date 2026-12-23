package ru.souz.service.microsoft

import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.souz.llms.LLMResponse
import ru.souz.tool.ToolRunBashCommand
import ru.souz.tool.mail.MailSendApproval
import java.util.Base64
import java.util.Properties
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class OutlookMailTest {
    @Test
    fun `search passes the supplied phrase to the Outlook inbox`() = runTest {
        GraphFixture { 200 to """{"value":[{"id":"mail-42"}]}""" }.use { fixture ->
            val search = OutlookMail(fixture.graph, MailSendApproval(ToolRunBashCommand))
                .tools().single { it.fn.name == "MailSearch" }
            val call = LLMResponse.FunctionCall("MailSearch", mapOf("query" to "Счёт \"Orbit\""))
            assertContains(search.invoke(call).content.orEmpty(), "mail-42")
            val request = fixture.requests.single()
            assertEquals("/v1.0/me/mailFolders/inbox/messages", request.path)
            assertContains(request.query.orEmpty().split('&'), "\$search=\"Счёт \\\"Orbit\\\"\"")
        }
    }

    @Test
    fun `draft is the default and an approved reply goes once to the exact previewed address`() = runTest {
        GraphFixture { request ->
            when (request.path) {
                "/v1.0/me/messages" -> 201 to """{"id":"draft"}"""
                "/v1.0/me/mailFolders/inbox/messages/original" -> 200 to """
                    {"internetMessageId":"<fixture@example.test>", "subject":"Original",
                     "from":{"emailAddress":{"address":"from@example.test"}},
                     "replyTo":[{"emailAddress":{"address":"reply@example.test"}}]}
                """.trimIndent()
                "/v1.0/me" -> 200 to """{"mail":"owner@example.test"}"""
                "/v1.0/me/sendMail" -> 202 to ""
                else -> 404 to ""
            }
        }.use { fixture ->
            val approval = MailSendApproval(ToolRunBashCommand)
            val mail = OutlookMail(fixture.graph, approval).tools().associateBy { it.fn.name }
            val create = LLMResponse.FunctionCall("MailSendNewMessage", mapOf(
                "recipientAddress" to "draft@example.test", "subject" to "Draft", "content" to "Draft body",
            ))
            assertContains(mail.getValue(create.name).invoke(create).content.orEmpty(), "Draft saved")
            assertEquals(listOf("/v1.0/me/messages"), fixture.requests.map { it.path })

            val body = "First line\r\nSecond line"
            val reply = LLMResponse.FunctionCall("MailReplyMessage", mapOf(
                "messageId" to "original", "send" to true, "content" to body,
            ))
            val request = mail.getValue(reply.name).invoke(reply).content.orEmpty()
            val token = Regex("/mail_preview ([a-f0-9-]+)").find(request)!!.groupValues[1]
            val shown = mutableListOf<String>()
            approval.handleOwnerCommand("/mail_send $token") { shown += it }
            assertFalse(fixture.requests.any { it.path.endsWith("/sendMail") })

            approval.handleOwnerCommand("/mail_preview $token") { shown += it }
            assertContains(shown.joinToString("\n"), "TO: reply@example.test")
            assertContains(shown.joinToString("\n"), body)
            approval.handleOwnerCommand("/mail_send $token") { shown += it }
            approval.handleOwnerCommand("/mail_send $token") { shown += it }
            val sent = fixture.requests.single { it.path.endsWith("/sendMail") }
            val mime = MimeMessage(Session.getInstance(Properties()), Base64.getDecoder().decode(sent.body).inputStream())
            assertEquals("owner@example.test", mime.from.single().toString())
            assertEquals("reply@example.test", mime.getRecipients(Message.RecipientType.TO).single().toString())
            assertEquals("Re: Original", mime.subject)
            assertEquals("<fixture@example.test>", mime.getHeader("In-Reply-To", null))
            assertEquals(body, mime.content)
        }
    }
}
