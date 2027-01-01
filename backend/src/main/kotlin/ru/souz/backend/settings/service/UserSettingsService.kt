package ru.souz.backend.settings.service

import io.ktor.client.HttpClient
import java.time.Instant
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.http.invalidV1Request
import ru.souz.backend.mcp.McpConnectionProfiles
import ru.souz.backend.settings.model.EffectiveUserSettings
import ru.souz.backend.settings.model.PersonalitySnapshot
import ru.souz.backend.settings.model.UserSettings
import ru.souz.backend.settings.model.UserMcpServer
import ru.souz.backend.settings.repository.UserSettingsRepository
import ru.souz.llms.findLLMModel
import ru.souz.llms.LlmProvider
import ru.souz.mcp.McpConnectionCheck
import ru.souz.mcp.McpConnectionRejected
import ru.souz.mcp.McpHttpSession

data class ResolvedUserSettings(val effective: EffectiveUserSettings, val personality: PersonalitySnapshot)

class UserSettingsService(
    private val userSettingsRepository: UserSettingsRepository,
    private val effectiveSettingsResolver: EffectiveSettingsResolver,
    private val mcpProfiles: McpConnectionProfiles,
    private val mcpHttpClient: HttpClient,
) {
    val namedModelNames: Set<String> get() = effectiveSettingsResolver.namedModelNames
    val advertisedToolNames: Set<String> get() = effectiveSettingsResolver.advertisedToolNames

    suspend fun get(
        userId: String,
        userManagedProviders: Set<LlmProvider>? = null,
        availableToolNames: Set<String> = advertisedToolNames,
    ): ResolvedUserSettings = ResolvedUserSettings(
        effectiveSettingsResolver.resolve(
            userId, userManagedProviders = userManagedProviders, availableToolNames = availableToolNames,
        ),
        userSettingsRepository.personality(userId),
    )

    internal suspend fun authorizeMcpServer(userId: String, serverId: String, server: UserMcpServer): String {
        val normalized = validatedMcpServer(serverId, server)
        val grant = try {
            mcpProfiles.oauthGrant(userId, serverId, normalized)
        } catch (rejected: McpConnectionRejected) {
            throw invalidV1Request(rejected.message)
        }
        return grant.authorizationUrl()
    }

    internal suspend fun checkMcpServer(userId: String, serverId: String, server: UserMcpServer): McpConnectionCheck {
        val normalized = validatedMcpServer(serverId, server)
        if (!normalized.enabled) return McpConnectionCheck.UNAVAILABLE
        val connection = try {
            mcpProfiles.connection(userId, serverId, normalized)
        } catch (rejected: McpConnectionRejected) {
            if (normalized.oauthProvider != null) throw invalidV1Request(rejected.message)
            return McpConnectionCheck.AUTHORIZATION_REQUIRED
        }
        return McpHttpSession.check(mcpHttpClient, requireNotNull(normalized.url), connection)
    }

    suspend fun patch(userId: String, overrides: UserSettingsOverrides): ResolvedUserSettings {
        if (overrides.defaultModel?.let(::findLLMModel)?.provider == LlmProvider.GIGA) {
            throw invalidV1Request(BackendLlmSupport.GIGA_UNSUPPORTED_MESSAGE)
        }
        val now = Instant.now()
        val existing = userSettingsRepository.get(userId) ?: UserSettings(userId = userId, createdAt = now)
        val updated = existing.copy(
            defaultModel = overrides.defaultModel ?: existing.defaultModel,
            temperature = overrides.temperature ?: existing.temperature,
            locale = overrides.locale ?: existing.locale,
            timeZone = overrides.timeZone ?: existing.timeZone,
            systemPrompt = overrides.systemPrompt ?: existing.systemPrompt,
            enabledTools = overrides.enabledTools ?: existing.enabledTools,
            showToolEvents = overrides.showToolEvents ?: existing.showToolEvents,
            streamingMessages = overrides.streamingMessages ?: existing.streamingMessages,
            narrateSteps = overrides.narrateSteps ?: existing.narrateSteps,
            intermediateMessages = overrides.intermediateMessages ?: existing.intermediateMessages,
            schemaVersion = UserSettings.CURRENT_SCHEMA_VERSION,
            interfaceLanguage = overrides.interfaceLanguage ?: existing.interfaceLanguage,
            requestTimeoutMillis = overrides.requestTimeoutMillis ?: existing.requestTimeoutMillis,
            useFewShotExamples = overrides.useFewShotExamples ?: existing.useFewShotExamples,
            mcp = overrides.mcp?.let { validatedMcpServers(userId, it, mcpProfiles) } ?: existing.mcp,
            updatedAt = now,
        )
        val resolved = effectiveSettingsResolver.resolveForPatch(updated, overrides.defaultModel)
        val personality = userSettingsRepository.personality(userId)
        userSettingsRepository.save(updated)
        return ResolvedUserSettings(resolved, personality)
    }
}
