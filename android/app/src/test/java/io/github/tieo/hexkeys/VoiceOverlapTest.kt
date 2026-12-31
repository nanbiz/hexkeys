// state:svc.data=current,missing-field
package io.github.tieo.hexkeys

import org.junit.Assert.assertEquals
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
    fun noOverlapReturnsNextUnchanged() {
        assertEquals(
            "completely different words here",
            stripOverlap("hello world", "completely different words here"),
        )
    }
}
