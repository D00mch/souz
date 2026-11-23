package ru.souz.service.microsoft

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.souz.llms.LLMResponse
import ru.souz.llms.restJsonMapper
import ru.souz.tool.ToolPermissionBroker
import ru.souz.tool.ToolPermissionResult
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class StickyNotesTest {
    @Test
    fun `search reads the full text without opening an app and explicit open returns just the selected note`() = runTest {
        GraphFixture { request ->
            when (request.path) {
                "/v1.0/me/notes" -> 200 to """{"value":[$note]}"""
                "/v1.0/me/notes/note-id" -> 200 to note
                else -> 404 to ""
            }
        }.use { fixture ->
            var opens = 0
            val tools = StickyNotes(fixture.graph, mockk()) { opens++ }.tools().associateBy { it.fn.name }
            val list = LLMResponse.FunctionCall("ListNotes", emptyMap())
            assertContains(tools.getValue(list.name).invoke(list).content.orEmpty(), "Synthetic title")
            val search = LLMResponse.FunctionCall("SearchNotes", mapOf("query" to "distinct body"))
            assertContains(tools.getValue(search.name).invoke(search).content.orEmpty(), "note-id")
            assertEquals(0, opens)
            val open = LLMResponse.FunctionCall("OpenNote", mapOf("noteId" to "note-id"))
            assertContains(tools.getValue(open.name).invoke(open).content.orEmpty(), "distinct body from Outlook")
            assertEquals(1, opens)
        }
    }

    @Test
    fun `write permission guards creation and Graph deletes only the reviewed version`() = runTest {
        GraphFixture { request ->
            when (request.method) {
                "GET" -> 200 to note
                "POST" -> 201 to note
                "DELETE" -> 412 to ""
                else -> 404 to ""
            }
        }.use { fixture ->
            var decision: ToolPermissionResult = ToolPermissionResult.No("Declined")
            val permissions = mockk<ToolPermissionBroker>()
            coEvery { permissions.requestPermission(any(), any()) } coAnswers { decision }
            val tools = StickyNotes(fixture.graph, permissions) { error("Writes must not open a window") }.tools().associateBy { it.fn.name }
            val content = "Synthetic title\nSecond line <plain>"
            val create = LLMResponse.FunctionCall("CreateNote", mapOf("noteText" to content))
            assertContains(tools.getValue(create.name).invoke(create).content.orEmpty(), "Declined")
            assertFalse(fixture.requests.any { it.method == "POST" })
            decision = ToolPermissionResult.Ok
            assertContains(tools.getValue(create.name).invoke(create).content.orEmpty(), "Synthetic title")
            val payload = restJsonMapper.readTree(fixture.requests.single { it.method == "POST" }.body)
            assertEquals("Synthetic title", payload.path("subject").asText())
            assertEquals(content, payload.path("body").path("content").asText())
            val delete = LLMResponse.FunctionCall("DeleteNote", mapOf("noteId" to "note-id"))
            assertContains(tools.getValue(delete.name).invoke(delete).content.orEmpty(), "changed after review")
            val deleted = fixture.requests.single { it.method == "DELETE" }
            assertEquals("/v1.0/me/notes/note-id", deleted.path)
            assertEquals("\"version-one\"", deleted.ifMatch)
        }
    }

    private companion object {
        val note = """
            {"id":"note-id","subject":"Synthetic title","bodyPreview":"Synthetic","changeKey":"version-one",
             "body":{"contentType":"html","content":"<p>distinct body from Outlook</p>"}}
        """.trimIndent()
    }
}
