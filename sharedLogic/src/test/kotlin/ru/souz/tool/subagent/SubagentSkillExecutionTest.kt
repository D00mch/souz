package ru.souz.tool.subagent

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import ru.souz.ToolLoopGraphBasedAgent
import ru.souz.agent.skills.bundle.SkillBundleHasher
import ru.souz.agent.skills.validation.SkillApprovalGate
import ru.souz.agent.spi.AgentToolCatalog
import ru.souz.agent.spi.AgentSettingsProvider
import ru.souz.agent.spi.AgentToolsFilter
import ru.souz.agent.state.AgentSettings
import ru.souz.agent.state.AgentTools
import ru.souz.db.SettingsProvider
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMResponse
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.restJsonMapper
import ru.souz.runtime.sandbox.SandboxScope
import ru.souz.runtime.sandbox.ToolInvocationRuntimeSandboxResolver
import ru.souz.runtime.sandbox.local.LocalRuntimeSandbox
import ru.souz.runtime.sandbox.local.isWindowsHost
import ru.souz.skills.registry.FileSystemSkillRegistryRepository
import ru.souz.tool.skills.SkillCommandExecutor
import ru.souz.tool.skills.ToolInvokeSkill
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SubagentSkillExecutionTest {
    @Test
    fun `child uses existing loose scripts and persistent outputs without approving again`() = runTest {
        val home = Files.createTempDirectory("subagent-skill-")
        try {
            val runtime = LocalRuntimeSandbox(
                scope = SandboxScope("owner"),
                settingsProvider = mockk<SettingsProvider> { every { forbiddenFolders } returns emptyList() },
                homePath = home,
                stateRoot = home.resolve("state"),
            )
            val fileSystem = runtime.fileSystem
            val root = "${runtime.runtimePaths.skillsDirPath}/loose"
            fileSystem.writeText(fileSystem.resolvePath("$root/SKILL.md"), "---\nname: Loose\ndescription: Test\n---\nRun run.sh")
            fileSystem.writeText(fileSystem.resolvePath("$root/run.sh"), "#!/bin/sh\nprintf original")
            // Windows has no executable bit: File.canExecute() is true there for every readable file.
            if (!isWindowsHost) assertFalse(java.io.File("$root/run.sh").canExecute())
            val registry = FileSystemSkillRegistryRepository(runtime)
            val commands = SkillCommandExecutor(ToolInvocationRuntimeSandboxResolver.fixed(runtime))
            val catalog = AgentToolCatalog()
            val filter = mockk<AgentToolsFilter> { every { applyFilter(any()) } answers { firstArg() } }
            val approval = mockk<SkillApprovalGate> {
                coEvery { ensureApproved(any()) } answers {
                    val bundle = firstArg<SkillApprovalGate.Input>().bundle
                    SkillApprovalGate.Result.Approved(bundle, SkillBundleHasher.hash(bundle), null)
                }
            }
            val arguments = mapOf<String, Any>(
                "skillId" to "loose",
                "arguments" to mapOf("runtime" to "BASH", "scriptPath" to "run.sh", "args" to listOf("edited; *")),
            )
            val readReport = LLMResponse.FunctionCall(ToolInvokeSkill.NAME, mapOf(
                "skillId" to "loose", "arguments" to mapOf(
                    "runtime" to "PROCESS", "scriptPath" to "missing.sh",
                    // A Windows app's PATH has no `cat`; PROCESS starts the named program directly.
                    "command" to if (isWindowsHost) listOf("cmd", "/c", "type", "report.txt") else listOf("cat", "report.txt"),
                ),
            ))
            var requests = 0
            val api = mockk<LLMChatAPI> {
                coEvery { message(any()) } answers {
                    val request = firstArg<LLMRequest.Chat>()
                    val call = when (++requests) {
                        1 -> {
                            assertEquals(listOf(ToolInvokeSkill.NAME), request.functions.map { it.name })
                            fileSystem.writeText(fileSystem.resolvePath("$root/run.sh"), "#!/bin/sh\nprintf '%s' \"\$1\" > report.txt\ncat report.txt")
                            LLMResponse.FunctionCall(ToolInvokeSkill.NAME, arguments)
                        }
                        else -> {
                            assertEquals("edited; *", restJsonMapper.readTree(request.messages.last().content)["stdout"].asText())
                            readReport.takeIf { requests == 2 }
                        }
                    }
                    LLMResponse.Chat.Ok(
                        choices = listOf(LLMResponse.Choice(
                            LLMResponse.Message("ready", LLMMessageRole.assistant, functionCall = call, functionsStateId = "call-$requests"),
                            index = 0, finishReason = if (call == null) LLMResponse.FinishReason.stop else LLMResponse.FinishReason.function_call,
                        )),
                        created = 1, model = request.model, usage = LLMResponse.Usage(1, 1, 2, 0),
                    )
                }
            }
            val meta = ToolInvocationMeta("owner", "conversation", attributes = mapOf("client" to "session"))
            val settings = mockk<AgentSettingsProvider> {
                every { useStreaming } returns false
                every { subagentTaskTimeout } returns ru.souz.agent.runtime.DEFAULT_SUBAGENT_TASK_TIMEOUT
            }
            val spawn = SubagentToolFactory(
                { maxTurns -> ToolLoopGraphBasedAgent(api, settings, maxTurns) },
                { catalog }, filter, registry, commands, approval,
            ).create(AgentSettings(LLMModel.Max.alias, LLMModel.Max.provider, 0.5f, AgentTools(emptyMap())))
            val result = spawn.spawnAndWait(
                LLMResponse.FunctionCall(spawn.fn.name, mapOf("task" to "Run the skill", "skillIds" to listOf("loose"))), meta,
            )
            assertEquals("ready", restJsonMapper.readTree(result.content)["result"].asText())
            assertEquals(3, requests)
            coVerify(exactly = 1) { approval.ensureApproved(any()) }

            val generic = ToolInvokeSkill({ catalog }, filter, registry::loadSkillBundle, commands, approval)
            val genericResult = generic.invoke(readReport, meta)
            assertEquals("edited; *", restJsonMapper.readTree(genericResult.content)["stdout"].asText())
            assertEquals("edited; *", fileSystem.readText(fileSystem.resolveExistingFile("$root/report.txt")))
            assertFalse(fileSystem.resolvePath("$root/bundles").exists)
            assertFalse(fileSystem.resolvePath("$root/stored-skill.json").exists)
        } finally {
            home.toFile().deleteRecursively()
        }
    }
}
