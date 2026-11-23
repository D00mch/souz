package ru.souz.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import java.awt.SystemColor
import java.awt.Toolkit
import java.beans.PropertyChangeListener
import java.io.File

@Composable
internal fun rememberWindowsUiStyle(): WindowsUiStyle? {
    val windows = remember { System.getProperty("os.name").startsWith("Windows", ignoreCase = true) }
    if (!windows) return null

    val toolkit = remember { Toolkit.getDefaultToolkit() }
    val font = remember { windowsSystemFont() }
    var contrast by remember { mutableStateOf(readHighContrast(toolkit)) }
    DisposableEffect(toolkit) {
        val listener = PropertyChangeListener { contrast = readHighContrast(toolkit) }
        toolkit.addPropertyChangeListener(highContrastKey, listener)
        toolkit.addPropertyChangeListener("win.sys.color.window", listener)
        toolkit.addPropertyChangeListener("win.sys.color.windowText", listener)
        toolkit.addPropertyChangeListener("win.sys.color.textHighlight", listener)
        toolkit.addPropertyChangeListener("win.sys.color.textHighlightText", listener)
        onDispose {
            toolkit.removePropertyChangeListener(highContrastKey, listener)
            toolkit.removePropertyChangeListener("win.sys.color.window", listener)
            toolkit.removePropertyChangeListener("win.sys.color.windowText", listener)
            toolkit.removePropertyChangeListener("win.sys.color.textHighlight", listener)
            toolkit.removePropertyChangeListener("win.sys.color.textHighlightText", listener)
        }
    }
    return WindowsUiStyle(font, contrast)
}

private const val highContrastKey = "win.highContrast.on"

private fun readHighContrast(toolkit: Toolkit) =
    if (toolkit.getDesktopProperty(highContrastKey) != true) null else {
        val background = Color(SystemColor.window.rgb)
        val content = Color(SystemColor.windowText.rgb)
        val selected = Color(SystemColor.textHighlight.rgb)
        val selectedText = Color(SystemColor.textHighlightText.rgb)
        windowsColorScheme(background.luminance() < 0.5f).copy(
            background = background,
            onBackground = content,
            surface = background,
            onSurface = content,
            surfaceVariant = background,
            onSurfaceVariant = content,
            primary = selected,
            onPrimary = selectedText,
            primaryContainer = selected,
            onPrimaryContainer = selectedText,
            secondary = content,
            onSecondary = background,
            secondaryContainer = background,
            onSecondaryContainer = content,
            outline = content,
            outlineVariant = content,
            error = content,
            onError = background,
            errorContainer = background,
            onErrorContainer = content,
        )
    }

private fun windowsSystemFont(): FontFamily {
    val fonts = File(System.getenv("SystemRoot") ?: return FontFamily.SansSerif, "Fonts")
    val variable = fonts.resolve("SegUIVar.ttf")
    val regular = fonts.resolve("segoeui.ttf")
    val semibold = fonts.resolve("seguisb.ttf")
    val bold = fonts.resolve("segoeuib.ttf")
    return when {
        variable.isFile -> FontFamily(
            Font(variable, weight = FontWeight.Normal),
            Font(variable, weight = FontWeight.SemiBold),
            Font(variable, weight = FontWeight.Bold),
        )
        regular.isFile && semibold.isFile && bold.isFile -> FontFamily(
            Font(regular),
            Font(semibold, weight = FontWeight.SemiBold),
            Font(bold, weight = FontWeight.Bold),
        )
        else -> FontFamily.SansSerif
    }
}
