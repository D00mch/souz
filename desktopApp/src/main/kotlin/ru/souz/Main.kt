@file:OptIn(FlowPreview::class)

package ru.souz

import souz.sharedui.generated.resources.Res
import souz.sharedui.generated.resources.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import com.sun.jna.Platform
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import org.slf4j.LoggerFactory
import org.kodein.di.bindSingleton
import org.kodein.di.compose.localDI
import org.kodein.di.compose.withDI
import org.kodein.di.instance
import ru.souz.agent.spi.AgentRuntimeEnvironment
import ru.souz.db.SettingsProvider
import ru.souz.di.DesktopAgentRuntimeEnvironment
import ru.souz.di.mainDiModule
import ru.souz.llms.local.LocalLlamaRuntime
import ru.souz.llms.http.GigaHttpClientResource
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.service.mcp.McpClientManager
import ru.souz.service.maintenance.DesktopStateCleanup
import ru.souz.service.observability.DesktopStructuredLogger
import ru.souz.service.permissions.AppRelauncher
import ru.souz.service.permissions.MacAppEnvironment
import ru.souz.tool.browser.detectWindowsDefaultBrowser
import ru.souz.ui.host.DesktopSettingsHostPreferences
import ru.souz.ui.host.SettingsHostPreferences
import ru.souz.ui.rememberDockWindowController
import ru.souz.ui.macos.MacWindowVibrancy
import ru.souz.ui.common.MAIN_WINDOW_MIN_HEIGHT_PX
import ru.souz.ui.common.MAIN_WINDOW_MIN_WIDTH_PX
import java.awt.Dimension

import androidx.compose.ui.res.painterResource as jvmPainterResource

private val startupLog = LoggerFactory.getLogger("AppStartup")

