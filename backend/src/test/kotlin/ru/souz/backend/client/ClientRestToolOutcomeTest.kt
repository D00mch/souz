package ru.souz.backend.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import ru.souz.llms.restJsonMapper

class ClientRestToolOutcomeTest {
    @Test
    fun `a successful tool requires an object result and cannot carry an error`() {
        val invalid = listOf(
            """{"structuredContent":{"status":"succeeded"}}""",
            """{"structuredContent":{"status":"succeeded","result":"text"}}""",
            """{"structuredContent":{"status":"succeeded","result":{},"error":{"code":"oops","message":"Oops"}}}""",
            """{"isError":true,"structuredContent":{"status":"succeeded","result":{}}}""",
        )
        invalid.forEach { assertNull(parseClientRestToolOutcome(restJsonMapper.readTree(it)), it) }
        val success = restJsonMapper.readTree("""{"structuredContent":{"status":"succeeded","result":{"online":true}}}""")
        val outcome = checkNotNull(parseClientRestToolOutcome(success))
        assertEquals("succeeded", outcome.status)
        assertEquals(true, outcome.result?.get("online")?.asBoolean())
    }

    @Test
    fun `a failed tool can include a typed error`() {
        val failure = restJsonMapper.readTree("""{"isError":true,"structuredContent":{"status":"failed","error":{"code":"offline","message":"Unavailable"}}}""")
        val outcome = checkNotNull(parseClientRestToolOutcome(failure))
        assertEquals("failed", outcome.status)
        assertEquals("offline", outcome.error?.code)
        assertNull(outcome.result)
    }
}
