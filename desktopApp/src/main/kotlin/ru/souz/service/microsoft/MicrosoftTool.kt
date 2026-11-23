package ru.souz.service.microsoft

import ru.souz.llms.LLMToolSetup
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.giga.toGiga
import ru.souz.tool.FewShotExample
import ru.souz.tool.ReturnParameters
import ru.souz.tool.ReturnProperty
import ru.souz.tool.ToolSetup

internal inline fun <reified Input : Any> microsoftTool(
    toolName: String,
    toolDescription: String,
    crossinline execute: suspend (Input) -> String,
): LLMToolSetup = object : ToolSetup<Input> {
    override val name = toolName
    override val description = toolDescription
    override val fewShotExamples = emptyList<FewShotExample>()
    override val returnParameters = ReturnParameters(properties = mapOf("result" to ReturnProperty("string")))
    override fun invoke(input: Input, meta: ToolInvocationMeta): String =
        error("Microsoft tools require suspending invocation.")

    override suspend fun suspendInvoke(input: Input, meta: ToolInvocationMeta): String = execute(input)
}.toGiga()
