package ru.souz.service.microsoft

import com.fasterxml.jackson.databind.JsonNode
import ru.souz.llms.LLMToolSetup
import ru.souz.llms.restJsonMapper
import ru.souz.tool.BadInputException
import ru.souz.tool.InputParamDescription
import ru.souz.tool.ToolPermissionBroker
import ru.souz.tool.ToolPermissionResult
import ru.souz.tool.calendar.ToolCalendarListCalendars
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.UUID

internal class OutlookCalendar(
    private val graph: MicrosoftGraph,
    private val permission: ToolPermissionBroker,
    private val preferredCalendar: () -> String?,
    private val localZone: () -> ZoneId = ZoneId::systemDefault,
) {
    suspend fun names(): List<String> = calendars(graph.session()).groupBy { it.name.lowercase() }
        .values.mapNotNull { it.singleOrNull()?.name }

    fun tools(): List<LLMToolSetup> = listOf(
        microsoftTool<ToolCalendarListCalendars.Input>("CalendarListCalendars", "List Outlook calendars and their IDs.") { input ->
            val calendars = calendars(graph.session()).filter { it.name.contains(input.nameFilter.orEmpty(), ignoreCase = true) }
            json(calendars)
        },
        microsoftTool<Day>("CalendarListEvents", "List Outlook events overlapping a local day, including recurring instances.") { input ->
            val zone = localZone()
            val date = if (input.date.isBlank()) LocalDate.now(zone) else parseDate(input.date)
            val session = graph.session()
            val path = calendarPath(session, input.calendarName)
            val events = session.collect("$path/calendarView", mapOf(
                "startDateTime" to date.atStartOfDay(zone).toOffsetDateTime().toString(),
                "endDateTime" to date.plusDays(1).atStartOfDay(zone).toOffsetDateTime().toString(),
                "\$select" to eventFields,
            ))
            json(events.map { event(it, zone) })
        },
        microsoftTool<Create>("CalendarCreateEvent", "Create an event in a selected or default Outlook calendar.") { input ->
            if (input.title.isBlank()) throw BadInputException("Enter an event title.")
            if (input.durationMinutes <= 0 || (input.reminderMinutes ?: 0) < 0)
                throw BadInputException("Use a positive duration and a non-negative reminder.")

            val zone = localZone()
            val localStart = parseStart(input.startDateTime)
            val offset = zone.rules.getValidOffsets(localStart).singleOrNull()
                ?: throw BadInputException("This local time is skipped or repeated by a clock change. Choose another time.")
            val start = localStart.toInstant(offset).atOffset(ZoneOffset.UTC).toLocalDateTime()
            val session = graph.session()
            val path = calendarPath(session, input.calendarName)
            val payload = buildMap<String, Any> {
                put("subject", input.title)
                put("start", utc(start))
                put("end", utc(start.plusMinutes(input.durationMinutes.toLong())))
                put("transactionId", UUID.randomUUID().toString())
                put("isReminderOn", input.reminderMinutes != null)
                input.reminderMinutes?.let { put("reminderMinutesBeforeStart", it) }
                input.location?.let { put("location", mapOf("displayName" to it)) }
                input.description?.let { put("body", mapOf("contentType" to "text", "content" to it)) }
            }
            json(event(session.post("$path/events", payload), zone))
        },
        microsoftTool<Delete>("CalendarDeleteEvent", "Delete one occurrence by its ID from CalendarListEvents.") { input ->
            val id = MicrosoftGraph.itemId(input.eventId)
            val session = graph.session()
            val path = "${calendarPath(session, input.calendarName)}/events/$id"
            val item = session.get(path)
            if (item.text("type") == "seriesMaster") throw BadInputException("Choose a specific occurrence to delete.")
            val target = event(item, localZone())
            val decision = permission.requestPermission("Delete Outlook event", mapOf("Title" to target.subject, "Start" to target.start))
            if (decision is ToolPermissionResult.No) decision.msg else {
                session.delete(path)
                "Outlook event deleted."
            }
        },
    )

    private suspend fun calendars(session: MicrosoftGraph.Session): List<Calendar> =
        session.collect("/calendars", mapOf("\$select" to "id,name"))
            .map { Calendar(it.requiredText("id"), it.requiredText("name")) }

    private suspend fun calendarPath(session: MicrosoftGraph.Session, selected: String?): String {
        val target = selected?.takeIf(String::isNotBlank) ?: preferredCalendar()?.takeIf(String::isNotBlank) ?: return "/calendar"
        val calendars = calendars(session)
        val chosen = calendars.firstOrNull { it.id == target }
            ?: calendars.filter { it.name.equals(target, ignoreCase = true) }.singleOrNull()
            ?: throw BadInputException("The calendar is missing or its name is ambiguous. Use an ID from CalendarListCalendars.")
        return "/calendars/${MicrosoftGraph.itemId(chosen.id)}"
    }

    private fun event(item: JsonNode, zone: ZoneId) = Event(
        id = item.requiredText("id"),
        subject = item.path("subject").asText(),
        start = localTime(item.path("start"), zone),
        end = localTime(item.path("end"), zone),
        allDay = item.path("isAllDay").asBoolean(),
        location = item.path("location").text("displayName"),
        type = item.text("type"),
    )

    // Graph returns calendar times in UTC when no outlook.timezone preference is supplied.
    private fun localTime(value: JsonNode, zone: ZoneId) = LocalDateTime.parse(value.requiredText("dateTime"))
        .atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toOffsetDateTime().toString()

    private fun parseDate(value: String) = try {
        LocalDate.parse(value)
    } catch (_: DateTimeParseException) {
        throw BadInputException("Enter the date as yyyy-MM-dd.")
    }

    private fun parseStart(value: String) = try {
        LocalDateTime.parse(value, startFormat)
    } catch (_: DateTimeParseException) {
        throw BadInputException("Enter the start as yyyy-MM-dd HH:mm:ss.")
    }

    private data class Calendar(val id: String, val name: String)
    private data class Event(
        val id: String, val subject: String, val start: String, val end: String,
        val allDay: Boolean, val location: String?, val type: String?,
    )

    data class Day(
        @InputParamDescription("Outlook calendar name or ID. Defaults to the configured calendar.") val calendarName: String? = null,
        @InputParamDescription("Local date (yyyy-MM-dd). Defaults to today.") val date: String = "",
    )

    data class Create(
        @InputParamDescription("Event title.") val title: String,
        @InputParamDescription("Windows local time (yyyy-MM-dd HH:mm:ss).") val startDateTime: String,
        @InputParamDescription("Outlook calendar name or ID.") val calendarName: String? = null,
        @InputParamDescription("Duration in minutes.") val durationMinutes: Int = 60,
        @InputParamDescription("Event location.") val location: String? = null,
        @InputParamDescription("Event description.") val description: String? = null,
        @InputParamDescription("Minutes before the event to show a reminder.") val reminderMinutes: Int? = null,
    )

    data class Delete(
        @InputParamDescription("ID of the event from CalendarListEvents.") val eventId: String,
        @InputParamDescription("Outlook calendar name or ID containing the event.") val calendarName: String? = null,
    )

    private companion object {
        const val eventFields = "id,subject,start,end,isAllDay,location,type"
        val startFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)
        fun utc(time: LocalDateTime) = mapOf("dateTime" to time.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME), "timeZone" to "UTC")
        fun json(value: Any) = restJsonMapper.writeValueAsString(value)
    }
}
