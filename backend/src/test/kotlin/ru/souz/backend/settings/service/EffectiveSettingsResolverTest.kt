package ru.souz.backend.settings.service

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import ru.souz.backend.http.BackendV1Exception
import kotlinx.coroutines.test.runTest
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.keys.model.UserProviderKey
import ru.souz.backend.keys.repository.UserProviderKeyRepository
import ru.souz.backend.settings.model.UserSettings
import ru.souz.backend.settings.repository.UserSettingsRepository
import ru.souz.backend.testutil.TestToolCatalog
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMModel.AiTunnelClaudeHaiku
import ru.souz.llms.LLMModel.AnthropicHaiku45
import ru.souz.llms.LLMModel.CodexGpt54
import ru.souz.llms.LLMModel.LocalQwen3_4B_Instruct_2507
import ru.souz.llms.LLMModel.OpenAICompatibleCustom
import ru.souz.llms.LLMModel.OpenAIGpt5Mini
import ru.souz.llms.LLMModel.QwenMax
import ru.souz.llms.LlmProvider
import ru.souz.llms.LlmProvider.AI_TUNNEL
import ru.souz.llms.LlmProvider.ANTHROPIC
import ru.souz.llms.LlmProvider.OPENAI
import ru.souz.llms.LlmProvider.QWEN
import ru.souz.llms.LocalModelAvailability

