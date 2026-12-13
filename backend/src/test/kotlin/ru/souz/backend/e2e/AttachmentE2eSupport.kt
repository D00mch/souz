package ru.souz.backend.e2e

import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Path
import ru.souz.db.SettingsProvider
import ru.souz.llms.restJsonMapper
import ru.souz.runtime.sandbox.DefaultRuntimeSandboxFactory
import ru.souz.runtime.sandbox.RuntimeSandboxFactory
import ru.souz.runtime.sandbox.RuntimeSandboxModeResolver
import ru.souz.runtime.sandbox.docker.DockerRuntimeSandbox

internal fun attachmentFrame(
    chat: String, user: String, request: String, keys: List<String>, text: String? = null,
    thread: String? = null, name: String = "report.md", presentation: String? = null,
): String {
    val frame = restJsonMapper.readTree(messageFrame(chat, user, request, thread)) as ObjectNode
    val payload = frame["payload"] as ObjectNode
    if (text == null) payload.remove("content") else (payload["content"] as ObjectNode).put("text", text)
    val files = payload.putArray("attachments")
    for (key in keys) {
        val file = files.addObject().put("objectKey", key).put("name", name)
        if (presentation != null) file.put("presentation", presentation)
    }
    return frame.toString()
}

internal fun dockerSandboxes(
    root: Path, onCreate: (DockerRuntimeSandbox) -> Unit = {},
): (SettingsProvider) -> RuntimeSandboxFactory = { settings ->
    DefaultRuntimeSandboxFactory(settings, RuntimeSandboxModeResolver { "docker" }, dockerHostRoot = root,
        preparedAttachmentsEnabled = true, dockerSandboxCreator = { scope, host, image, name, mount ->
            DockerRuntimeSandbox(scope, host, image, name, autoStart = false, preparedAttachments = mount,
                removeContainerOnClose = true).also(onCreate)
        })
}
