package ru.souz.service.microsoft

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.restJsonMapper
import ru.souz.tool.BadInputException
import ru.souz.tool.InputParamDescription
import ru.souz.tool.ToolPermissionBroker
import ru.souz.tool.ToolPermissionResult
import ru.souz.tool.notes.ToolCreateNote
import ru.souz.tool.notes.ToolListNotes
import ru.souz.tool.notes.ToolSearchNotes

internal class StickyNotes(
    private val graph: MicrosoftGraph,
    private val permission: ToolPermissionBroker,
    private val openNotesApp: () -> Unit,
) {
    fun tools(): List<LLMToolSetup> = listOf(
        microsoftTool<ToolListNotes.Input>("ListNotes", "List Microsoft Sticky Notes with their IDs and titles.") {
            json(list(graph.session(), includeBody = false).map(::summary))
        },
        microsoftTool<ToolSearchNotes.Input>("SearchNotes", "Search the title and text of synchronized Microsoft Sticky Notes.") { input ->
            val query = input.query.trim()
            if (query.isEmpty()) throw BadInputException("Enter text to search Sticky Notes.")
            val matches = list(graph.session(), includeBody = true).filter {
                title(it).contains(query, ignoreCase = true) || body(it).contains(query, ignoreCase = true)
            }
            json(matches.map(::summary))
        },
        microsoftTool<ToolCreateNote.Input>("CreateNote", "Create a synced Microsoft Sticky Note without opening an app window.") { input ->
            if (input.noteText.isBlank()) throw BadInputException("Enter note text.")
            val session = graph.session()
            val result = permission.requestPermission("Create Sticky Note", mapOf("noteText" to input.noteText))
            if (result is ToolPermissionResult.No) result.msg else {
                val note = session.post("/notes", mapOf(
                    "subject" to firstLine(input.noteText),
                    "body" to mapOf("contentType" to "text", "content" to input.noteText),
                ))
                json(summary(note))
            }
        },
        microsoftTool<NoteTarget>("DeleteNote", "Delete a single Microsoft Sticky Note by ID or exact title.") { input ->
            val session = graph.session()
            val note = resolve(session, input)
            val version = note.requiredText("changeKey")
            val result = permission.requestPermission("Delete Sticky Note", mapOf("noteName" to title(note)))
            if (result is ToolPermissionResult.No) result.msg else {
                session.delete(notePath(note.requiredText("id")), version)
                "Sticky Note deleted."
            }
        },
        microsoftTool<NoteTarget>("OpenNote", "Read a specific synced note and open Microsoft Sticky Notes for the user.") { input ->
            val note = resolve(graph.session(), input)
            withContext(Dispatchers.IO) { openNotesApp() }
            json(mapOf("note" to summary(note), "content" to body(note), "status" to "Opened Sticky Notes. Search there by title."))
        },
    )

    private suspend fun list(session: MicrosoftGraph.Session, includeBody: Boolean): List<JsonNode> {
        val fields = if (includeBody) "$summaryFields,body" else summaryFields
        return session.collect("/notes", mapOf("\$select" to fields)).filterNot { it.path("isDeleted").asBoolean() }
    }

    private suspend fun resolve(session: MicrosoftGraph.Session, input: NoteTarget): JsonNode {
        val id = input.noteId?.takeIf(String::isNotBlank) ?: run {
            val name = input.noteName?.takeIf(String::isNotBlank) ?: throw BadInputException("Use a note ID or an exact title.")
            val matches = list(session, includeBody = false).filter { title(it).equals(name, ignoreCase = true) }
            matches.singleOrNull()?.requiredText("id")
                ?: throw BadInputException("The note is missing or its title is ambiguous. Use an ID from ListNotes.")
        }
        val note = session.get(notePath(id))
        if (note.path("isDeleted").asBoolean()) throw BadInputException("This Sticky Note has already been deleted.")
        return note
    }

    private fun notePath(id: String) = "/notes/${MicrosoftGraph.itemId(id)}"

    private fun summary(note: JsonNode) = mapOf("id" to note.requiredText("id"), "title" to title(note))

    private fun title(note: JsonNode): String = note.text("subject")
        ?: note.text("bodyPreview")?.let(::firstLine)
        ?: "Untitled"

    private fun body(note: JsonNode): String {
        val item = note.path("body")
        val content = item.path("content").asText()
        return if (item.path("contentType").asText().equals("html", ignoreCase = true)) Jsoup.parse(content).text() else content
    }

    data class NoteTarget(
        @InputParamDescription("Exact note title if the title is unique.") val noteName: String? = null,
        @InputParamDescription("Sticky Note ID from ListNotes or SearchNotes.") val noteId: String? = null,
    )

    private companion object {
        const val summaryFields = "id,subject,bodyPreview,isDeleted"
        fun firstLine(text: String) = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(120).orEmpty()
        fun json(value: Any) = restJsonMapper.writeValueAsString(value)
    }
}