class EffectiveSettingsResolverTest {
    @Test
    fun `legacy and request selections enforce a UTF-8 byte budget before filtering unavailable names`() = runTest {
        val names = (0 until 256).map { "я".repeat(32) + it }.toSet()
        val repository = mockk<UserSettingsRepository>()
        val resolver = EffectiveSettingsResolver(
            baseSettingsProvider = BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, MapBackendConfigSource(emptyMap(), emptyMap())),
            userSettingsRepository = repository,
            userProviderKeyRepository = mockk(),
            featureFlags = BackendFeatureFlags(),
            toolCatalog = TestToolCatalog(),
        )
        // These fit in 16,384 UTF-16 units, but exceed that budget as UTF-8 bytes.
        for (override in listOf(false, true)) {
            coEvery { repository.get(USER) } returns UserSettings(
                USER, defaultModel = LLMModel.Max.alias, enabledTools = names.takeUnless { override },
            )
            val error = assertFailsWith<BackendV1Exception> {
                resolver.resolve(USER, UserSettingsOverrides(enabledTools = names.takeIf { override }))
            }
            assertEquals("enabledTools names must total at most 16384 UTF-8 bytes.", error.message)
        }
        assertFailsWith<BackendV1Exception> {
            UserSettingsService(repository, resolver, mockk(), mockk())
                .patch(USER, UserSettingsOverrides(enabledTools = names))
        }
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun `selects the default model with at most one stored key listing`() = runTest {
        val named = "test-chat"
        val cases = listOf(
            Case(null, selected = named, listings = 1, newUser = true, named = true),
            Case(QwenMax.alias, selected = named, listings = 1, named = true),
            Case(null, selected = named, listings = 1, newUser = true, named = true, region = "en"),
            Case(QwenMax.alias, selected = LocalQwen3_4B_Instruct_2507.alias, listings = 1, local = true, named = true),
            Case(null, selected = QwenMax.alias, listings = 1, unavailableLocalDefault = true, fallbacks = emptyList()),
            Case(null, selected = AiTunnelClaudeHaiku.alias, listings = 1, region = "en", keys = setOf(AI_TUNNEL),
                local = true, fallbacks = listOf(AiTunnelClaudeHaiku.alias, LocalQwen3_4B_Instruct_2507.alias)),
            Case(named, selected = named, listings = 0, named = true),
            Case(QwenMax.alias, requestModel = named, selected = named, listings = 0, named = true),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 1, region = "en", customOpenAi = true, keys = setOf(QWEN)),
            Case(QwenMax.alias, requestModel = AnthropicHaiku45.alias, selected = AnthropicHaiku45.alias, listings = 1, region = "en", keys = setOf(ANTHROPIC, QWEN)),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 0, region = "en", customOpenAi = true, serverKeys = setOf(QWEN)),
            Case(OpenAICompatibleCustom.alias, selected = OpenAICompatibleCustom.alias, listings = 0, region = "en", customOpenAi = true, serverKeys = setOf(OPENAI)),
            Case(CodexGpt54.alias, selected = CodexGpt54.alias, listings = 0, region = "en", customOpenAi = true, codex = true),
            Case(LLMModel.Max.alias, selected = LLMModel.Max.alias, listings = 0),
            Case(LocalQwen3_4B_Instruct_2507.alias, selected = LocalQwen3_4B_Instruct_2507.alias, listings = 0, local = true),
            Case(OpenAIGpt5Mini.alias, selected = OpenAICompatibleCustom.alias, listings = 1, region = "en", customOpenAi = true, keys = setOf(OPENAI)),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 1, region = "en", customOpenAi = true, codexToken = true),
            Case(QwenMax.alias, selected = AnthropicHaiku45.alias, listings = 1, keys = setOf(AI_TUNNEL, ANTHROPIC)),
            Case(QwenMax.alias, selected = AnthropicHaiku45.alias, listings = 1, region = "en", keys = setOf(AI_TUNNEL, ANTHROPIC)),
            Case(QwenMax.alias, selected = LocalQwen3_4B_Instruct_2507.alias, listings = 1, local = true),
            Case(LocalQwen3_4B_Instruct_2507.alias, selected = QwenMax.alias, listings = 1, keys = setOf(QWEN)),
            Case(LocalQwen3_4B_Instruct_2507.alias, selected = AiTunnelClaudeHaiku.alias, listings = 1, serverKeys = setOf(AI_TUNNEL)),
            Case(OpenAICompatibleCustom.alias, selected = QwenMax.alias, listings = 1, region = "en", customOpenAi = true, keys = setOf(QWEN)),
            Case(OpenAICompatibleCustom.alias, selected = OpenAIGpt5Mini.alias, listings = 1, region = "en", keys = setOf(OPENAI)),
            Case(null, selected = OpenAICompatibleCustom.alias, listings = 1, region = "en", customOpenAi = true, keys = setOf(OPENAI)),
            Case(
                null, selected = OpenAICompatibleCustom.alias, listings = 1, region = "en", customOpenAi = true,
                keys = setOf(OPENAI, ANTHROPIC), named = true, fallbacks = listOf("custom-model", AnthropicHaiku45.alias, named),
            ),
            Case(QwenMax.alias, selected = QwenMax.alias, listings = 0, supplied = setOf(QWEN)),
            Case(AiTunnelClaudeHaiku.alias, selected = QwenMax.alias, listings = 0, keys = setOf(AI_TUNNEL), supplied = emptySet()),
            Case(
                null, selected = QwenMax.alias, listings = 1,
                region = "en", customOpenAi = true, keys = setOf(QWEN), newUser = true,
            ),
            Case(
                null, selected = AnthropicHaiku45.alias, listings = 1,
                keys = setOf(ANTHROPIC, QWEN), serverDefault = AnthropicHaiku45, newUser = true,
            ),
            Case(null, selected = LLMModel.CodexGpt56Sol.alias, listings = 0, codex = true, serverDefault = LLMModel.CodexGpt56Sol),
            Case(null, selected = QwenMax.alias, listings = 0, keys = setOf(OPENAI), serverKeys = setOf(QWEN), serverDefault = QwenMax),
            Case(null, selected = QwenMax.alias, listings = 1, newUser = true, fallbacks = emptyList()),
            Case(null, selected = QwenMax.alias, listings = 1, newUser = true, codexToken = true),
            Case(null, selected = OpenAIGpt5Mini.alias, listings = 1, keys = setOf(OPENAI), serverKeys = setOf(QWEN), newUser = true),
            Case(
                null, selected = QwenMax.alias, listings = 0,
                keys = setOf(OPENAI), serverKeys = setOf(QWEN), serverDefault = QwenMax, newUser = true,
            ),
            Case(null, selected = LocalQwen3_4B_Instruct_2507.alias, listings = 1, local = true, newUser = true),
        )
        cases.forEachIndexed { index, case -> assertEquals(case, resolve(case), "Selection case $index") }
        assertFailsWith<BackendV1Exception> {
            resolve(Case("removed-model", selected = named, listings = 0))
        }
    }

    private suspend fun resolve(case: Case): Case {
        var listings = 0
        var created: UserSettings? = null
        val env = buildMap {
            put("APP_LANGUAGE", case.region)
            case.serverDefault?.let { put("GIGA_MODEL", it.alias) }
            if (QWEN in case.serverKeys) put("QWEN_KEY", SERVER_KEY)
            if (AI_TUNNEL in case.serverKeys) put("AITUNNEL_KEY", SERVER_KEY)
            if (ANTHROPIC in case.serverKeys) put("ANTHROPIC_API_KEY", SERVER_KEY)
            if (OPENAI in case.serverKeys) put("OPENAI_API_KEY", SERVER_KEY)
            if (case.customOpenAi) put("OPENAI_MODEL", "custom-model")
            if (case.codex || case.codexToken) put("CODEX_ACCESS_TOKEN", "access")
            if (case.codex) {
                put("CODEX_REFRESH_TOKEN", "refresh")
                put("CODEX_ACCOUNT_ID", "account")
                put("CODEX_EXPIRES_AT", Long.MAX_VALUE.toString())
            }
        }
        val localModels = object : LocalModelAvailability {
            override fun availableGigaModels() = listOfNotNull(LocalQwen3_4B_Instruct_2507.takeIf { case.local })
            override fun defaultGigaModel() = LocalQwen3_4B_Instruct_2507.takeIf { case.local || case.unavailableLocalDefault }
            override fun isProviderAvailable() = case.local
        }
        val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), localModels, MapBackendConfigSource(env, emptyMap()))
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
            namedModelNames = if (case.named) setOf("test-chat") else emptySet(),
            baseSettingsProvider = settings,
            userSettingsRepository = settingsRepository,
            userProviderKeyRepository = keyRepository,
            featureFlags = BackendFeatureFlags(),
            toolCatalog = TestToolCatalog(),
        )
        val resolved = resolver.resolve(USER, UserSettingsOverrides(defaultModel = case.requestModel), userManagedProviders = case.supplied)
        assertEquals(case.newUser, created != null)
        assertNull(created?.defaultModel, "New settings inherit the model until the user selects one")
        assertEquals(!case.newUser && case.model != null, resolved.hasSavedDefaultModel)
        val selection = case.copy(selected = resolved.defaultModel, listings = listings)
        return selection.copy(fallbacks = if (case.fallbacks == null) null else resolver.fallbackModels(USER))
    }
}

/** Resolution inputs with the expected selected model, stored key listings and fallback chain. */
private data class Case(
    val model: String?,
    val requestModel: String? = null,
    val selected: String,
    val listings: Int,
    val region: String = "ru",
    val keys: Set<LlmProvider> = emptySet(),
    val supplied: Set<LlmProvider>? = null,
    val serverKeys: Set<LlmProvider> = emptySet(),
    val customOpenAi: Boolean = false,
    val codex: Boolean = false,
    val codexToken: Boolean = false,
    val local: Boolean = false,
    val unavailableLocalDefault: Boolean = false,
    val newUser: Boolean = false,
    val named: Boolean = false,
    val serverDefault: LLMModel? = null,
    val fallbacks: List<String>? = null,
)

private const val USER = "user-1"
private const val SERVER_KEY = "server-key"
