package ru.souz.backend.attachments

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import ru.souz.runtime.sandbox.*
import ru.souz.runtime.sandbox.docker.DockerRuntimeSandbox

class SpeechSandboxIntegrationTest {
    @Test
    fun `success failure and cancellation remove disposable containers and workspaces`() = runBlocking {
        assumeTrue(System.getenv("SOUZ_TEST_DOCKER") == "1", "Build the runtime sandbox image and enable its integration tests")
        val mount = Files.createTempDirectory("speech-mount-")
        val sandboxes = mutableListOf<DockerRuntimeSandbox>()
        val factory = object : RuntimeSandboxFactory {
            override fun create(scope: SandboxScope): RuntimeSandbox = error("Persistent runtime must not be resolved")
            override fun preparedAttachments(scope: SandboxScope) = PreparedAttachmentMount(mount)
        }
        Files.writeString(mount.resolve("source.txt"), "fixture")
        try {
            for (outcome in 0..2) supervisorScope {
                var root: Path? = null
                val entered = CompletableDeferred<Unit>()
                val operation = async {
                    withSpeechSandbox(factory, UUID.randomUUID().toString()) { sandbox ->
                        sandboxes += sandbox
                        root = sandbox.hostRoot
                        assertEquals("fixture", sandbox.fileSystem.readText(
                            sandbox.fileSystem.resolveExistingFile("/souz-attachments/source.txt")))
                        Files.createSymbolicLink(sandbox.hostRoot.resolve("external"), mount)
                        entered.complete(Unit)
                        when (outcome) {
                            1 -> throw AttachmentException("decoder_failure")
                            2 -> awaitCancellation()
                            else -> Unit
                        }
                    }
                }
                if (outcome == 2) {
                    withTimeout(30_000) { entered.await() }
                    operation.cancelAndJoin()
                } else if (outcome == 1) {
                    assertFailsWith<AttachmentException> { operation.await() }
                } else operation.await()
                assertFalse(Files.exists(assertNotNull(root)))
                assertEquals("", docker("ps", "-aq", "--filter", "name=^/${sandboxes.last().containerName}$"))
                assertEquals("fixture", Files.readString(mount.resolve("source.txt")))
            }
        } finally {
            sandboxes.forEach { it.close() }
            mount.toFile().deleteRecursively()
        }
    }

    private fun docker(vararg args: String): String {
        val process = ProcessBuilder(listOf("docker") + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        return output.trim()
    }
}
