package eu.kanade.presentation.entries.components

import androidx.compose.ui.graphics.Color
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ColorContrastTest {

    @Test
    fun `contrastingOn achieves at least 4_5 to 1 across RGB sweep`() {
        val steps = listOf(0, 51, 102, 153, 204, 255)
        for (r in steps) {
            for (g in steps) {
                for (b in steps) {
                    val bg = Color(r, g, b)
                    val fg = contrastingOn(bg)
                    val ratio = contrastRatio(fg, bg)
                    assertTrue(
                        ratio >= 4.5f,
                        "Expected >= 4.5:1 for bg=($r,$g,$b), fg=$fg, got $ratio",
                    )
                }
            }
        }
    }

    @Test
    fun `contrastingOn picks black on mid-bright colors where naive 0_5 threshold fails`() {
        // Luminance ~0.3 — white gives ~3.0:1 (fail), black gives ~7.0:1 (pass)
        val midBright = Color(0xFF88AA55)
        assertEquals(Color.Black, contrastingOn(midBright))
        assertTrue(contrastRatio(Color.Black, midBright) >= 4.5f)
    }

    @Test
    fun `contrastingOn picks black on white and white on black`() {
        assertEquals(Color.Black, contrastingOn(Color.White))
        assertEquals(Color.White, contrastingOn(Color.Black))
    }
}
