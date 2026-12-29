package eu.kanade.presentation.entries.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlin.math.max
import kotlin.math.min

/**
 * WCAG 2.1 contrast ratio between [foreground] and [background] (1f..21f).
 */
fun contrastRatio(foreground: Color, background: Color): Float {
    val l1 = foreground.luminance()
    val l2 = background.luminance()
    return (max(l1, l2) + 0.05f) / (min(l1, l2) + 0.05f)
}

/**
 * Returns [Color.Black] or [Color.White] — whichever yields the higher WCAG
 * contrast ratio against [background].
 *
 * The equal-contrast crossover is at relative luminance ≈ 0.179, so a naive
 * `luminance() > 0.5f` threshold leaves mid-bright colors with unreadable
 * white text.
 */
fun contrastingOn(background: Color): Color {
    val onBlack = contrastRatio(Color.Black, background)
    val onWhite = contrastRatio(Color.White, background)
    return if (onBlack >= onWhite) Color.Black else Color.White
}
