// state:svc.data=current,missing-field
package io.github.tieo.hexkeys

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class VoiceRangeTest {

    private val samples = floatArrayOf(0f, 1f, 2f, 3f, 4f, 5f)

    @Test
    fun rangeInsideSamples() {
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), sliceRange(samples, 1, 4), 0f)
    }

    @Test
    fun rangeClampsBeforeStartAndPastEnd() {
        assertArrayEquals(samples, sliceRange(samples, -8000, Long.MAX_VALUE), 0f)
    }

    @Test
    fun rangePastEndIsEmpty() {
        assertArrayEquals(FloatArray(0), sliceRange(samples, 100, 200), 0f)
    }
}
