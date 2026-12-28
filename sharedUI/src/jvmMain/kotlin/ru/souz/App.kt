package ru.souz

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.SnackbarHost
import androidx.compose.material.SnackbarHostState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kodein.di.compose.localDI
import org.kodein.di.instance
import ru.souz.Screen.*
import ru.souz.db.SettingsProvider
import ru.souz.ui.host.SettingsHostPreferences
import ru.souz.tool.ToolCategory
import ru.souz.ui.AppTheme
import ru.souz.ui.rememberWindowsUiStyle
import ru.souz.ui.main.MainScreen
import ru.souz.ui.memory.MemoryScreen
import ru.souz.ui.setup.SetupScreen
import ru.souz.ui.settings.SettingsScreen
import ru.souz.ui.tools.ToolDetailsScreen
import ru.souz.ui.tools.ToolsScreen
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent as AwtKeyEvent
import java.util.*
import java.net.HttpURLConnection
import java.net.URI
import io.github.kdroidfilter.platformtools.darkmodedetector.isSystemInDarkMode

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
@Preview
fun App(
    onCloseWindow: () -> Unit,
    onMinimizeWindow: () -> Unit,
    onToggleMaximizeWindow: () -> Unit,
) {
    val di = localDI()
    val settingsProvider: SettingsProvider by di.instance()
    val settingsHostPreferences: SettingsHostPreferences by di.instance()
    val themeMode by settingsHostPreferences.themeMode.collectAsState()
    val windowsStyle = rememberWindowsUiStyle()
    var currentScreen: Screen by remember {
        mutableStateOf(if (settingsProvider.onboardingCompleted) Main else Setup)
    }
    var toolsScreen by remember { mutableStateOf<Tools?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val isOnline = remember { mutableStateOf(true) }
    val window = LocalWindowScope.current?.window
    DisposableEffect(window, windowsStyle != null) {
        if (window == null || windowsStyle == null) return@DisposableEffect onDispose { }
        // Windows AWT reports the comma key as Cyrillic б with the Russian layout active.
        val russianCommaKey = AwtKeyEvent.getExtendedKeyCodeForChar('б'.code)
        val dispatcher = KeyEventDispatcher { event ->
            val isCommaKey = event.keyCode == AwtKeyEvent.VK_COMMA ||
                (russianCommaKey != AwtKeyEvent.VK_UNDEFINED && event.extendedKeyCode == russianCommaKey)
            if (event.id == AwtKeyEvent.KEY_PRESSED && isCommaKey && event.isControlDown &&
                !event.isShiftDown && !event.isAltDown && !event.isMetaDown && window.isFocused
            ) {
                currentScreen = Settings
                true
            } else {
                false
            }
        }
        val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        focusManager.addKeyEventDispatcher(dispatcher)
        onDispose { focusManager.removeKeyEventDispatcher(dispatcher) }
    }

    LaunchedEffect(Unit) {
        while (true) {
            val online = withContext(Dispatchers.IO) { isInternetAvailable() }
            if (online != isOnline.value) {
                isOnline.value = online
            }
            delay(3_000)
        }
    }

    AppTheme(
        themeMode = themeMode,
        systemDark = isSystemInDarkMode(),
        windowsStyle = windowsStyle,
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = if (windowsStyle != null) MaterialTheme.colorScheme.background else Color.Transparent
        ) {
            SharedTransitionLayout {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .onPreviewKeyEvent { event ->
                            if (windowsStyle == null && event.type == KeyEventType.KeyDown &&
                                event.isMetaPressed && event.key == Key.Comma
                            ) {
                                currentScreen = Settings
                                true
                            } else {
                                false
                            }
                        }
                ) {
                    AnimatedContent(
                        targetState = currentScreen,
                        transitionSpec = {
                            ContentTransform(
                                targetContentEnter = fadeIn(animationSpec = tween(5)),
                                initialContentExit = fadeOut(animationSpec = tween(5)),
                                targetContentZIndex = 1f,
                                sizeTransform = SizeTransform(clip = false),
                            )
                        },
                    ) { screen ->
                        when (screen) {
                            Setup -> SetupScreen(
                                onOpenMain = { currentScreen = Main },
                            )
                            Main -> MainScreen(
                                onOpenSettings = { currentScreen = Settings },
                                onOpenMemory = { currentScreen = Memory },
                                onCloseWindow = onCloseWindow,
                                onMinimizeWindow = onMinimizeWindow,
                                onToggleMaximizeWindow = onToggleMaximizeWindow,
                                onShowSnack = { message ->
                                    snackbarScope.launch { snackbarHostState.showSnackbar(message) }
                                },
                                isOnline = isOnline.value
                            )
                            Memory -> MemoryScreen(
                                onClose = { currentScreen = Main },
                                onShowSnack = { message ->
                                    snackbarScope.launch { snackbarHostState.showSnackbar(message) }
                                },
                            )
                            Settings -> SettingsScreen(
                                onClose = { currentScreen = Main },
                                onOpenTools = {
                                    if (toolsScreen == null) {
                                        toolsScreen = Tools()
                                    }
                                    currentScreen = toolsScreen ?: Tools()
                                },
                                onShowSnack = { message ->
                                    snackbarScope.launch { snackbarHostState.showSnackbar(message) }
                                },
                            )
                            is Tools -> ToolsScreen(
                                onClose = { currentScreen = Settings },
                                onOpenToolDetails = { category, tool ->
                                    currentScreen = ToolDetails(category, tool.name)
                                },
                                onShowSnack = { message ->
                                    snackbarScope.launch { snackbarHostState.showSnackbar(message) }
                                },
                                viewModelKey = screen.id,
                                sharedTransitionScope = this@SharedTransitionLayout,
                                animatedVisibilityScope = this,
                            )
                            is ToolDetails -> ToolDetailsScreen(
                                category = screen.category,
                                toolName = screen.toolName,
                                onClose = {
                                    if (toolsScreen == null) {
                                        toolsScreen = Tools()
                                    }
                                    currentScreen = toolsScreen ?: Tools()
                                },
                                sharedTransitionScope = this@SharedTransitionLayout,
                                animatedVisibilityScope = this,
                            )
                        }
                    }

                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 24.dp)
                    )
                }
            }
        }
    }
}

private sealed interface Screen {
    data object Setup : Screen
    data object Main : Screen
    data object Memory : Screen
    data object Settings : Screen
    data class Tools(val id: String = UUID.randomUUID().toString()) : Screen
    data class ToolDetails(val category: ToolCategory, val toolName: String) : Screen
}

private fun isInternetAvailable(): Boolean {
    return try {
        val connection = URI("https://clients3.google.com/generate_204").toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 1500
        connection.readTimeout = 1500
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        connection.connect()
        connection.responseCode == 204
    } catch (e: Exception) {
        false
    }
}
