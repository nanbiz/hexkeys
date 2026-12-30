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
    fun noOverlapReturnsNextUnchanged() {
        assertEquals(
            "completely different words here",
            stripOverlap("hello world", "completely different words here"),
        )
    }
}
