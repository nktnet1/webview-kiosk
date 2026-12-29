package uk.nktnet.webviewkiosk.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedSettingTextPreviewTest {
    @Test
    fun preservesShortValuesAndBlankLabels() {
        assertEquals("hello", boundedSettingTextPreview("hello", false, "blank"))
        assertEquals("a | b | ", boundedSettingTextPreview("a\nb\n", true, "blank"))
        assertEquals(" | ", boundedSettingTextPreview("\n", true, "blank"))
        assertEquals(
            "blank",
            boundedSettingTextPreview(" ".repeat(1_000), true, "blank"),
        )
        assertEquals(
            "blank",
            boundedSettingTextPreview("\n".repeat(1_000), false, "blank"),
        )
    }

    @Test
    fun boundsMultilineExpansionAndKeepsTheOriginalValue() {
        val value = "a\n".repeat(100_000)
        val preview = boundedSettingTextPreview(value, true, "blank")

        assertEquals("a | ".repeat(127) + "a |\u2026", preview)
        assertEquals(512, preview.length)
        assertEquals(200_000, value.length)
    }

    @Test
    fun doesNotSplitSurrogatePairs() {
        val value = "a".repeat(510) + "\uD83D\uDE00" + "b"
        assertEquals(
            "a".repeat(510) + "\u2026",
            boundedSettingTextPreview(value, false, "blank"),
        )
    }

    @Test
    fun passesCompleteValuesToMaskingAndSummaryFormatters() {
        val value = "secret".repeat(1_000)
        val masked =
            boundedSettingTextPreview(value, false, "blank") {
                assertEquals(value, it)
                "*".repeat(20)
            }
        assertEquals("*".repeat(20), masked)

        val formatted =
            boundedSettingTextPreview(value, false, "blank") {
                assertEquals(value, it)
                "expanded".repeat(1_000)
            }
        assertEquals(512, formatted.length)
        assertTrue(formatted.endsWith("\u2026"))
        assertEquals("", boundedSettingTextPreview(value, true, "blank") { "" })
    }
}
