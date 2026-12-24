package ru.souz.backend.http

import ru.souz.backend.keys.service.ModelConnections
import ru.souz.backend.client.ClientRestTransport
import ru.souz.backend.storage.postgres.PostgresClientDelivery
import ru.souz.backend.bootstrap.BackendBootstrapService
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.backend.chat.service.ChatService
import ru.souz.backend.chat.service.MessageService
import ru.souz.backend.client.PublicClientService
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.events.service.AgentEventService
import ru.souz.backend.execution.service.AgentExecutionService
import ru.souz.backend.hooks.HookService
import ru.souz.backend.keys.service.UserProviderKeyService
import ru.souz.backend.onboarding.BackendOnboardingService
import ru.souz.backend.options.service.OptionService
import ru.souz.backend.personality.PersonalitySync
import ru.souz.backend.settings.service.UserSettingsService
import ru.souz.backend.storage.postgres.PostgresReadinessProbe
import ru.souz.skilloauth.impl.SkillOAuthGatewayImpl
import ru.souz.backend.plugins.PluginAdministration
import ru.souz.jobs.JobService

internal data class BackendHttpDependencies(
    val personalitySync: PersonalitySync,
    val bootstrapService: BackendBootstrapService,
    val metrics: BackendMetrics,
    val selectedModel: suspend () -> String,
    val readinessProbe: PostgresReadinessProbe,
    val onboardingService: BackendOnboardingService,
    val userSettingsService: UserSettingsService,
    val modelConnections: ModelConnections,
    val providerKeyService: UserProviderKeyService,
    val chatService: ChatService,
    val messageService: MessageService,
    val executionService: AgentExecutionService,
    val optionService: OptionService,
    val eventService: AgentEventService,
    val publicClientService: PublicClientService,
    val hookService: HookService,
    val pluginAdministration: PluginAdministration? = null,
    val skillOAuthGatewayImpl: SkillOAuthGatewayImpl? = null,
    val featureFlags: BackendFeatureFlags,
    val trustedProxyToken: () -> String?,
    val clientRestTransport: ClientRestTransport,
    val clientDelivery: PostgresClientDelivery,
    val jobService: JobService,
    val ensureTrustedUser: suspend (String) -> Unit,
)
