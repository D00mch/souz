package ru.souz.backend.agent.runtime.conversation

import kotlinx.coroutines.test.runTest
import ru.souz.agent.skills.SkillId
import ru.souz.agent.skills.bundle.SkillBundle
import ru.souz.agent.skills.bundle.SkillFile
import ru.souz.agent.skills.registry.SkillBundleProvider
import ru.souz.agent.skills.registry.StoredSkill
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FilteredSkillBundlesTest {
    @Test
    fun `disabled bundles are absent from discovery and exact lookups`() = runTest {
        val available = SkillId("available")
        val disabled = SkillId("disabled")
        val bundle = SkillBundle.fromFiles(available, listOf(SkillFile(
            "SKILL.md", "---\nname: available\ndescription: Available skill\n---\n# Available\n".toByteArray(),
        )))
        val lookups = mutableListOf<SkillId>()
        val source = object : SkillBundleProvider {
            override suspend fun listSkills(userId: String): List<StoredSkill> = error("Inventory must use its dedicated read path.")
            override suspend fun listSkillInventoryIds(userId: String) = listOf(available, disabled)
            override suspend fun listSkillDescriptions(userId: String) = mapOf(available to "Available", disabled to "Disabled")
            override suspend fun loadSkillBundle(userId: String, skillId: SkillId): SkillBundle {
                lookups += skillId
                return bundle
            }
        }
        val filtered = FilteredSkillBundles(source, setOf(disabled.value))
        assertEquals(listOf(available), filtered.listSkillInventoryIds("tester"))
        assertEquals(mapOf(available to "Available"), filtered.listSkillDescriptions("tester"))
        assertNull(filtered.loadSkillBundle("tester", disabled))
        assertEquals(bundle, filtered.loadSkillBundle("tester", available))
        assertEquals(listOf(available), lookups)
    }
}
