package ru.souz.backend.attachments

import java.nio.file.Files
import java.util.Comparator
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import ru.souz.runtime.sandbox.RuntimeSandboxFactory
import ru.souz.runtime.sandbox.SandboxScope
import ru.souz.runtime.sandbox.docker.DockerRuntimeSandbox

/** Called under speech admission; never enters the persistent workspace runtime cache. */
internal suspend fun <T> withSpeechSandbox(
    factory: RuntimeSandboxFactory, userId: String, block: suspend (DockerRuntimeSandbox) -> T,
): T = withContext(Dispatchers.IO) {
    val scope = SandboxScope(userId)
    val mount = factory.preparedAttachments(scope) ?: throw AttachmentException("attachment_sandbox_unsupported")
    val root = Files.createTempDirectory("souz-speech-")
    try {
        val sandbox = DockerRuntimeSandbox(scope, root, containerName = "souz-speech-${UUID.randomUUID()}",
            autoStart = false, removeContainerOnClose = true, preparedAttachments = mount,
            lifetimeSeconds = 120)
        try {
            sandbox.start()
            block(sandbox)
        } finally {
            // Keep admission until Docker removal finishes even if the caller was cancelled.
            withContext(NonCancellable) { sandbox.close() }
        }
    } finally {
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
        }
    }
}
