package ru.souz.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

@Immutable
data class WindowsUiStyle(val font: FontFamily, val highContrast: ColorScheme? = null)

internal fun windowsColorScheme(dark: Boolean): ColorScheme = if (dark) {
    DarkColors.copy(
        background = Color(0xFF20242B),
        surface = Color(0xFF282D35),
        surfaceVariant = Color(0xFF343C47),
        onSurface = Color(0xFFF3F5F8),
        onSurfaceVariant = Color(0xFFD0D8E4),
        outline = Color(0xFF647184),
        outlineVariant = Color(0xFF465260),
        primaryContainer = Color(0xFF143D36),
        onPrimaryContainer = Color(0xFFD0F9EF),
    )
} else {
    LightColors.copy(
        background = Color(0xFFF2F4F8),
        surface = Color.White,
        surfaceVariant = Color(0xFFE5EAF1),
        onSurface = Color(0xFF222A35),
        onSurfaceVariant = Color(0xFF475568),
        outline = Color(0xFF748298),
        outlineVariant = Color(0xFFCBD4E0),
    )
}

internal fun windowsSouzColors(dark: Boolean, scheme: ColorScheme): SouzColors {
    val base = createSouzColors(dark, scheme)
    return base.copy(
        glass = GlassColors(listOf(scheme.background, scheme.background), Color.Transparent, scheme.onSurface),
        chat = base.chat.copy(
            inlineCodeText = scheme.onPrimaryContainer,
            userBubbleBackground = scheme.surfaceVariant,
            userBubbleBorder = scheme.outlineVariant,
            pathChipBackground = scheme.primaryContainer,
            pathChipBorder = scheme.outlineVariant,
            pathChipContent = scheme.onPrimaryContainer,
        ),
        settings = base.settings.copy(
            contentBackground = scheme.background,
            sidebarBackground = scheme.surface,
            sidebarBorder = scheme.outlineVariant,
            selectedNavigationBackground = scheme.primaryContainer,
            selectedNavigationContent = scheme.onPrimaryContainer,
            navigationContent = scheme.onSurfaceVariant,
            hoverBackground = scheme.surfaceVariant,
            hoverContent = scheme.onSurface,
            content = scheme.onSurface,
            secondaryContent = scheme.onSurfaceVariant,
            inputBackground = scheme.surface,
            inputBorder = scheme.outlineVariant,
            switchTrack = scheme.surfaceVariant,
            checkedSwitchTrack = scheme.primary,
            switchThumb = scheme.onPrimary,
            uncheckedSwitchForeground = scheme.onSurface,
            segmentContainer = scheme.surfaceVariant,
            selectedSegmentBackground = scheme.primaryContainer,
            selectedSegmentContent = scheme.onPrimaryContainer,
            segmentContent = scheme.onSurfaceVariant,
            secondaryActionContainer = scheme.surface,
            secondaryActionBorder = scheme.outline,
            secondaryActionContent = scheme.onSurface,
            secondaryActionHoverContainer = scheme.surfaceVariant,
            secondaryActionHoverBorder = scheme.outline,
            accent = scheme.primary,
            accentHover = scheme.primary,
        ),
        dialog = base.dialog.copy(
            background = scheme.surface,
            border = scheme.outline,
            content = scheme.onSurface,
            secondaryContent = scheme.onSurfaceVariant,
            subtleBackground = scheme.surfaceVariant,
            subtleBorder = scheme.outlineVariant,
            primaryActionBackground = scheme.primary,
            primaryActionContent = scheme.onPrimary,
            primaryActionHoverBackground = scheme.primary,
            secondaryActionBackground = scheme.surface,
            secondaryActionHoverBackground = scheme.surfaceVariant,
            progressStart = scheme.primary,
            progressEnd = scheme.primary,
        ),
        tooltip = SurfaceColors(scheme.surface, scheme.outline, scheme.onSurface),
        neutralAttachment = SurfaceColors(scheme.surfaceVariant, scheme.outlineVariant, scheme.onSurfaceVariant),
    )
}
