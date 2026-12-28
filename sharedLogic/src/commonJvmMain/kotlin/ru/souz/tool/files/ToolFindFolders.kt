package ru.souz.tool.files

import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.restJsonMapper
import ru.souz.runtime.files.FilesToolUtil
import ru.souz.tool.BadInputException
import ru.souz.tool.FewShotExample
import ru.souz.tool.InputParamDescription
import ru.souz.tool.ReturnParameters
import ru.souz.tool.ReturnProperty
import ru.souz.tool.ToolSetup

class ToolFindFolders(
    private val filesToolUtil: FilesToolUtil
) : ToolSetup<ToolFindFolders.Input> {
    override val name: String = "FindFolders"
    override val description: String = "Searches for folders in the allowed file system subtree. " +
        "Returns a JSON list of absolute paths found. Filters out restricted directories."

    data class Input(
        @InputParamDescription("Name of the folder to search for (e.g. 'Downloads', 'Project X')")
        val name: String
    )

    override val fewShotExamples = listOf(
        FewShotExample(
            request = "Найди папку с документами",
            params = mapOf("name" to "Documents")
        ),
        FewShotExample(
            request = "Где лежит папка Telegram?",
            params = mapOf("name" to "Telegram")
        )
    )

    override val returnParameters = ReturnParameters(
        properties = mapOf(
            "result" to ReturnProperty("array", "JSON list of folder paths")
        )
    )

    override fun invoke(input: Input, meta: ToolInvocationMeta): String =
        restJsonMapper.writeValueAsString(filesToolUtil.findFolderPaths(input.name, meta))

    override suspend fun suspendInvoke(input: Input, meta: ToolInvocationMeta): String = invoke(input, meta)
}

private const val MAX_RESULTS = 50

fun FilesToolUtil.findFolderPaths(name: String, meta: ToolInvocationMeta): List<String> {
    val needle = name.trim().lowercase()
    if (needle.isBlank()) throw BadInputException("name must not be empty")

    val home = resolveSafeExistingDirectory("~", meta)
    return listDescendants(home, includeHidden = false, meta = meta)
        .asSequence()
        .filter { it.isDirectory && it.name.lowercase().contains(needle) }
        .map { it.path }
        .sortedWith(compareBy<String> { !java.io.File(it).name.equals(name, ignoreCase = true) }.thenBy { it.length })
        .take(MAX_RESULTS)
        .toList()
}
