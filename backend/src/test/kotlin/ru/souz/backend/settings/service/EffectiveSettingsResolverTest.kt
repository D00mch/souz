package ru.souz.backend.settings.service

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import ru.souz.backend.http.BackendV1Exception
import kotlinx.coroutines.test.runTest
import ru.souz.agent.spi.ModelRouting
import ru.souz.agent.spi.RoutedModel
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.config.NamedLlmConfig
import ru.souz.backend.config.NamedLlmModel
import ru.souz.backend.execution.service.AgentExecutionRequestFactory
import ru.souz.backend.keys.model.UserProviderKey
import ru.souz.backend.keys.repository.UserProviderKeyRepository
import ru.souz.backend.keys.service.ModelConnections
import ru.souz.backend.settings.model.UserSettings
import ru.souz.backend.settings.repository.UserSettingsRepository
import ru.souz.backend.testutil.TestToolCatalog
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMModel.AiTunnelClaudeHaiku
import ru.souz.llms.LLMModel.AnthropicHaiku45
import ru.souz.llms.LLMModel.CodexGpt54
import ru.souz.llms.LLMModel.OpenAICompatibleCustom
import ru.souz.llms.LLMModel.OpenAIGpt5Mini
import ru.souz.llms.LLMModel.QwenMax
import ru.souz.llms.LlmProvider
import ru.souz.llms.LlmProvider.AI_TUNNEL
import ru.souz.llms.LlmProvider.ANTHROPIC
import ru.souz.llms.LlmProvider.OPENAI
import ru.souz.llms.LlmProvider.QWEN

