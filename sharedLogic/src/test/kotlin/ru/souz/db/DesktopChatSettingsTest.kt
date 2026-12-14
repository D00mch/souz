package ru.souz.db

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ru.souz.llms.LLMModel
import ru.souz.llms.LlmProvider
import ru.souz.llms.local.LocalProviderAvailability

class DesktopChatSettingsTest {
    private val stored = mutableMapOf<String, String>()
    private val prefs = mockk<Preferences>()
    private val localModels = mockk<LocalProviderAvailability>()

    @BeforeTest
    fun setUp() {
        every { prefs.get(any(), any()) } answers { stored[firstArg()] ?: secondArg() }
        mockkObject(ConfigStore)
        every { ConfigStore.prefs } returns prefs
        every { ConfigStore.put(any(), any()) } answers { stored[firstArg()] = secondArg<Any>().toString() }
        every { localModels.availableGigaModels() } returns emptyList()
        every { localModels.defaultGigaModel() } returns null
    }

    @AfterTest
    fun tearDown() = unmockkObject(ConfigStore)

    @Test
    fun `Codex migration rotates one encrypted snapshot and disconnect suppresses legacy credentials`() {
        val masterKey = "SOUZ_MASTER_KEY"
        val previous = System.getProperty(masterKey)
        System.setProperty(masterKey, "desktop-codex-fixture")
        try {
            every { prefs.put(any(), any()) } answers { stored[firstArg()] = secondArg() }
            every { ConfigStore.rm(any()) } answers { stored.remove(firstArg()); Unit }
            every { ConfigStore.contains(any()) } answers { stored[firstArg()]?.isNotBlank() == true }
            every { ConfigStore.put(any(), any()) } answers {
                stored[firstArg()] = SecretPrefsCodec.encodeForStorage(firstArg(), secondArg<String>())
            }
            val legacy = mapOf(
                SettingsProviderImpl.CODEX_ACCESS_TOKEN to "old-access",
                SettingsProviderImpl.CODEX_REFRESH_TOKEN to "old-refresh",
                SettingsProviderImpl.CODEX_ACCOUNT_ID to "old-account",
                SettingsProviderImpl.CODEX_EXPIRES_AT to "1000",
            )
            stored.putAll(legacy)
            val settings = SettingsProviderImpl(ConfigStore, localModels)
            assertEquals("old-access", settings.codexCredentials?.accessToken)
            stored.remove(SettingsProviderImpl.CODEX_ACCOUNT_ID)
            assertNull(settings.codexCredentials)
            stored.putAll(legacy)
            settings.codexCredentials = CodexCredentials("new-access", "new-refresh", "new-account", 2000)
            assertTrue(stored.getValue(SettingsProviderImpl.CODEX_OAUTH).startsWith("enc:v1:"))
            assertFalse(legacy.keys.any(stored::containsKey))
            assertEquals("new-refresh", SettingsProviderImpl(ConfigStore, localModels).codexCredentials?.refreshToken)
            settings.codexCredentials = null
            stored.putAll(legacy) // An interrupted retirement cannot resurrect the old login.
            assertNull(SettingsProviderImpl(ConfigStore, localModels).codexCredentials)
            assertFalse(settings.hasKey(LlmProvider.CODEX))
        } finally {
            if (previous == null) System.clearProperty(masterKey) else System.setProperty(masterKey, previous)
        }
    }

    @Test
    fun `stored cloud model aliases survive language changes and reloads`() {
        for ((language, model) in listOf(REGION_RU to LLMModel.Pro, REGION_EN to LLMModel.OpenAIGpt52)) {
            stored["APP_LANGUAGE"] = language
            stored["GIGA_MODEL"] = model.name
            val settings = SettingsProviderImpl(ConfigStore, localModels)
            assertEquals(model, settings.gigaModel)
            settings.regionProfile = if (language == REGION_EN) REGION_RU else REGION_EN
            assertEquals(model, SettingsProviderImpl(ConfigStore, localModels).gigaModel)
            assertEquals(model.name, stored["GIGA_MODEL"])
        }
    }

    @Test
    fun `automatic chat default uses keys and a supported local model in both languages`() {
        val settings = spyk(SettingsProviderImpl(ConfigStore, localModels))
        val local = LLMModel.LocalQwen3_4B_Instruct_2507
        val providers = mutableSetOf(LlmProvider.LOCAL)
        every { settings.hasKey(any<LlmProvider>()) } answers { firstArg<LlmProvider>() in providers }
        every { localModels.defaultGigaModel() } returns local
        assertEquals(LLMModel.QwenMax, settings.gigaModel)
        every { localModels.availableGigaModels() } returns listOf(local)
        assertEquals(local, settings.gigaModel)

        providers += setOf(LlmProvider.OPENAI, LlmProvider.GIGA)
        for (language in listOf(REGION_RU, REGION_EN)) {
            settings.regionProfile = language
            assertEquals(LLMModel.OpenAIGpt5Mini, settings.gigaModel)
            stored["OPENAI_MODEL"] = "provider-model"
            assertEquals(LLMModel.OpenAICompatibleCustom, settings.gigaModel)
            stored.remove("OPENAI_MODEL")
        }
        providers -= LlmProvider.OPENAI
        assertEquals(LLMModel.Max, settings.gigaModel)
    }
}
