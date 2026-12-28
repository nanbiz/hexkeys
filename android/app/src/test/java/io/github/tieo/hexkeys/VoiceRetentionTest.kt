// state:svc.capacity=room,disk-full
package io.github.tieo.hexkeys

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceRetentionTest {

    private fun sessions(vararg sizes: Long): List<Pair<String, Long>> =
        sizes.mapIndexed { index, size -> "mic-${1000 + index}" to size }

    @Test
    fun underTheCapNothingIsDroppedHoweverManyDictations() {
        // Fifteen offline dictations: every capture stays until collected.
        assertEquals(emptyList<String>(), retentionDrops(sessions(*LongArray(15) { 800L }), VOICE_DUMP_CAP_BYTES))
    }

    @Test
    fun exactlyAtTheCapNothingIsDropped() {
        assertEquals(emptyList<String>(), retentionDrops(sessions(500, 500), 1000))
    }

    @Test
    fun overTheCapOnlyTheOldestGoUntilTheRestFits() {
        assertEquals(listOf("mic-1000"), retentionDrops(sessions(600, 300, 300), 1000))
        assertEquals(listOf("mic-1000"), retentionDrops(sessions(600, 600, 300), 1000))
        assertEquals(listOf("mic-1000", "mic-1001"), retentionDrops(sessions(600, 600, 600), 1000))
    }

    @Test
    fun aSingleCaptureOverTheCapAloneStillGoes() {
        assertEquals(listOf("mic-1000"), retentionDrops(sessions(2000), 1000))
    }

    @Test
    fun noCapturesNoDrops() {
        assertEquals(emptyList<String>(), retentionDrops(emptyList(), 1000))
    }
}