class EffectiveSettingsResolverTest {
    @Test
    fun `a routed turn loads the saved connection only once`() = runTest {
        val alias = "external-test-${UUID.randomUUID()}"
        val model = NamedLlmModel.OpenAI("upstream", "https://example.test", "key")
        val connections = mockk<ModelConnections>()
        coEvery { connections.resolve(USER, alias, null) } returns model
        val repository = mockk<UserSettingsRepository>()
        coEvery { repository.get(USER) } returns UserSettings(USER, defaultModel = alias)
        val config = MapBackendConfigSource(mapOf("OPENAI_API_KEY" to "test"))
        val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), config)
        val resolver = EffectiveSettingsResolver(settings, repository, mockk(), BackendFeatureFlags(), TestToolCatalog(), connections)
        val target = RoutedModel(OpenAIGpt5Mini.alias, OPENAI)
        val factory = AgentExecutionRequestFactory(resolver, modelRouting = ModelRouting(target, target))

        val request = factory.prepareChatTurn(USER, UUID.randomUUID(), "hello").runtimeRequest
        assertEquals(alias, request.routing?.complex?.model)
        assertEquals(model, request.externalModel)
        coVerify(exactly = 1) { connections.resolve(USER, alias, null) }
        coVerify(exactly = 0) { connections.contains(USER, alias) }
    }

    @Test
    fun `selects the default model with at most one stored key listing`() = runTest {
        val named = "test-chat"
        val cases = listOf(
            Case(null, selected = named, listings = 1, newUser = true, named = true),
            Case(QwenMax.alias, selected = named, listings = 1, named = true),
            Case(null, selected = named, listings = 1, newUser = true, named = true, language = "en"),
            Case(named, selected = named, listings = 0, named = true),
            Case(QwenMax.alias, requestModel = named, selected = named, listings = 0, named = true),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 1, language = "en", customOpenAi = true, keys = setOf(QWEN)),
            Case(QwenMax.alias, requestModel = AnthropicHaiku45.alias, selected = AnthropicHaiku45.alias, listings = 1, language = "en", keys = setOf(ANTHROPIC, QWEN)),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 0, language = "en", customOpenAi = true, serverKeys = setOf(QWEN)),
            Case(OpenAICompatibleCustom.alias, selected = OpenAICompatibleCustom.alias, listings = 0, language = "en", customOpenAi = true, serverKeys = setOf(OPENAI)),
            Case(CodexGpt54.alias, selected = CodexGpt54.alias, listings = 0, language = "en", customOpenAi = true, codex = true),
            Case(LLMModel.Max.alias, selected = LLMModel.Max.alias, listings = 0),
            Case(OpenAIGpt5Mini.alias, selected = OpenAICompatibleCustom.alias, listings = 1, language = "en", customOpenAi = true, keys = setOf(OPENAI)),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 1, language = "en", customOpenAi = true),
            Case(QwenMax.alias, selected = AnthropicHaiku45.alias, listings = 1, keys = setOf(AI_TUNNEL, ANTHROPIC)),
            Case(QwenMax.alias, selected = AnthropicHaiku45.alias, listings = 1, language = "en", keys = setOf(AI_TUNNEL, ANTHROPIC)),
            Case(OpenAICompatibleCustom.alias, selected = QwenMax.alias, listings = 1, language = "en", customOpenAi = true, keys = setOf(QWEN)),
            Case(OpenAICompatibleCustom.alias, selected = OpenAIGpt5Mini.alias, listings = 1, language = "en", keys = setOf(OPENAI)),
            Case(null, selected = OpenAICompatibleCustom.alias, listings = 1, language = "en", customOpenAi = true, keys = setOf(OPENAI)),
            Case(
                null, selected = OpenAICompatibleCustom.alias, listings = 1, language = "en", customOpenAi = true,
                keys = setOf(OPENAI, ANTHROPIC), named = true,
            ),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 0, supplied = setOf(QWEN)),
            Case(AiTunnelClaudeHaiku.alias, selected = QwenMax.alias, listings = 0, keys = setOf(AI_TUNNEL), supplied = emptySet()),
            Case(
                null, selected = QwenMax.alias, listings = 1,
                language = "en", customOpenAi = true, keys = setOf(QWEN), newUser = true,
            ),
            Case(
                null, selected = AnthropicHaiku45.alias, listings = 1,
                keys = setOf(ANTHROPIC, QWEN), serverDefault = AnthropicHaiku45, newUser = true,
            ),
            Case(null, selected = LLMModel.CodexGpt56Sol.alias, listings = 0, codex = true, serverDefault = LLMModel.CodexGpt56Sol),
            Case(null, selected = QwenMax.alias, listings = 0, keys = setOf(OPENAI), serverKeys = setOf(QWEN), serverDefault = QwenMax),
            Case(null, selected = QwenMax.alias, listings = 1, newUser = true),
            Case(null, selected = QwenMax.alias, listings = 1, newUser = true, codexToken = true),
            Case(
                null, selected = OpenAIGpt5Mini.alias, listings = 1,
                keys = setOf(OPENAI), serverKeys = setOf(QWEN), newUser = true,
            ),
            Case(
                null, selected = QwenMax.alias, listings = 0,
                keys = setOf(OPENAI), serverKeys = setOf(QWEN), serverDefault = QwenMax, newUser = true,
            ),
        ) + listOf("en", "ru").map { language ->
            Case(
                null, selected = OpenAICompatibleCustom.alias, listings = 1, language = language,
                keys = setOf(OPENAI, ANTHROPIC, AI_TUNNEL), serverKeys = setOf(QWEN), codex = true, customOpenAi = true,
                named = true,
            )
        }
        cases.forEachIndexed { index, case -> assertEquals(case, resolve(case), "Selection case $index") }
        assertFailsWith<BackendV1Exception> {
            resolve(Case("removed-model", selected = named, listings = 0))
        }
    }

    private suspend fun resolve(case: Case): Case {
        var listings = 0
        var created: UserSettings? = null
        val env = buildMap {
            put("APP_LANGUAGE", case.language)
            case.serverDefault?.let { put("GIGA_MODEL", it.alias) }
            if (QWEN in case.serverKeys) put("QWEN_KEY", "server-key")
            if (AI_TUNNEL in case.serverKeys) put("AITUNNEL_KEY", "server-key")
            if (ANTHROPIC in case.serverKeys) put("ANTHROPIC_API_KEY", "server-key")
            if (OPENAI in case.serverKeys) put("OPENAI_API_KEY", "server-key")
            if (case.customOpenAi) put("OPENAI_MODEL", "custom-model")
            if (case.codex || case.codexToken) put("CODEX_ACCESS_TOKEN", "access")
            if (case.codex) {
                put("CODEX_REFRESH_TOKEN", "refresh")
                put("CODEX_ACCOUNT_ID", "account")
                put("CODEX_EXPIRES_AT", Long.MAX_VALUE.toString())
            }
        }
        val models = if (case.named) mapOf("test-chat" to NamedLlmModel.OpenAI("chat", "https://local", "key")) else emptyMap()
        val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), MapBackendConfigSource(env), NamedLlmConfig(models))
        val settingsRepository = mockk<UserSettingsRepository>()
        coEvery { settingsRepository.get(USER) } returns
            if (case.newUser) null else UserSettings(USER, defaultModel = case.model)
        coEvery { settingsRepository.save(any()) } answers { firstArg<UserSettings>().also { created = it } }
        val keyRepository = mockk<UserProviderKeyRepository> {
            coEvery { list(USER) } answers {
                listings++
                case.keys.map { UserProviderKey(userId = USER, provider = it, encryptedApiKey = "encrypted", keyHint = "...key") }
            }
        }
        val resolver = EffectiveSettingsResolver(
            baseSettingsProvider = settings,
            userSettingsRepository = settingsRepository,
            userProviderKeyRepository = keyRepository,
            featureFlags = BackendFeatureFlags(),
            toolCatalog = TestToolCatalog(),
        )
        val resolved = resolver.resolve(USER, UserSettingsOverrides(defaultModel = case.requestModel), userManagedProviders = case.supplied)
        assertEquals(case.newUser, created != null)
        assertNull(created?.defaultModel, "New settings inherit the model until the user selects one")
        return case.copy(selected = resolved.defaultModel, listings = listings)
    }
}

/** Resolution inputs with the expected selected model and stored key listings. */
private data class Case(
    val model: String?,
    val requestModel: String? = null,
    val selected: String,
    val listings: Int,
    val language: String = "ru",
    val keys: Set<LlmProvider> = emptySet(),
    val supplied: Set<LlmProvider>? = null,
    val serverKeys: Set<LlmProvider> = emptySet(),
    val customOpenAi: Boolean = false,
    val codex: Boolean = false,
    val codexToken: Boolean = false,
    val newUser: Boolean = false,
    val named: Boolean = false,
    val serverDefault: LLMModel? = null,
)

private const val USER = "user-1"
