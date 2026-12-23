package ru.souz.service.microsoft

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.souz.llms.LLMResponse
import ru.souz.llms.restJsonMapper
import ru.souz.tool.ToolPermissionBroker
import ru.souz.tool.ToolPermissionResult
import java.time.ZoneId
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class OutlookCalendarTest {
    @Test
    fun `lists recurring events on a short local day and passes UTC times when creating`() = runTest {
        GraphFixture { request ->
            when (request.path) {
                "/v1.0/me/calendars" -> 200 to """{"value":[{"id":"calendar-id","name":"Work"}]}"""
                "/v1.0/me/calendars/calendar-id/calendarView" -> 200 to """{"value":[$occurrence]}"""
                "/v1.0/me/calendars/calendar-id/events" -> 201 to occurrence
                else -> 404 to ""
            }
        }.use { fixture ->
            val calendar = OutlookCalendar(fixture.graph, mockk(), { "Work" }, { ZoneId.of("Europe/Brussels") })
            assertEquals(listOf("Work"), calendar.names())
            val tools = calendar.tools().associateBy { it.fn.name }
            val list = LLMResponse.FunctionCall("CalendarListEvents", mapOf("date" to "2026-03-29"))
            assertContains(tools.getValue(list.name).invoke(list).content.orEmpty(), "occurrence")
            val query = fixture.requests.single { it.path.endsWith("/calendarView") }.query.orEmpty()
            assertContains(query, "startDateTime=2026-03-29T00:00+01:00")
            assertContains(query, "endDateTime=2026-03-30T00:00+02:00")

            val create = LLMResponse.FunctionCall("CalendarCreateEvent", mapOf(
                "title" to "Test event", "startDateTime" to "2026-03-29 09:30:00",
                "durationMinutes" to 45, "reminderMinutes" to 10, "location" to "Test room",
            ))
            assertContains(tools.getValue(create.name).invoke(create).content.orEmpty(), "occurrence")
            val payload = restJsonMapper.readTree(fixture.requests.single { it.method == "POST" }.body)
            assertEquals("2026-03-29T07:30:00", payload.path("start").path("dateTime").asText())
            assertEquals("2026-03-29T08:15:00", payload.path("end").path("dateTime").asText())
            assertEquals(10, payload.path("reminderMinutesBeforeStart").asInt())
        }
    }

    @Test
    fun `deletion uses the exact event ID and waits for an approval decision`() = runTest {
        GraphFixture { request ->
            when (request.method) {
                "GET" -> 200 to occurrence
                "DELETE" -> 204 to ""
                else -> 404 to ""
            }
        }.use { fixture ->
            var decision: ToolPermissionResult = ToolPermissionResult.No("Declined")
            val broker = mockk<ToolPermissionBroker>()
            coEvery { broker.requestPermission("Delete Outlook event", any()) } coAnswers { decision }
            val calendar = OutlookCalendar(fixture.graph, broker, { null })
            val delete = calendar.tools().single { it.fn.name == "CalendarDeleteEvent" }
            val call = LLMResponse.FunctionCall(delete.fn.name, mapOf("eventId" to "event-id"))
            assertContains(delete.invoke(call).content.orEmpty(), "Declined")
            assertFalse(fixture.requests.any { it.method == "DELETE" })
            decision = ToolPermissionResult.Ok
            assertContains(delete.invoke(call).content.orEmpty(), "Outlook event deleted.")
            assertEquals("/v1.0/me/calendar/events/event-id", fixture.requests.single { it.method == "DELETE" }.path)
        }
    }

    private companion object {
        val occurrence = """
            {"id":"event-id","subject":"Test event","type":"occurrence","isAllDay":false,
             "start":{"dateTime":"2026-03-29T07:30:00","timeZone":"UTC"},
             "end":{"dateTime":"2026-03-29T08:15:00","timeZone":"UTC"}}
        """.trimIndent()
    }
}
