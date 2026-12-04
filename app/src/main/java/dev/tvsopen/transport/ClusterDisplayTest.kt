package dev.tvsopen.transport

import dev.tvsopen.protocol.ProtocolDriver

/** Display-only synthetic tests. No activation, calibration or vehicle-control changes. */
internal enum class ClusterDisplayTest(val label: String, val repeats: Int = 1, val intervalMs: Int = 1500, val observationMs: Int = 5000) {
    NUMBER("Native caller — number only"),
    NAME("Native caller — name only"),
    COMPLETE("Native caller — name and number"),
    TEXT("Caller text — CALL FROM"),
    MESSAGE("Test SMS — two text rows"),
    MESSAGE_REPEAT("Test SMS — three repeats", 3),
    TEXT_WIDTH("Text width — count visible characters"),
    TEXT_PAGES("Text pages — 3 short previews", 3, 3000),
    ROW1_ONCE("Row 1 — TOP once", observationMs = 10000),
    ROW2_ONCE("Row 2 — BOTTOM once", observationMs = 10000),
    ROW1_REFRESH("Row 1 — TOP refresh", 4, 2000, 4000),
    ROW2_REFRESH("Row 2 — BOTTOM refresh", 4, 2000, 4000);

    val isSingleRow: Boolean
        get() = this == ROW1_ONCE || this == ROW2_ONCE || this == ROW1_REFRESH || this == ROW2_REFRESH

    companion object {
        // Reserved fictional NANP number; never placed as a real call.
        private const val NUMBER_VALUE = "2025550147"
        private const val NAME_VALUE = "TEST NUMBER"

        fun rounds(test: ClusterDisplayTest, driver: ProtocolDriver): List<List<ByteArray>> =
            if (test == TEXT_PAGES) listOf("PLEASE", "COLLECT", "VEHICLE").mapIndexed { index, body ->
                listOfNotNull(driver.buildTextRow(0, "PAGE ${index + 1}/3"), driver.buildTextRow(1, body))
            } else List(test.repeats) { frames(test, driver) }

        fun frames(test: ClusterDisplayTest, driver: ProtocolDriver): List<ByteArray> = when (test) {
            NUMBER -> driver.buildCallerFrames(NUMBER_VALUE, "1", null)
            NAME -> driver.buildCallerFrames("", "", NAME_VALUE).filter {
                it.size == 21 && (it[1].toInt() and 0xFF) == 0x43 && (it[2].toInt() and 0xFF) == 2
            }
            COMPLETE -> driver.buildCallerFrames(NUMBER_VALUE, "1", NAME_VALUE)
            TEXT -> listOfNotNull(driver.buildTextRow(0, "CALL FROM"), driver.buildTextRow(1, NAME_VALUE))
            MESSAGE, MESSAGE_REPEAT -> listOfNotNull(driver.buildTextRow(0, "SMS FROM TEST"),
                driver.buildTextRow(1, "HELLO"))
            TEXT_WIDTH -> listOfNotNull(driver.buildTextRow(0, "12345678901234567"),
                driver.buildTextRow(1, "ABCDEFGHIJKLMNOPQ"))
            TEXT_PAGES -> listOfNotNull(driver.buildTextRow(0, "PAGE 1/3"), driver.buildTextRow(1, "PLEASE"))
            ROW1_ONCE, ROW1_REFRESH -> listOfNotNull(driver.buildTextRow(0, "TOP"))
            ROW2_ONCE, ROW2_REFRESH -> listOfNotNull(driver.buildTextRow(1, "BOTTOM"))
        }

        fun clearFrames(test: ClusterDisplayTest, driver: ProtocolDriver): List<ByteArray> = when (test) {
            NUMBER, NAME, COMPLETE -> driver.buildCallEndedFrames()
            TEXT, MESSAGE, MESSAGE_REPEAT, TEXT_WIDTH, TEXT_PAGES -> listOfNotNull(driver.buildTextRow(0, ""), driver.buildTextRow(1, ""))
            ROW1_ONCE, ROW1_REFRESH -> listOfNotNull(driver.buildTextRow(0, ""))
            ROW2_ONCE, ROW2_REFRESH -> listOfNotNull(driver.buildTextRow(1, ""))
        }
    }
}
