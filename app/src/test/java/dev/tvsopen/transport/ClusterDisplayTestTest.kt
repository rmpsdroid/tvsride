package dev.tvsopen.transport

import dev.tvsopen.protocol.JupiterDriver
import dev.tvsopen.protocol.VehicleModel
import org.junit.Assert.*
import org.junit.Test

class ClusterDisplayTestTest {
    private val driver = JupiterDriver(VehicleModel.JUPITER_110)
    private fun ids(test: ClusterDisplayTest) = ClusterDisplayTest.frames(test, driver).map { it[2].toInt() and 255 }
    @Test fun nativeNumberUsesNumberAndCountry() = assertEquals(listOf(1, 3), ids(ClusterDisplayTest.NUMBER))
    @Test fun nativeNameOmitsEmptyFields() = assertEquals(listOf(2), ids(ClusterDisplayTest.NAME))
    @Test fun nativeCompleteUsesAllFields() = assertEquals(listOf(1, 3, 2), ids(ClusterDisplayTest.COMPLETE))
    @Test fun textTestsUseOnlyExistingRows() {
        for (kind in listOf(ClusterDisplayTest.TEXT, ClusterDisplayTest.MESSAGE, ClusterDisplayTest.MESSAGE_REPEAT)) {
            assertEquals(listOf(0x4C, 0x63), ClusterDisplayTest.frames(kind, driver).map { it[1].toInt() and 255 })
            assertEquals(listOf(0x4C, 0x63), ClusterDisplayTest.clearFrames(kind, driver).map { it[1].toInt() and 255 })
        }
    }
    @Test fun repeatTestIsBounded() = assertEquals(3, ClusterDisplayTest.MESSAGE_REPEAT.repeats)

    @Test fun widthAndPageTestsUseTwoRows() {
        val width = ClusterDisplayTest.rounds(ClusterDisplayTest.TEXT_WIDTH, driver)
        assertEquals(1, width.size)
        assertEquals(listOf(0x4C, 0x63), width.single().map { it[1].toInt() and 255 })
        val pages = ClusterDisplayTest.rounds(ClusterDisplayTest.TEXT_PAGES, driver)
        assertEquals(3, pages.size)
        assertTrue(pages.all { it.size == 2 })
        assertFalse(pages[0][1].contentEquals(pages[1][1]))
        assertFalse(pages[1][1].contentEquals(pages[2][1]))
        assertEquals(3000, ClusterDisplayTest.TEXT_PAGES.intervalMs)
    }

    @Test fun singleRowTestsNeverWriteOrClearOtherRow() {
        val cases = listOf(
            Triple(ClusterDisplayTest.ROW1_ONCE, 0x4C, 1),
            Triple(ClusterDisplayTest.ROW2_ONCE, 0x63, 1),
            Triple(ClusterDisplayTest.ROW1_REFRESH, 0x4C, 4),
            Triple(ClusterDisplayTest.ROW2_REFRESH, 0x63, 4),
        )
        for ((test, id, count) in cases) {
            val rounds = ClusterDisplayTest.rounds(test, driver)
            assertEquals(count, rounds.size)
            assertTrue(rounds.all { it.size == 1 && (it.single()[1].toInt() and 255) == id })
            val clear = ClusterDisplayTest.clearFrames(test, driver)
            assertEquals(1, clear.size)
            assertEquals(id, clear.single()[1].toInt() and 255)
            assertEquals(10000, (count - 1) * test.intervalMs + test.observationMs)
        }
    }
}
