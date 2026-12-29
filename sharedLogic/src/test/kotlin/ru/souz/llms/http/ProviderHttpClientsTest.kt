package ru.souz.llms.http

import io.ktor.client.HttpClient
import io.mockk.mockk
import io.mockk.every
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ProviderHttpClientsTest {
    private fun mockClients() = ProviderHttpClients(
        standard = mockk(relaxed = true),
        openAi = mockk(relaxed = true),
        jev = mockk(relaxed = true),
        mcp = mockk(relaxed = true),
        externalModels = mockk(relaxed = true),
    )

    private fun ProviderHttpClients.verifyClosedOnce() = verify(exactly = 1) {
        standard.close()
        openAi.close()
        jev.close()
        mcp.close()
        externalModels.close()
    }

    @Test
    fun `provider resources close each distinct client exactly once`() {
        val clients = mockClients()

        clients.close()
        clients.close()

        clients.verifyClosedOnce()
    }

    @Test
    fun `same client instance is not closed twice`() {
        val client = mockk<HttpClient>(relaxed = true)
        val clients = ProviderHttpClients(client, client, client, mcp = client, externalModels = client)

        clients.close()

        verify(exactly = 1) { client.close() }
    }

    @Test
    fun `both close failures are preserved`() {
        val standardFailure = IllegalStateException("standard close failed")
        val openAiFailure = IllegalArgumentException("openAi close failed")
        val clients = mockClients()
        every { clients.standard.close() } throws standardFailure
        every { clients.openAi.close() } throws openAiFailure

        val thrown = assertFailsWith<IllegalStateException> { clients.close() }

        assertSame(standardFailure, thrown)
        assertSame(openAiFailure, thrown.suppressed.single())
        clients.verifyClosedOnce()
    }
}
