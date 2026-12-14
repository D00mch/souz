package ru.souz.backend.app

import org.kodein.di.DI
import org.kodein.di.direct
import org.kodein.di.instance
import org.kodein.di.instanceOrNull
import kotlinx.coroutines.runBlocking
import ru.souz.backend.attachments.AttachmentCleanupWorker
import ru.souz.backend.attachments.PreparedAttachmentWorkspace
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.client.ClientThreadRecoveryService
import ru.souz.backend.memory.hindsight.HistoryMemoryWorker
import ru.souz.backend.plugins.BackendPluginRuntime

/** Process-wide backend runtime container with shared services and LLM resources. */
class BackendRuntime private constructor(
    private val di: DI,
) : AutoCloseable {
    internal val httpDependencies: BackendHttpDependencies by lazy { di.direct.instance() }
    private val resources: BackendRuntimeResources by lazy { di.direct.instance() }
    private val applicationScope: BackendApplicationScope by lazy { di.direct.instance() }
    private val clientThreadRecoveryService: ClientThreadRecoveryService by lazy { di.direct.instance() }

    fun startBackgroundServices() {
        runBlocking { di.direct.instanceOrNull<BackendPluginRuntime>()?.start(applicationScope) }
        runBlocking { httpDependencies.hookService.start(applicationScope) }
        runBlocking {
            httpDependencies.hookService.startScheduledTaskWorker(applicationScope)
        }
        httpDependencies.clientRestTransport.start(applicationScope)
        if (httpDependencies.featureFlags.wsEvents || httpDependencies.clientRestTransport.enabled) {
            runBlocking { clientThreadRecoveryService.recover() }
            clientThreadRecoveryService.start(applicationScope)
        }
        di.direct.instanceOrNull<HistoryMemoryWorker>()?.start(applicationScope)
        di.direct.instanceOrNull<AttachmentCleanupWorker>()?.start(applicationScope)
        di.direct.instanceOrNull<PreparedAttachmentWorkspace>()?.start(applicationScope)
    }

    override fun close() {
        runBlocking { shutdown() }
    }

    suspend fun shutdown() {
        resources.shutdown()
    }

    internal suspend fun awaitPluginFailure() = di.direct.instance<PluginFailureSignal>().await()

    companion object {
        fun create(
            appConfig: BackendAppConfig = BackendAppConfig.load().validate(),
        ): BackendRuntime {
            val di = DI {
                import(
                    backendDiModule(
                        systemPrompt = backendSystemPrompt(),
                        appConfig = appConfig,
                    )
                )
            }
            return BackendRuntime(di = di)
        }

        internal fun backendSystemPrompt(): String =
            System.getenv("SOUZ_BACKEND_SYSTEM_PROMPT")
                ?: System.getProperty("souz.backend.systemPrompt")
                ?: "You are Souz AI backend assistant. Answer directly and concisely in the user's language."
    }
}
