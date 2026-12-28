package ru.souz.di

import io.mockk.mockk
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import org.kodein.di.direct
import org.kodein.di.instance
import ru.souz.GraphBasedAgent
import ru.souz.SkillsGraphBasedAgent
import ru.souz.service.telegram.TelegramService
import kotlin.test.Test
import kotlin.test.assertNotNull

class MainDiModuleTest {
    @Test
    fun `main di module resolves both graph agents without override conflict`() {
        val di = DI {
            import(mainDiModule, allowOverride = true)
            // Resolving the agents must not open the user's Telegram session.
            bindSingleton<TelegramService>(overrides = true) { mockk() }
        }

        assertNotNull(di.direct.instance<GraphBasedAgent>())
        assertNotNull(di.direct.instance<SkillsGraphBasedAgent>())
    }
}