fun main() {
    AppRelauncher.removeConsumedArguments()
    logStartupPlatformInfo()
    val settingsHostPreferences = DesktopSettingsHostPreferences()
    val locale = settingsHostPreferences.originalLocale
    val agentRuntimeEnvironment = if (Platform.isWindows()) {
        DesktopAgentRuntimeEnvironment(locale, ::detectWindowsDefaultBrowser)
    } else {
        DesktopAgentRuntimeEnvironment(locale)
    }
    settingsHostPreferences.applyInterfaceLanguage()

    application(exitProcessOnExit = false) {
        withDI({
            import(mainDiModule, allowOverride = true)
            bindSingleton<SettingsHostPreferences>(overrides = true) { settingsHostPreferences }
            bindSingleton<AgentRuntimeEnvironment>(overrides = true) { agentRuntimeEnvironment }
        }) {
            val di = localDI()
            val settingsProvider: SettingsProvider by di.instance()
            val mcpClientManager: McpClientManager by di.instance()
            val telegramService: ru.souz.service.telegram.TelegramService by di.instance()
            val telegramBotController: ru.souz.service.telegram.TelegramBotController by di.instance()
            val localLlamaRuntime: LocalLlamaRuntime by di.instance()
            val providerHttpClients: ProviderHttpClients by di.instance()
            val gigaHttpClientResource: GigaHttpClientResource by di.instance()
            val memoryMaintenanceBackgroundRunner: ru.souz.memory.DesktopMemoryMaintenanceBackgroundRunner by di.instance()
            val stateCleanup: DesktopStateCleanup by di.instance()
            val log: DesktopStructuredLogger by di.instance()
            val appScope: kotlinx.coroutines.CoroutineScope by di.instance()
            val processResources = remember(
                localLlamaRuntime,
                mcpClientManager,
                telegramService,
                telegramBotController,
                log,
                appScope,
                providerHttpClients,
                gigaHttpClientResource,
            ) {
                DesktopProcessResources(
                    applicationScope = appScope,
                    localLlamaRuntime = localLlamaRuntime,
                    mcpClientManager = mcpClientManager,
                    telegramService = telegramService,
                    telegramBotController = telegramBotController,
                    providerHttpClients = providerHttpClients,
                    gigaHttpClientResource = gigaHttpClientResource,
                    afterClose = log::appClosed,
                )
            }
            val closeServices: () -> Unit = remember(processResources) { processResources::close }

            DisposableEffect(Unit) {
                telegramBotController.start()
                val memoryMaintenanceJob = memoryMaintenanceBackgroundRunner.start()
                val stateCleanupJob = stateCleanup.start()
                log.appOpened()
                val shutdownHook = Thread(Runnable { closeServices() }, "souz-shutdown-hook")
                Runtime.getRuntime().addShutdownHook(shutdownHook)

                onDispose {
                    memoryMaintenanceJob.cancel()
                    stateCleanupJob.cancel()
                    runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
                        .onFailure { error ->
                            if (error !is IllegalStateException) {
                                startupLog.warn("Failed to remove shutdown hook: {}", error.message)
                            }
                        }
                    closeServices()
                }
            }
            
            val isMacOs = MacAppEnvironment.isMac
            try {
                if (isMacOs) {
                    Thread.currentThread().contextClassLoader
                        .getResourceAsStream("icon-light.png")?.use {
                            java.awt.Taskbar.getTaskbar().iconImage = javax.imageio.ImageIO.read(it)
                        }
                }
            } catch (e: Exception) {
                println("Failed to set dock icon: ${e.message}")
            }

            val nativeWindowsFrame = remember { System.getProperty("os.name").startsWith("Windows", ignoreCase = true) }
            val maxWindowWidthPx = if (nativeWindowsFrame) Int.MAX_VALUE else 896
            val maxWindowHeightPx = if (nativeWindowsFrame) Int.MAX_VALUE else 700
            val initialWidth = settingsProvider.initialWindowWidthDp
                .coerceIn(MAIN_WINDOW_MIN_WIDTH_PX, maxWindowWidthPx)
                .dp
            val initialHeight = settingsProvider.initialWindowHeightDp
                .coerceIn(MAIN_WINDOW_MIN_HEIGHT_PX, maxWindowHeightPx)
                .dp

            val windowState = rememberWindowState(
                width = initialWidth,
                height = initialHeight,
                position = WindowPosition.Aligned(Alignment.BottomEnd)
            )
            val windowController = rememberDockWindowController(windowState, enabled = isMacOs)
            val onWindowClose = if (isMacOs) windowController::hideWindow else ::exitApplication

            Window(
                onCloseRequest = onWindowClose,
                visible = windowController.isWindowVisible,
                title = key(settingsHostPreferences.useEnglishInterface) {
                    org.jetbrains.compose.resources.stringResource(Res.string.app_name)
                },
                icon = jvmPainterResource("icon-light.png"),
                state = windowState,
                transparent = !nativeWindowsFrame,
                undecorated = !nativeWindowsFrame,
                resizable = true,
                alwaysOnTop = false
            ) {
                LaunchedEffect(window) {
                    window.minimumSize = Dimension(MAIN_WINDOW_MIN_WIDTH_PX, MAIN_WINDOW_MIN_HEIGHT_PX)
                    if (!nativeWindowsFrame) {
                        window.maximumSize = Dimension(maxWindowWidthPx, maxWindowHeightPx)
                        if (window.width !in MAIN_WINDOW_MIN_WIDTH_PX..maxWindowWidthPx ||
                            window.height !in MAIN_WINDOW_MIN_HEIGHT_PX..maxWindowHeightPx
                        ) {
                            window.setSize(
                                window.width.coerceIn(MAIN_WINDOW_MIN_WIDTH_PX, maxWindowWidthPx),
                                window.height.coerceIn(MAIN_WINDOW_MIN_HEIGHT_PX, maxWindowHeightPx)
                            )
                        }
                    }

                    if (isMacOs) {
                        // AWT peer can be unavailable on first frame; retry briefly.
                        repeat(10) {
                            if (MacWindowVibrancy.install(window)) {
                                return@LaunchedEffect
                            }
                            delay(80)
                        }
                    }
                }

                DisposableEffect(window) {
                    onDispose {
                        if (isMacOs) MacWindowVibrancy.uninstall(window)
                    }
                }

                LaunchedEffect(windowState) {
                    snapshotFlow { windowState.size }
                        .distinctUntilChanged()
                        .debounce(1000)
                        .collect { size ->
                            val floating = !windowState.isMinimized && windowState.placement == WindowPlacement.Floating
                            if (nativeWindowsFrame && !floating) return@collect
                            settingsProvider.initialWindowWidthDp = size.width.value.roundToInt()
                            settingsProvider.initialWindowHeightDp = size.height.value.roundToInt()
                        }
                }
                // Provide WindowScope to nested composables via CompositionLocal
                CompositionLocalProvider(LocalWindowScope provides this) {
                    App(
                        onCloseWindow = onWindowClose,
                        onMinimizeWindow = { windowState.isMinimized = true },
                        onToggleMaximizeWindow = {
                            windowState.placement = if (windowState.placement == WindowPlacement.Maximized) {
                                WindowPlacement.Floating
                            } else {
                                WindowPlacement.Maximized
                            }
                        }
                    )
                }
            }
        }
    }
    exitProcess(0)
}

private fun logStartupPlatformInfo() {
    startupLog.info(
        "Startup platform: os.name='{}', os.version='{}', os.arch='{}', java.version='{}', java.runtime.version='{}'",
        System.getProperty("os.name").orEmpty(),
        System.getProperty("os.version").orEmpty(),
        System.getProperty("os.arch").orEmpty(),
        System.getProperty("java.version").orEmpty(),
        System.getProperty("java.runtime.version").orEmpty(),
    )
}
