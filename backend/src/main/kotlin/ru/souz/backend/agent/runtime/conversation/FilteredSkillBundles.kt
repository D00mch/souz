package ru.souz.backend.agent.runtime.conversation

import ru.souz.agent.skills.SkillId
import ru.souz.agent.skills.registry.SkillBundleProvider

/** Applies the owner's file-based Skill preferences to the complete execution catalogue. */
internal class FilteredSkillBundles(
    private val source: SkillBundleProvider,
    private val disabled: Set<String>,
) : SkillBundleProvider {
    override suspend fun listSkills(userId: String) =
        source.listSkills(userId).filterNot { it.skillId.value in disabled }

    override suspend fun listSkillInventoryIds(userId: String) =
        source.listSkillInventoryIds(userId).filterNot { it.value in disabled }

    override suspend fun listSkillDescriptions(userId: String) =
        source.listSkillDescriptions(userId).filterKeys { it.value !in disabled }

    override suspend fun loadSkillBundle(userId: String, skillId: SkillId) =
        if (skillId.value in disabled) null else source.loadSkillBundle(userId, skillId)
}
