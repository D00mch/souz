package ru.souz.service.microsoft

import com.fasterxml.jackson.databind.JsonNode
import jakarta.mail.Message
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.restJsonMapper
import ru.souz.tool.BadInputException
import ru.souz.tool.InputParamDescription
import ru.souz.tool.mail.MailSendApproval
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Properties

internal class OutlookMail(
    private val graph: MicrosoftGraph,
    private val approval: MailSendApproval,
) {
    fun tools(): List<LLMToolSetup> = listOf(
        microsoftTool<Unread>("MailUnreadMessagesCount", "Count unread messages in the Outlook inbox.") {
            val count = graph.session().get(
                "/mailFolders/inbox/messages",
                mapOf("\$filter" to "isRead eq false", "\$count" to "true", "\$top" to "1"),
            ).path("@odata.count")
            if (!count.isIntegralNumber) throw BadInputException("Outlook did not return an unread count.")
            count.asLong().toString()
        },
        microsoftTool<MailCount>("MailListMessages", "List recent Outlook inbox messages and their IDs.") { input ->
            val count = input.count.coerceIn(1, 100)
            val messages = graph.session().collect(
                "/mailFolders/inbox/messages",
                mapOf("\$select" to summaryFields, "\$orderby" to "receivedDateTime desc", "\$top" to count.toString()),
                count,
            )
            restJsonMapper.writeValueAsString(messages)
        },
        microsoftTool<MailId>("MailReadMessage", "Read the Outlook inbox message with this ID.") { input ->
            val item = graph.session().get(messagePath(input.messageId))
            restJsonMapper.writeValueAsString(item)
        },
        microsoftTool<MailSearch>("MailSearch", "Search Outlook inbox messages by text.") { input ->
            if (input.query.isBlank()) throw BadInputException("Enter text to search Outlook.")
            val query = input.query.replace("\\", "\\\\").replace("\"", "\\\"")
            val limit = input.limit.coerceIn(1, 100)
            val items = graph.session().collect(
                "/mailFolders/inbox/messages",
                mapOf("\$search" to "\"\$query\"", "\$select" to summaryFields, "\$top" to limit.toString()),
                limit,
            )
            restJsonMapper.writeValueAsString(items)
        },
        microsoftTool<NewMail>("MailSendNewMessage", "Save a draft in Outlook by default. With send=true, request owner approval in Telegram.") { input ->
            val address = address(input.recipientAddress)
            val subject = input.subject ?: "No Subject"
            checkSubject(subject)
            val session = graph.session()
            val content = input.content.orEmpty()
            if (input.send) {
                requestSend(session, listOf(address), subject, content)
            } else {
                session.post("/messages", mapOf(
                    "subject" to subject,
                    "body" to mapOf("contentType" to "text", "content" to content),
                    "toRecipients" to listOf(mapOf("emailAddress" to mapOf("address" to address))),
                ))
                "Draft saved in Outlook."
            }
        },
        microsoftTool<Reply>("MailReplyMessage", "Save a reply draft in Outlook by default. With send=true, request owner approval in Telegram.") { input ->
            val session = graph.session()
            if (input.send) {
                val item = session.get(messagePath(input.messageId), mapOf(
                    "\$select" to "internetMessageId,from,replyTo,subject",
                ))
                val replyTo = item.path("replyTo").map(::recipientAddress)
                val recipients = replyTo.ifEmpty { listOf(recipientAddress(item.path("from"))) }
                val subject = item.path("subject").asText()
                val messageId = item.text("internetMessageId")
                    ?.takeIf { it.matches(Regex("<[^<>\\s]+>")) }
                    ?: throw BadInputException("Outlook did not return a valid reply thread ID.")
                requestSend(
                    session, recipients,
                    if (subject.startsWith("Re:", ignoreCase = true)) subject else "Re: $subject",
                    input.content.orEmpty(), messageId,
                )
            } else {
                session.post(
                    "/messages/${MicrosoftGraph.itemId(input.messageId)}/createReply",
                    mapOf("comment" to input.content.orEmpty()),
                )
                "Reply draft saved in Outlook."
            }
        },
    )

    private suspend fun requestSend(
        session: MicrosoftGraph.Session,
        recipients: List<String>,
        subject: String,
        content: String,
        threadId: String? = null,
    ): String {
        checkSubject(subject)
        val sender = session.get("", mapOf("\$select" to "mail,userPrincipalName")).let {
            it.text("mail") ?: it.text("userPrincipalName")
        } ?: throw BadInputException("Outlook could not identify the sending mailbox.")
        val from = address(sender)
        val snapshot = restJsonMapper.writeValueAsString(mapOf(
            "sender" to from, "subject" to subject, "content" to content,
            "to" to recipients, "cc" to emptyList<String>(), "bcc" to emptyList<String>(),
        ))
        // Submit these immutable bytes after approval. No cloud draft can change between preview and send.
        val mime = MimeMessage(jakarta.mail.Session.getInstance(Properties())).apply {
            setFrom(InternetAddress(from))
            setRecipients(Message.RecipientType.TO, recipients.map(::InternetAddress).toTypedArray())
            setSubject(subject, "UTF-8")
            setText(content, "UTF-8")
            if (threadId != null) setHeader("In-Reply-To", threadId)
            saveChanges()
        }
        val bytes = ByteArrayOutputStream().use { stream -> mime.writeTo(stream); stream.toByteArray() }
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return approval.request(prepare = { snapshot }, send = {
            session.postMime("/sendMail", encoded)
            "Outlook accepted the approved email for delivery."
        })
    }

    private fun messagePath(id: String): String {
        return "/mailFolders/inbox/messages/${MicrosoftGraph.itemId(id)}"
    }

    private fun recipientAddress(node: JsonNode): String =
        address(node.path("emailAddress").text("address") ?: throw BadInputException("Outlook returned an incomplete address."))

    private fun address(value: String): String {
        if ('\r' in value || '\n' in value) throw BadInputException("Enter one email address in recipient.")
        val address = InternetAddress(value.trim(), true)
        address.validate()
        if (address.isGroup || '@' !in address.address) throw BadInputException("Enter one complete email address in recipient.")
        return address.address
    }

    private fun checkSubject(subject: String) {
        if ('\r' in subject || '\n' in subject) throw BadInputException("The email subject must be on one line.")
    }

    data class Unread(@InputParamDescription("Unused on Outlook.") val limit: Int? = null)
    data class MailCount(@InputParamDescription("Number of messages to list (1–100).") val count: Int = 10)
    data class MailId(@InputParamDescription("Message ID returned by Outlook.") val messageId: String)
    data class MailSearch(
        @InputParamDescription("Text to search for.") val query: String,
        @InputParamDescription("Maximum number of matching messages (1–100).") val limit: Int = 5,
    )
    data class NewMail(
        @InputParamDescription("Recipient email address.") val recipientAddress: String,
        @InputParamDescription("Message subject.") val subject: String? = null,
        @InputParamDescription("Plain text message body.") val content: String? = null,
        @InputParamDescription("Request owner approval for sending.") val send: Boolean = false,
    )
    data class Reply(
        @InputParamDescription("Message ID returned by Outlook.") val messageId: String,
        @InputParamDescription("Plain text reply body.") val content: String? = null,
        @InputParamDescription("Request owner approval for sending.") val send: Boolean = false,
    )

    private companion object {
        const val summaryFields = "id,subject,from,receivedDateTime,isRead,bodyPreview"
    }
}
