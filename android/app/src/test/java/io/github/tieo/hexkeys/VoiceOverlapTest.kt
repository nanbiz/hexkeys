// state:svc.data=current,missing-field
package io.github.tieo.hexkeys

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceOverlapTest {

    @Test
    fun exactOverlapIsRemoved() {
        assertEquals(
            "only look at the models",
            stripOverlap("make like a", "make like a only look at the models"),
        )
    }

    @Test
    fun newWordInsideTheWindowSurvives() {
        // The previous stretch misheard the end as "a"; the next stretch
        // heard "not" there. Discarding the whole fuzzy window loses it.
        assertEquals(
            "not only look at the existing models",
            stripOverlap(
                "How could we make an analysis to uh make like a",
                "to uh make like not only look at the existing models",
            ),
        )
    }

    @Test
    fun variantInsideTheWindowDoesNotDuplicate() {
        assertEquals(
            "seven",
            stripOverlap("and fifty se five sixty six", "fifty seven five sixty six seven"),
        )
    }

    @Test
    fun newWordsBeforeTheAnchorSurvive() {
        // The previous stretch missed the run-up words; this one heard
        // them before the overlap anchor. Discarding everything before
        // the anchor loses recognised words.
        assertEquals(
            "possible to drop to not and to drop all the relevant cards immediately.",
            stripOverlap(
                "And properly. Don't don't just drop cards that are still relevant, of course.",
                "possible to drop to not drop cards that are still relevant and to drop all the relevant cards immediately.",
            ),
        )
    }

    @Test
    fun alreadyHandedRunUpBeforeTheAnchorIsRemoved() {
        assertEquals(
            "and more words here",
            stripOverlap(
                "it has to be possible to drop cards that are still relevant",
                "possible to drop cards that are still relevant and more words here",
            ),
        )
    }

    @Test
    fun recoveredWordsBeforeTheAnchorAreLocated() {
        // Mic-1798852101323, slice 4: the words before the anchor were
        // recovered but appended after the anchor's text in the field.
        // They belong before it, at word 9 of the handed-on text.
        val result = overlapOf(
            "Clearly the photo is showing something very different. to I don't know how you don't",
            "Your render. I don't know how you don't even notice this. What the fuck.",
        )
        assertEquals("Your render.", result.beforeAnchor)
        assertEquals(9, result.anchorWord)
        assertEquals("Your render. even notice this. What the fuck.", result.text)
        assertEquals(
            "Clearly the photo is showing something very different. to Your render. " +
                "I don't know how you don't even notice this. What the fuck.",
            result.merged,
        )
    }

    @Test
    fun anchorCharOffsetPointsAtTheAnchorWord() {
        val inserted = "Clearly the photo is showing something very different. to I don't know how you don't"
        val at = anchorCharOffset(inserted, 9)
        assertEquals("I don't know how you don't", inserted.substring(at!!))
        assertTrue(anchorCharOffset(inserted, 0) == 0)
        assertNull(anchorCharOffset(inserted, 99))
        assertNull(anchorCharOffset(inserted, -1))
    }

    @Test
    fun alreadyHandedRunUpHasNoAnchor() {
        val result = overlapOf(
            "it has to be possible to drop cards that are still relevant",
            "possible to drop cards that are still relevant and more words here",
        )
        assertEquals("", result.beforeAnchor)
        assertEquals(-1, result.anchorWord)
        assertEquals(
            "it has to be possible to drop cards that are still relevant and more words here",
            result.merged,
        )
    }

    @Test
    fun noOverlapReturnsNextUnchanged() {
        assertEquals(
            "completely different words here",
            stripOverlap("hello world", "completely different words here"),
        )
    }
}
