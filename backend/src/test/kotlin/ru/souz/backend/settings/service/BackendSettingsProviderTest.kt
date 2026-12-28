package ru.souz.backend.settings.service

import ru.souz.agent.spi.ModelRouting
import ru.souz.agent.spi.RoutedModel
import ru.souz.backend.config.loadNamedModels
import ru.souz.backend.llm.withNamedLlmConfig
import ru.souz.backend.llm.NAMED_LLM_CONFIG
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ru.souz.backend.config.BackendConfigSource
import ru.souz.backend.config.NamedLlmModel
import ru.souz.db.CodexCredentials
import ru.souz.backend.settings.repository.BackendServerPreferenceStore
import ru.souz.llms.LLMModel
import ru.souz.llms.LlmProvider
import ru.souz.llms.LocalModelAvailability
import ru.souz.db.SUBAGENT_MODELS_JSON
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class BackendSettingsProviderTest {
    @Test
    fun `subagent deadline uses deploy precedence and rejects invalid values at startup`() {
        val key = "SUBAGENT_TASK_TIMEOUT_MS"
        assertEquals(10.minutes, provider().subagentTaskTimeout)
        assertEquals(1.milliseconds, provider(env = mapOf(key to "1")).subagentTaskTimeout)
        assertEquals(3000.milliseconds, provider(properties = mapOf(key to "3000")).subagentTaskTimeout)
        assertEquals(1250.milliseconds, provider(env = mapOf(key to " 1250 "),
            properties = mapOf(key to "3000")).subagentTaskTimeout)
        for (value in listOf("0", "-1", "1.5", "invalid", "", " ", "9223372036854775807", "9223372036854775808")) {
            val error = assertFailsWith<IllegalArgumentException> { provider(env = mapOf(key to value)) }
            assertTrue(key in error.message.orEmpty())
            assertFailsWith<IllegalArgumentException> { provider(properties = mapOf(key to value)) }
        }
    }

    @Test
    fun `summary output limit validates server settings at startup`() {
        val key = "SUMMARIZATION_MAX_OUTPUT_TOKENS"
        assertEquals(2_048, provider().summarizationMaxOutputTokens)
        assertEquals(3_072, provider(properties = mapOf(key to "3072")).summarizationMaxOutputTokens)
        assertEquals(1, provider(env = mapOf(key to " 1 "), properties = mapOf(key to "3072")).summarizationMaxOutputTokens)
        for (value in listOf("0", "-1", "", "invalid", "1.5", "2147483648")) {
            val error = assertFailsWith<IllegalArgumentException> { provider(env = mapOf(key to value)) }
            assertTrue(key in error.message.orEmpty())
        }
    }

    @Test
    fun `one server context window is loaded and validated at startup`() {
        assertEquals(125_000, provider().contextSize)
        assertEquals(24_000, provider(env = mapOf("CONTEXT_SIZE" to "24000")).contextSize)
        assertEquals(64_000, provider(properties = mapOf("CONTEXT_SIZE" to "64000")).contextSize)
        assertEquals(125_000, provider(env = mapOf("CONTEXT_SIZE" to " 125000 "),
            properties = mapOf("CONTEXT_SIZE" to "64000")).contextSize)
        for (value in listOf("0", "-1", "23999", "1.5", "invalid", "", " ", "2147483648")) {
            assertFailsWith<IllegalArgumentException> { provider(env = mapOf("CONTEXT_SIZE" to value)) }
        }
        // The removed summary setting cannot change the server window.
        assertEquals(125_000, provider(env = mapOf("OPENAI_SUMMARIZATION_CONTEXT_SIZE" to "1")).contextSize)
    }

    @Test
    fun `named models load independent connections and reject broken configuration`() {
        val valid = NAMED_LLM_CONFIG.replace("\"modelId\":\"shared-model\"", """"modelId":"shared-model","parameters":{"top_p":0.8}"""
        ).replace("\"models\":", """"reasoningEfforts":{"${LLMModel.CodexGpt56Sol.name}":"low"},"models":""")
        withNamedLlmConfig(valid) { source ->
            val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source)
            assertEquals(setOf("test-chat", "tv-agent"), source.loadNamedModels().models.keys)
            assertEquals(mapOf("tv-agent" to LlmProvider.OPENAI), settings.subagentModels)
            assertEquals("https://router.test/v1", settings.openaiSummarizationBaseUrl)
            assertEquals("router-secret", settings.openaiSummarizationApiKey)
            assertEquals("shared-model", settings.openaiSummarizationModel)
            assertEquals("""{"top_p":0.8}""", settings.openaiSummarizationParameters)
            assertEquals(mapOf(LLMModel.CodexGpt56Sol.alias to "low"), source.loadNamedModels().reasoningEfforts)
        }
        withNamedLlmConfig { source -> assertNull((source.loadNamedModels().models.getValue("test-chat") as NamedLlmModel.OpenAI).parameters) }
        for (port in listOf(1, 65535)) {
            withNamedLlmConfig(valid.replace("router.test/v1", "router.test:$port/v1")) { source ->
                val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source)
                assertEquals("https://router.test:$port/v1", settings.openaiSummarizationBaseUrl)
            }
        }
        listOf(
            valid.replace("EXPERIMENT_KEY", "MISSING_KEY"),
            valid.replace("\"summarization\": {", "\"summarization\": {\"contextSize\":32000,"),
            valid.replace("\"connection\":\"experiment\"", "\"connection\":\"missing\""),
            valid.replace("test-chat", "QwenMax"),
            valid.replace("\"model\":\"tv-agent\"", "\"model\":\"missing\""),
            valid.replace("\"models\":", "\"unknownField\":{},\"models\":"),
            valid + " {}",
            valid.replace("\"subagentModels\": [\"tv-agent\"]", "\"subagentModels\": [\"missing\"]"),
            valid.replace("https://router.test/v1", "file:///tmp/model"),
            valid.replace("https://router.test/v1", "https://router.test:99999/v1"),
            valid.replace("https://router.test/v1", "https://router.test:0/v1"),
            valid.replace("https://router.test/v1", "https://user:secret@router.test/v1"),
            valid.replace("\"models\":", "\"models\":{},\"models\":"),
            valid.replace("\"top_p\":0.8", "\"tools\":[]"),
            valid.replace("{\"top_p\":0.8}", "null"),
            valid.replace("\"top_p\":0.8", "\"top_p\":0.8,\"top_p\":0.9"),
            valid.replace(LLMModel.CodexGpt56Sol.name, "missing"),
            valid.replace(LLMModel.CodexGpt56Sol.name, LLMModel.OpenAICompatibleCustom.alias),
            valid.replace(LLMModel.CodexGpt56Sol.name, LLMModel.AnthropicSonnet45.alias),
            valid.replace("\"low\"", "false"),
            valid.replace("\"low\"", "\" \""),
            valid.replace("\"low\"", "\"low\",\"${LLMModel.CodexGpt56Sol.alias}\":\"high\""),
        ).forEach { json ->
            withNamedLlmConfig(json) { source ->
                assertFailsWith<Exception> { BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source) }
            }
        }
    }

    @Test
    fun `routing resolves named and built-in models and rejects broken blocks`() {
        val complex = """, "complex": {"model":"${LLMModel.Max.name}"}"""
        val valid = NAMED_LLM_CONFIG.trimEnd().removeSuffix("}") +
            """, "routing": {"simple": {"model":"tv-agent"}$complex}}"""
        withNamedLlmConfig(valid) { source ->
            assertEquals(
                ModelRouting(RoutedModel("tv-agent", LlmProvider.OPENAI), RoutedModel(LLMModel.Max.alias, LLMModel.Max.provider)),
                source.loadNamedModels().routing,
            )
        }
        withNamedLlmConfig { source -> assertNull(source.loadNamedModels().routing) }
        (listOf("missing", LLMModel.OpenAICompatibleCustom.alias).map {
            valid.replace("\"simple\": {\"model\":\"tv-agent\"}", "\"simple\": {\"model\":\"$it\"}")
        } + valid.replace(complex, "")).forEach { json ->
            withNamedLlmConfig(json) { source -> assertFailsWith<IllegalArgumentException> { source.loadNamedModels() } }
        }
    }

    @Test
    fun `named model names cannot collide with legacy routing`() {
        for ((key, value) in mapOf("OPENAI_MODEL" to " test-chat ", SUBAGENT_MODELS_JSON to """{"OPENAI":["tv-agent"]}""")) {
            withNamedLlmConfig(environment = mapOf(key to value)) { source ->
                assertFailsWith<IllegalArgumentException> { BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source) }
            }
        }
    }

    @Test
    fun `subagent configuration uses deploy precedence and rejects unsupported or invalid values`() {
        val property = mapOf(SUBAGENT_MODELS_JSON to """{"ANTHROPIC":["property-model"]}""")
        assertTrue(provider().subagentModels.isEmpty())
        assertEquals(mapOf("property-model" to LlmProvider.ANTHROPIC), provider(properties = property).subagentModels)
        assertEquals(
            mapOf("env-model" to LlmProvider.OPENAI),
            provider(env = mapOf(SUBAGENT_MODELS_JSON to """{"OPENAI":["env-model"]}"""), properties = property).subagentModels,
        )
        listOf("broken", " ", """{"GIGA":["model"]}""", """{"OPENAI":["x"],"ANTHROPIC":["x"]}""").forEach {
            assertFailsWith<IllegalArgumentException> { provider(env = mapOf(SUBAGENT_MODELS_JSON to it)) }
        }
    }

    @Test
    fun `Codex requires a complete login and ignores rejected deployment credentials until replaced`() {
        val store = MapBackendServerPreferenceStore()
        val env = mapOf("CODEX_ACCESS_TOKEN" to "access", "CODEX_REFRESH_TOKEN" to "refresh",
            "CODEX_ACCOUNT_ID" to "account", "CODEX_EXPIRES_AT" to "1800000000")
        for (key in env.keys) assertNull(provider(env = env - key).codexCredentials)
        val settings = provider(store, env)
        assertTrue(settings.hasKey(LlmProvider.CODEX))
        for (key in env.keys) {
            store.codexState = env - key
            assertNull(provider(store, env).codexCredentials, "Stored login missing $key must not use a deployment field")
            store.codexState = env + (key to " ")
            assertNull(provider(store, env).codexCredentials, "Stored login with blank $key must not use a deployment field")
        }
        settings.codexCredentials = CodexCredentials("rotated", "new", "account", Long.MAX_VALUE)
        assertEquals("rotated", provider(store, env).codexCredentials?.accessToken)
        settings.codexCredentials = null
        assertNull(provider(store, env).codexCredentials)
        assertEquals("replacement", provider(store, env + ("CODEX_REFRESH_TOKEN" to "replacement")).codexCredentials?.refreshToken)
    }

    @Test
    fun `cascades validate canonical stages and provider specific fields at startup`() {
        val json = """{
            "models":{"swift":{"provider":"codex","modelId":"custom","timeoutMs":1200}},
            "cascades":{"pair":["swift","CodexGpt61Sol"]},
            "subagentModels":["pair"],"routing":{"simple":{"model":"swift"},"complex":{"model":"pair"}}
        }"""
        withNamedLlmConfig(json) { source ->
            val settings = BackendSettingsProvider(MapBackendServerPreferenceStore(), NoLocalModels, source)
            assertEquals(LlmProvider.CODEX, settings.subagentModels["pair"])
            assertEquals(RoutedModel("pair", LlmProvider.CODEX), settings.namedModels.routing?.complex)
        }
        for (invalid in listOf(
            json.replace("1200", "0"), json.replace("1200", "300001"), json.replace("1200", "1.5"),
            json.replace("CodexGpt61Sol", "pair"), json.replace("CodexGpt61Sol", "QwenMax"),
            json.replace("\"swift\",", "\"gpt-6.1-sol\","), json.replace("pair", "swift"),
            json.replace("\"timeoutMs\":1200", "\"parameters\":{}"),
            json.replace("\"timeoutMs\":1200", "\"serviceTier\":\"invalid\""),
            json.replace("\"timeoutMs\":1200", "\"authBaseUrl\":\"https://user@host\""),
            json.replace("\"subagentModels\"", "\"summarization\":{\"model\":\"swift\"},\"subagentModels\""),
        )) withNamedLlmConfig(invalid) { source -> assertFailsWith<IllegalArgumentException>(invalid) { source.loadNamedModels() } }
    }

    @Test
    fun `backend deploy config controls non codex provider settings`() {
        val provider = provider(
            env = mapOf(
                "APP_LANGUAGE" to "en",
                "GIGA_MODEL" to "gpt-5.2",
                "OPENAI_API_KEY" to "openai-key",
                "OPENAI_MODEL" to "custom-model",
                "OPENAI_SUMMARIZATION_API_KEY" to "  summary-key  ",
                "OPENAI_SUMMARIZATION_BASE_URL" to "  https://summary.test/v1/  ",
                "OPENAI_SUMMARIZATION_MODEL" to "  provider-summary-model  ",
                "OPENAI_SUMMARIZATION_PARAMETERS" to """{"reasoning_effort":"low","anotherOne":false}""",
                "REQUEST_TIMEOUT_MILLIS" to "45000",
            ),
        )

        assertEquals("en", provider.regionProfile)
        assertEquals(LLMModel.OpenAIGpt52, provider.gigaModel)
        assertEquals("openai-key", provider.openaiKey)
        assertEquals("custom-model", provider.openaiModel)
        assertEquals("summary-key", provider.openaiSummarizationApiKey)
        assertEquals("https://summary.test/v1/", provider.openaiSummarizationBaseUrl)
        assertEquals("provider-summary-model", provider.openaiSummarizationModel)
        assertEquals("""{"reasoning_effort":"low","anotherOne":false}""", provider.openaiSummarizationParameters)
        assertEquals(45_000L, provider.requestTimeoutMillis)
        assertTrue(provider.hasKey(LlmProvider.OPENAI))
        assertNull(provider(env = mapOf("OPENAI_SUMMARIZATION_API_KEY" to "  ")).openaiSummarizationApiKey)
        assertNull(provider(env = mapOf("OPENAI_SUMMARIZATION_BASE_URL" to "  ")).openaiSummarizationBaseUrl)
        assertNull(provider(env = mapOf("OPENAI_SUMMARIZATION_MODEL" to "  ")).openaiSummarizationModel)
        assertNull(provider(env = mapOf("OPENAI_SUMMARIZATION_PARAMETERS" to "  ")).openaiSummarizationParameters)
    }

    private fun provider(
        store: MapBackendServerPreferenceStore = MapBackendServerPreferenceStore(),
        env: Map<String, String> = emptyMap(),
        properties: Map<String, String> = emptyMap(),
    ): BackendSettingsProvider =
        BackendSettingsProvider(
            preferenceStore = store,
            localProviderAvailability = NoLocalModels,
            source = MapBackendConfigSource(env, properties),
        )
}

internal class MapBackendConfigSource(
    private val env: Map<String, String>,
    private val properties: Map<String, String>,
) : BackendConfigSource {
    override fun env(key: String): String? = env[key]

    override fun property(key: String): String? = properties[key]
}

internal class MapBackendServerPreferenceStore : BackendServerPreferenceStore {
    override var codexState = emptyMap<String, String>()
}

internal object NoLocalModels : LocalModelAvailability {
    override fun availableGigaModels(): List<LLMModel> = emptyList()

    override fun defaultGigaModel(): LLMModel? = null

    override fun isProviderAvailable(): Boolean = false
}
