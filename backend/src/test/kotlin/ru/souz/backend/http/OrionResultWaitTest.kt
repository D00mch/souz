package ru.souz.backend.http

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import ru.souz.backend.client.OrionDeliveryEvent
import ru.souz.backend.http.routes.awaitOrionResult
import ru.souz.llms.restJsonMapper

class OrionResultWaitTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `result committed during last poll interval is returned at the deadline`() = runTest {
        val event = OrionDeliveryEvent("final", "thread.completed", UUID.randomUUID(), UUID.randomUUID(),
            "request", "speaker", restJsonMapper.createObjectNode())
        val result = awaitOrionResult(1) { event.takeIf { testScheduler.currentTime >= 900 } }
        assertEquals(event, result)
        assertEquals(1_000L, testScheduler.currentTime)
    }
}
